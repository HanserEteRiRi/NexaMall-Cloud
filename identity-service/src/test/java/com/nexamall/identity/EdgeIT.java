package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.*;
import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;
import com.nexamall.access.ServiceTls;
import com.nexamall.fixtures.TestPki;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EdgeIT {
    private static final String OTHER="second@example.invalid";
    private static final String LIST="/api/buyer/orders";
    private static final String ORDERS=LIST+"/";
    private final List<String> secrets=new ArrayList<>();
    private final Map<Integer,Integer> results=new TreeMap<>();
    private final List<Long> micros=new ArrayList<>();
    private final Set<String> requests=new HashSet<>();
    private HttpClient client;
    private EdgeChild gateway;
    private String idToken;
    private int reconnectDenials;

    private static String port() throws Exception {
        try (var socket=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            return String.valueOf(socket.getLocalPort());
        }
    }

    private String grant(String area,Browser browser,IdentityLab.Child app) throws Exception {
        var pc=new Oidc(area);
        String code=pc.authorize(browser,app);
        var response=pc.exchange(browser,app,code);
        String token=pc.access(response);
        String id=JSONObjectUtils.getString(JSONObjectUtils.parse(response.body()),"id_token");
        if (idToken==null) idToken=id;
        secrets.addAll(List.of(code,pc.verifier,token,id));
        return token;
    }

    private HttpResponse<String> get(String path,String token,int expected) throws Exception {
        return get(path,token,expected,false);
    }

    private HttpResponse<String> get(String path,String token,int expected,boolean reconnect) throws Exception {
        var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+gateway.port()+path))
                .timeout(Duration.ofSeconds(8)).header("Authorization","Bearer "+token)
                .header("X-Canary","true").header("X-Buyer-Id","7").GET().build();
        long start=System.nanoTime();
        var response=client.send(req,HttpResponse.BodyHandlers.ofString());
        long elapsed=(System.nanoTime()-start)/1000;
        if (reconnect && response.statusCode()==503) {
            reconnectDenials++;
            expected=503;
        }
        assertEquals(expected,response.statusCode(),"Unexpected edge status at request "+micros.size());
        String id=response.headers().firstValue("X-Request-Id").orElseThrow();
        assertTrue(requests.add(UUID.fromString(id).toString()));
        assertTrue(response.headers().allValues("Cache-Control").contains("no-store"));
        results.merge(expected,1,Integer::sum);
        micros.add(elapsed);
        if (expected!=200) {
            String error=org.springframework.http.HttpStatus.valueOf(expected).name();
            assertTrue(response.body().equals("{\"error\":\""+error+"\"}"),"Unexpected error payload");
        }
        return response;
    }

    private void page(String path, String token, UUID expected) throws Exception {
        var json = JSONObjectUtils.parse(get(path, token, 200).body());
        assertEquals(Set.of("items", "next"), json.keySet());
        assertNull(json.get("next"));
        var rows = JSONObjectUtils.getJSONObjectArray(json, "items");
        assertEquals(expected == null ? 0 : 1, rows.length);
        if (expected != null) {
            assertTrue(Map.of("id", expected.toString(), "phase", "PREPARING", "currency", "JPY", "total", "19500")
                    .equals(rows[0]));
        }
    }

    private void own(UUID purchase,String raw) throws Exception {
        detail(purchase,get(ORDERS+purchase,raw,200));
    }

    private long awaitRecovery(UUID purchase,String raw) throws Exception {
        // Process readiness does not imply that an existing channel has finished reconnecting.
        long start=System.nanoTime();
        long limit=TimeUnit.SECONDS.toNanos(15);
        for (int attempt=0;attempt<12 && System.nanoTime()-start<limit;attempt++) {
            var response=get(ORDERS+purchase,raw,200,true);
            if (response.statusCode()==200) {
                detail(purchase,response);
                long elapsed=System.nanoTime()-start;
                assertTrue(elapsed<limit);
                return elapsed/1000;
            }
            TimeUnit.MILLISECONDS.sleep(1000);
        }
        throw new AssertionError("No confirmed order read within the recovery budget");
    }

    private static void detail(UUID purchase,HttpResponse<String> response) throws Exception {
        var json=JSONObjectUtils.parse(response.body());
        assertEquals(Set.of("id","phase","currency","total","shops"),json.keySet());
        assertTrue(purchase.toString().equals(json.get("id")));
        assertEquals("PREPARING",json.get("phase"));
        assertEquals("JPY",json.get("currency"));
        assertEquals(19500,JSONObjectUtils.getLong(json,"total"));
        var shops=JSONObjectUtils.getJSONObjectArray(json,"shops");
        assertEquals(2,shops.length);
        for (int i=0;i<2;i++) {
            assertEquals(Set.of("shopId","total","fulfillment"),shops[i].keySet());
            assertEquals(i+1,JSONObjectUtils.getLong(shops[i],"shopId"));
            assertEquals(i==0 ? 12000 : 7500,JSONObjectUtils.getLong(shops[i],"total"));
            assertEquals("BLOCKED",shops[i].get("fulfillment"));
        }
    }

    private static HttpClient direct(SSLContext context) {
        return HttpClient.newBuilder().sslContext(context).proxy(ProxySelector.of(null))
                .connectTimeout(Duration.ofSeconds(3)).build();
    }

    private static void serviceProof(TestPki pki,EdgeChild trade,UUID id,String access,String merchant,String oidc)
            throws Exception {
        var dir=pki.dir("gateway");
        var noCert=SSLContext.getInstance("TLS");
        noCert.init(new KeyManager[0],ServiceTls.trust(dir,"trade").getTrustManagers(),null);
        var uri=URI.create("https://127.0.0.1:"+trade.port()+"/internal/buyer/orders/"+id);
        var request=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(4))
                .header("X-Request-Id",UUID.randomUUID().toString());
        var discard=HttpResponse.BodyHandlers.discarding();
        try (var bare=direct(noCert); var trusted=direct(ServiceTls.context(dir,"gateway","trade"))) {
            var failure=assertThrows(IOException.class,()->bare.send(
                    request.copy().header("Authorization","Bearer "+access).build(),discard));
            assertFalse(failure instanceof HttpTimeoutException);
            assertEquals(401,trusted.send(request.build(),discard).statusCode());
            assertEquals(401,trusted.send(request.copy().header("Authorization","Bearer "+oidc).build(),discard).statusCode());
            assertEquals(403,trusted.send(request.copy().header("Authorization","Bearer "+merchant).build(),discard).statusCode());
            assertEquals(0,trade.count("online-rpc request="));
        }
    }

    @Test
    void realGrantsAcrossBoundaries(@TempDir Path dir) throws Exception {
        var pki=new TestPki(dir);
        try (var db=new TradeLab(); var lab=new IdentityLab(); var mail=new TestMailbox();
                var a=new Browser(); var device=new Browser(); var b=new Browser();
                var http=HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
            client=http;
            var identity=new HashMap<>(mail.options());
            identity.put("IDENTITY_BOOTSTRAP_EMAIL",ADDRESS);
            identity.put("NM_TLS_DIR",pki.dir("identity").toString());
            identity.put("NM_GRPC_PORT",port());
            identity.put("NM_STATUS_PORT",port());
            String password=Login.random(),second=Login.random(),merchant=Login.random(),admin=Login.random();
            LoginIT.active(lab,"BUYER",password);
            LoginIT.active(lab,"MERCHANT",merchant);
            lab.db().update("""
                    INSERT INTO identity.account(id,domain,delivery_email,status,password_hash,credential_version,verified_at)
                    VALUES(gen_random_uuid(),'BUYER',?,'ACTIVE',?,1,now())
                    """,OTHER,PasswordPolicy.encode(second));
            var app=lab.start(identity);
            String invite=mail.take().token();
            assertEquals(200,a.post(app,"/auth/platform/accept",Map.of("token",invite,"password",admin)).statusCode());
            AdminIT.login(lab,a,app,Map.of("email",ADDRESS,"password",admin));
            assertEquals(200,a.post(app,"/auth/merchant/password",Map.of("email",ADDRESS,"password",merchant)).statusCode());
            DeviceIT.login(a,app,password);
            DeviceIT.login(device,app,password);
            assertEquals(200,b.post(app,"/auth/buyer/password",Map.of("email",OTHER,"password",second)).statusCode());
            String alice=grant("buyer",a,app), old=grant("buyer",device,app), bob=grant("buyer",b,app);
            String shop=grant("merchant",a,app), staff=grant("platform",a,app);
            secrets.addAll(List.of(ADDRESS,OTHER,password,second,merchant,admin,invite,a.cookie("NM_BUYER")));
            var key=JWKSet.parse(app.get("/oauth2/jwks").body()).getKeys().getFirst().toRSAKey().toRSAPublicKey();
            String publicKey=Base64.getEncoder().encodeToString(key.getEncoded());
            var trade=new HashMap<>(db.readerEnv());
            trade.put("TRADE_ROLE","orders");
            trade.put("NM_TLS_DIR",pki.dir("trade").toString());
            trade.put("ORDER_PORT","0");
            trade.put("NM_GRPC_PORT",identity.get("NM_GRPC_PORT"));
            trade.put("IDENTITY_PUBLIC_KEY",publicKey);
            try (var primary=new EdgeChild("trade",trade); var alternate=new EdgeChild("trade",trade)) {
                var edge=new HashMap<>(Map.of("NM_TLS_DIR",pki.dir("gateway").toString(),
                        "GATEWAY_PORT","0","IDENTITY_PORT",identity.get("NM_STATUS_PORT"),
                        "IDENTITY_PUBLIC_KEY",publicKey,"ORDER_PORT",String.valueOf(primary.port()),
                        "ORDER_ALT_PORT",String.valueOf(alternate.port()),"ORDER_CANARY","true"));
                String path=ORDERS+db.first;
                serviceProof(pki,primary,db.first,alice,shop,idToken);
                assertEquals(3,primary.count("order-read request="));
                db.bind(subject(alice),7);
                try (var split=new EdgeChild("gateway",edge)) {
                    gateway=split;
                    get(ORDERS+db.second,bob,404);
                    db.bind(subject(bob),8);
                    own(db.first,alice);
                    own(db.second,bob);
                    own(db.first,old);
                    assertEquals(2,alternate.count("order-read request="));
                    assertEquals(5,primary.count("order-read request="));
                    split.assertRedacted(secrets.toArray(String[]::new));
                }
                edge.put("ORDER_CANARY","false");
                var before=db.snapshot();
                try (var stable=new EdgeChild("gateway",edge)) {
                    gateway=stable;
                    get("/api/merchant/status",shop,200);
                    get("/api/platform/status",staff,200);
                    get("/api/buyer/status",alice,200);
                    get(path,shop,403);
                    get(path,staff,403);
                    get(path,idToken,401);
                    get(path+"?buyer=7",bob,404);
                    get("/query",alice,404);
                    assertEquals(5,primary.count("order-read request="));
                    assertEquals(2,alternate.count("order-read request="));
                    own(db.first,alice);
                    String marker=requests.stream().filter(id->primary.contains("online-rpc request="+id)
                            && stable.contains("ingress request="+id)).findFirst().orElseThrow();
                    assertTrue(app.contains("online-check request="+marker));
                    assertTrue(primary.contains("order-read request="+marker));
                    assertTrue(get(path,bob,404).body().equals(get(ORDERS+UUID.randomUUID(),bob,404).body()));
                    get(ORDERS+db.second,alice,404);
                    own(db.first,old);
                    page(LIST,old,db.first);
                    page(ORDERS+"before/"+db.first,alice,null);
                    var target=Map.of("id",DeviceIT.sid(lab,device).toString());
                    var race=IdentityRaceIT.race(lab.db(),"SELECT id FROM identity.account WHERE domain='BUYER' FOR UPDATE",
                            ()->a.post(app,"/auth/buyer/revoke",target),()->get(path,old,401));
                    assertEquals(200,race.getFirst().statusCode());
                    get(path,old,401);
                    get(LIST,old,401);
                    own(db.first,alice);
                    own(db.second,bob);
                    app.close();
                    get(path,alice,503);
                    long unavailable=micros.getLast();
                    assertTrue(unavailable<6_500_000);
                    get(LIST,alice,503);
                    identity.remove("IDENTITY_BOOTSTRAP_EMAIL");
                    var restored=lab.start(identity);
                    long recovery=awaitRecovery(db.first,alice);
                    page(LIST,alice,db.first);
                    assertEquals(202,a.post(restored,"/buyer/forgot",MAIL).statusCode());
                    String reset=mail.take().token();
                    secrets.add(reset);
                    // The bootstrap invitation and the password reset each delivered one synthetic message.
                    VerificationIT.await(()->Boolean.TRUE.equals(lab.db().queryForObject(
                            "SELECT count(*)=2 FROM identity.audit WHERE event='MAIL_DELIVERED'",Boolean.class)));
                    assertEquals(200,a.post(restored,"/buyer/reset",Map.of("token",reset,"password",Login.random())).statusCode());
                    get(path,alice,401);
                    get("/api/buyer/status",alice,401);
                    get("/api/merchant/status",shop,200);
                    get("/api/platform/status",staff,200);
                    own(db.second,bob);
                    lab.db().update("UPDATE identity.account SET status='DISABLED' WHERE id=?",subject(bob));
                    get(ORDERS+db.second,bob,401);
                    assertEquals(2,alternate.count("order-read request="));
                    assertEquals(before,db.snapshot());
                    int reads=primary.count("order-read request=")+alternate.count("order-read request=");
                    int rpc=primary.count("online-rpc request=")+alternate.count("online-rpc request=");
                    assertEquals(26+reconnectDenials,reads);
                    assertEquals(reads-3,rpc);
                    assertEquals(34+reconnectDenials,requests.size());
                    assertEquals(2+reconnectDenials,results.get(503));
                    for (var request:requests) {
                        String text="online-rpc request="+request;
                        assertTrue(primary.count(text)+alternate.count(text)<=1);
                    }
                    String[] forbidden=secrets.toArray(String[]::new);
                    stable.assertRedacted(forbidden);
                    primary.assertRedacted(forbidden);
                    alternate.assertRedacted(forbidden);
                    lab.assertRedacted(forbidden);
                    System.out.println("M7-C reconnectDenials="+reconnectDenials+" recoveryUs="+recovery);
                    System.out.println("M7-C edge="+results+" samplesUs="+micros+" unavailableUs="+unavailable);
                    System.out.println("M7-C requests="+requests.size()+" reads="+reads+" rpc="+rpc
                            +" correlation="+marker+" tables=13 rows="+before.size()
                            +" changed=0 split=2/2 afterOff=0 revokedInFlight=401 afterCommit=401");
                }
            }
        }
    }

    private static UUID subject(String token) throws Exception {
        return UUID.fromString(SignedJWT.parse(token).getJWTClaimsSet().getSubject());
    }
}
