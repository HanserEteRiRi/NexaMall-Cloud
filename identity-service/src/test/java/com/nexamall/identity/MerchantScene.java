package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.ADDRESS;
import static org.junit.jupiter.api.Assertions.*;

import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import com.nexamall.fixtures.MerchantLab;
import com.nexamall.fixtures.TestPki;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.SignedJWT;

final class MerchantScene implements AutoCloseable {
    static final String M = "/api/merchant/";
    static final String P = "/api/platform/";
    private final Deque<AutoCloseable> resources = new ArrayDeque<>();
    private final List<String> secrets = new ArrayList<>();
    final Map<String,String> serverOptions;
    final Map<String,String> gatewayOptions;
    final MerchantLab lab;
    final IdentityLab accounts;
    final TestMailbox mail;
    final Browser owner;
    final Browser admin;
    private final Map<String,String> restartOptions;
    IdentityLab.Child identity;
    final HttpClient http;
    final String merchant;
    final String reviewer;
    final String readOnly;
    final TestPki pki;
    EdgeChild server;
    EdgeChild gateway;

    private <T extends AutoCloseable> T use(T value) {
        resources.push(value);
        return value;
    }

    MerchantScene(Path dir) throws Exception {
        try {
            pki = new TestPki(dir);
            lab = use(new MerchantLab());
            accounts = use(new IdentityLab());
            mail = use(new TestMailbox());
            admin = use(new Browser());
            owner = use(new Browser());
            http = use(HttpClient.newBuilder().proxy(ProxySelector.of(null)).build());
            String grpc = port();
            var options = new HashMap<>(mail.options());
            options.put("IDENTITY_BOOTSTRAP_EMAIL", ADDRESS);
            options.put("NM_TLS_DIR", pki.dir("identity").toString());
            options.put("NM_MERCHANT_GRPC_PORT", grpc);
            options.put("NM_STATUS_PORT", "0");
            identity = accounts.start(options);
            options.remove("IDENTITY_BOOTSTRAP_EMAIL");
            restartOptions = Map.copyOf(options);
            reviewer = platform(ADDRESS, admin);
            String password = Login.random();
            LoginIT.active(accounts,"MERCHANT",password);
            login(owner, ADDRESS, password);
            merchant = grant(owner, "merchant", true);
            readOnly = grant(owner, "merchant", false);
            var key = JWKSet.parse(identity.get("/oauth2/jwks").body()).getKeys().getFirst().toRSAKey().toRSAPublicKey();
            String publicKey = Base64.getEncoder().encodeToString(key.getEncoded());
            serverOptions = new HashMap<>(lab.env());
            serverOptions.put("NM_TLS_DIR", pki.dir("merchant").toString());
            serverOptions.put("NM_MERCHANT_GRPC_PORT", grpc);
            serverOptions.put("IDENTITY_PUBLIC_KEY", publicKey);
            serverOptions.put("MERCHANT_PORT", "0");
            serverOptions.put("MERCHANT_MAIL_PORT", mail.options().get("IDENTITY_MAIL_PORT"));
            gatewayOptions = new HashMap<>(Map.of("NM_TLS_DIR",pki.dir("gateway").toString(),
                    "GATEWAY_PORT","0","IDENTITY_PUBLIC_KEY",publicKey));
            server = instance();
            gateway = edge(server);
        } catch (Exception | Error failure) {
            close();
            throw failure;
        }
    }

    private static String port() throws Exception {
        try (var socket = new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            return String.valueOf(socket.getLocalPort());
        }
    }

    Browser device(String email, String password) throws Exception {
        var browser = use(new Browser());
        login(browser, email, password);
        return browser;
    }

    void redact(String... values) {
        secrets.addAll(List.of(values));
    }

    private void login(Browser browser,String email,String password) throws Exception {
        assertEquals(200,browser.post(identity,"/auth/merchant/password",
                Map.of("email",email,"password",password)).statusCode());
        secrets.addAll(List.of(email,password,browser.cookie("NM_MERCHANT")));
    }

    String platform(String email, Browser browser) throws Exception {
        var invite = mail.take();
        String password = Login.random();
        assertEquals(200,browser.post(identity,"/auth/platform/accept",
                Map.of("token",invite.token(),"password",password)).statusCode());
        AdminIT.login(accounts,browser,identity,Map.of("email",email,"password",password));
        secrets.addAll(List.of(email,password,invite.token()));
        return grant(browser,"platform",true);
    }

