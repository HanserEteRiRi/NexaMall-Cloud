package com.nexamall.access;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.*;

/** Private, network-specific service identities. Each listener accepts a single caller role. */
public final class ServiceTls {
    private static final String HOST = "127.0.0.1";

    private ServiceTls() {}

    public static SSLContext context(Path directory, String role, String peer)
            throws GeneralSecurityException, IOException {
        return context(directory, role, peer, PcNetwork.current());
    }

    public static SSLContext context(Path directory, String role, String peer, PcNetwork network)
            throws GeneralSecurityException, IOException {
        var context = SSLContext.getInstance("TLS");
        context.init(keys(directory, role, network).getKeyManagers(),
                trust(directory, peer, network).getTrustManagers(), null);
        return context;
    }

    public static HttpsServer server(Path directory, String role, String peer, int port)
            throws GeneralSecurityException, IOException {
        var context = context(directory, role, peer);
        var server = HttpsServer.create(new InetSocketAddress(PcNetwork.current().bind(), port), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context) {
            @Override
            public void configure(HttpsParameters parameters) {
                var tls = getSSLContext().getDefaultSSLParameters();
                tls.setNeedClientAuth(true);
                parameters.setSSLParameters(tls);
            }
        });
        return server;
    }

    private static X509Certificate certificate(Path path) throws IOException, CertificateException {
        try (var input = Files.newInputStream(path)) {
            var cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input);
            cert.checkValidity();
            return cert;
        }
    }

    private static void checkRole(X509Certificate leaf, String role, PcNetwork network) throws CertificateException {
        var names = leaf.getSubjectAlternativeNames();
        if (role == null || !Set.of("identity", "trade", "gateway", "merchant").contains(role)
                || leaf.getBasicConstraints() >= 0 || names == null) {
            throw new CertificateException("Invalid service identity");
        }
        if (network == PcNetwork.ISOLATED) {
            if (names.size() != 1 || !names.contains(java.util.List.of(2, network.host(role)))) {
                throw new CertificateException("Expected only the registered service DNS name");
            }
            return;
        }
        boolean dns = false;
        boolean ip = false;
        for (var name : names) {
            if (Integer.valueOf(2).equals(name.get(0))) {
                if (!(role + ".test").equals(name.get(1))) {
                    throw new CertificateException("Unexpected service name");
                }
                dns = true;
            }
            if (Integer.valueOf(7).equals(name.get(0)) && HOST.equals(name.get(1))) ip = true;
        }
        if (!dns || !ip) throw new CertificateException("Missing service SAN");
    }

    public static KeyManagerFactory keys(Path directory, String role)
            throws GeneralSecurityException, IOException {
        return keys(directory, role, PcNetwork.current());
    }

    private static KeyManagerFactory keys(Path directory, String role, PcNetwork network)
            throws GeneralSecurityException, IOException {
        var leaf = certificate(directory.resolve("cert.pem"));
        checkRole(leaf, role, network);
        leaf.verify(certificate(directory.resolve("ca.pem")).getPublicKey());
        String pem = Files.readString(directory.resolve("key.pem"))
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "");
        var spec = new PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(pem));
        var key = KeyFactory.getInstance("RSA").generatePrivate(spec);
        var proof = Signature.getInstance("SHA256withRSA");
        proof.initSign(key);
        proof.update(leaf.getEncoded());
        byte[] signature = proof.sign();
        proof.initVerify(leaf);
        proof.update(leaf.getEncoded());
        if (!proof.verify(signature)) throw new InvalidKeyException("Service key mismatch");

        var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        char[] password = new char[0];
        store.setKeyEntry(role, key, password, new X509Certificate[] {leaf});
        var factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(store, password);
        return factory;
    }

    public static TrustManagerFactory trust(Path directory, String peer)
            throws GeneralSecurityException, IOException {
        return trust(directory, peer, PcNetwork.current());
    }

    public static TrustManagerFactory trust(Path directory, String peer, PcNetwork network)
            throws GeneralSecurityException, IOException {
        return factory(directory, peer, Map.of(), network);
    }

    public static TrustManagerFactory upstream(Path directory, Map<Integer, String> roles)
            throws GeneralSecurityException, IOException {
        if (roles.keySet().stream().anyMatch(port -> port < 1 || port > 65535)) {
            throw new IllegalArgumentException("Invalid upstream port");
        }
        return factory(directory, null, Map.copyOf(roles), PcNetwork.current());
    }

    private static TrustManagerFactory factory(Path directory, String peer, Map<Integer, String> roles, PcNetwork network)
            throws GeneralSecurityException, IOException {
        var ca = certificate(directory.resolve("ca.pem"));
        if (ca.getBasicConstraints() < 0) throw new CertificateException("Expected a CA");
        var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("ca", ca);
        var pkix = TrustManagerFactory.getInstance("PKIX");
        pkix.init(store);
        var delegate = (X509ExtendedTrustManager) pkix.getTrustManagers()[0];
        var manager = new ServiceTrust(delegate, peer, roles, network);
        return new TrustManagerFactory(new FixedTrust(manager), pkix.getProvider(), pkix.getAlgorithm()) {};
    }

    // Netty consumes a factory. Reinitialization must never replace the private CA or role policy.
    private static final class FixedTrust extends TrustManagerFactorySpi {
        private final TrustManager manager;

        FixedTrust(TrustManager manager) {
            this.manager = manager;
        }

        @Override
        protected TrustManager[] engineGetTrustManagers() {
            return new TrustManager[] {manager};
        }

        @Override
        protected void engineInit(KeyStore store) throws KeyStoreException {
            throw new KeyStoreException("Fixed service trust");
        }

        @Override
        protected void engineInit(ManagerFactoryParameters parameters) throws InvalidAlgorithmParameterException {
            throw new InvalidAlgorithmParameterException("Fixed service trust");
        }
    }

    private static final class ServiceTrust extends X509ExtendedTrustManager {
        private final X509ExtendedTrustManager pkix;
        private final String peer;
        private final Map<Integer, String> roles;

        private final PcNetwork network;

        ServiceTrust(X509ExtendedTrustManager pkix, String peer, Map<Integer, String> roles, PcNetwork network) {
            this.network = network;
            this.pkix = pkix;
            this.peer = peer;
            this.roles = roles;
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return pkix.getAcceptedIssuers();
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
            pkix.checkClientTrusted(chain, auth);
            checkRole(chain[0], peer, network);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String auth, Socket socket) throws CertificateException {
            pkix.checkClientTrusted(chain, auth, socket);
            checkRole(chain[0], peer, network);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String auth, SSLEngine engine) throws CertificateException {
            pkix.checkClientTrusted(chain, auth, engine);
            checkRole(chain[0], peer, network);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
            pkix.checkServerTrusted(chain, auth);
            checkRole(chain[0], peer, network);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String auth, Socket socket) throws CertificateException {
            pkix.checkServerTrusted(chain, auth, socket);
            checkRole(chain[0], peer != null || socket == null ? peer : roles.get(socket.getPort()), network);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String auth, SSLEngine engine) throws CertificateException {
            pkix.checkServerTrusted(chain, auth, engine);
            checkRole(chain[0], peer != null || engine == null ? peer : roles.get(engine.getPeerPort()), network);
        }
    }
}