    String grant(Browser browser,String area,boolean extended) throws Exception {
        var pc = new Oidc(area,extended);
        String code = pc.authorize(browser,identity);
        String token = pc.access(pc.exchange(browser,identity,code));
        secrets.addAll(List.of(code,pc.verifier,token));
        return token;
    }

    void authorize(String token) throws Exception {
        lab.db().update("INSERT INTO merchant.reviewer(subject) VALUES (?)",
                UUID.fromString(SignedJWT.parse(token).getJWTClaimsSet().getSubject()));
    }

    String secondMerchant() throws Exception {
        String email = "other-shop@example.invalid";
        String password = Login.random();
        accounts.db().update("""
                INSERT INTO identity.account(id,domain,delivery_email,status,password_hash,credential_version,verified_at)
                VALUES(gen_random_uuid(),'MERCHANT',?,'ACTIVE',?,1,now())
                """, email, PasswordPolicy.encode(password));
        var browser = use(new Browser());
        login(browser,email,password);
        return grant(browser,"merchant",true);
    }

    String inviteReviewer() throws Exception {
        String email = "reviewer2@example.invalid";
        assertEquals(202, admin.post(identity, "/auth/platform/invite", Map.of("email", email)).statusCode());
        String token = platform(email, use(new Browser()));
        authorize(token);
        return token;
    }

    void restartIdentity() throws Exception {
        identity.close();
        identity = accounts.start(restartOptions);
    }

    void restartMerchant() throws Exception {
        gateway.close();
        server.close();
        server = instance();
        gateway = edge(server);
    }

    EdgeChild instance() throws Exception {
        return use(new EdgeChild("merchant",serverOptions));
    }

    EdgeChild edge(EdgeChild target) throws Exception {
        var options = new HashMap<>(gatewayOptions);
        options.put("MERCHANT_PORT",String.valueOf(target.port()));
        return use(new EdgeChild("gateway",options));
    }

    static Map<String,Object> material(String name) {
        return Map.of("type","text/plain","content","SYNTHETIC-"+name);
    }

    HttpResponse<String> send(EdgeChild destination, String token, String path, String key, Map<String,?> payload)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+destination.port()+path))
                .timeout(Duration.ofSeconds(9)).header("Authorization","Bearer "+token)
                .header("X-User-Id",UUID.randomUUID().toString()).header("X-Reviewer","true");
        if (payload != null) {
            request.header("Content-Type","application/json").header("Idempotency-Key",key)
                   .POST(HttpRequest.BodyPublishers.ofString(JSONObjectUtils.toJSONString(new HashMap<>(payload))));
        }
        return http.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }

    String call(String token, String path, String key, Map<String,?> payload, int expected) throws Exception {
        var response = send(gateway,token,path,key,payload);
        int actual = response.statusCode();
        assertEquals(expected,actual,()->"Unexpected merchant result for "+path.split("/")[3]
                +" serviceErrors="+server.count("merchant-failure request="));
        UUID.fromString(response.headers().firstValue("X-Request-Id").orElseThrow());
        assertTrue(response.headers().allValues("Cache-Control").contains("no-store"));
        if (expected != 200) {
            String name = org.springframework.http.HttpStatus.valueOf(expected).name();
            assertTrue(response.body().equals("{\"error\":\""+name+"\"}"));
        }
        return response.body();
    }

    String get(String token, String path, int expected) throws Exception {
        return call(token,path,null,null,expected);
    }

    @Override
    public void close() throws Exception {
        secrets.add("SYNTHETIC-");
        String[] forbidden = secrets.toArray(String[]::new);
        Exception failure = null;
        while (!resources.isEmpty()) {
            var item = resources.pop();
            try {
                item.close();
                if (item instanceof EdgeChild child) child.assertRedacted(forbidden);
                if (item instanceof IdentityLab identityLab) identityLab.assertRedacted(forbidden);
            } catch (Exception | AssertionError error) {
                if (failure == null) failure = new Exception("Merchant fixture cleanup or redaction failed");
                failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }
}
