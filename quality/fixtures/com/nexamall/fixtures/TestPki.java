package com.nexamall.fixtures;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.util.io.pem.PemObject;
import org.bouncycastle.util.io.pem.PemWriter;

public final class TestPki {
    private final Path directory;

    public TestPki(Path directory) throws Exception {
        this(directory, false);
    }

    public TestPki(Path directory, boolean isolated) throws Exception {
        this.directory = directory;
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var ca = generator.generateKeyPair();
        var issuer = new X500Name("CN=NexaMall-test-" + UUID.randomUUID());
        var signer = new JcaContentSignerBuilder("SHA256withRSA");
        var root = certificate(issuer, issuer, ca, 1)
                .addExtension(Extension.basicConstraints, true, new BasicConstraints(0))
                .addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign))
                .build(signer.build(ca.getPrivate()));
        int serial = 2;
        for (String role : List.of("identity", "trade", "gateway", "merchant")) {
            var keys = generator.generateKeyPair();
            var host = role + (isolated ? ".pc.svc.cluster.local" : ".test");
            var dns = new GeneralName(GeneralName.dNSName, host);
            var names = isolated ? new GeneralNames(dns) : new GeneralNames(new GeneralName[] {
                    dns, new GeneralName(GeneralName.iPAddress, "127.0.0.1")});
            var purpose = new ExtendedKeyUsage(new KeyPurposeId[] {
                    KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth});
            var leaf = certificate(issuer, new X500Name("CN=" + host), keys, serial++)
                    .addExtension(Extension.basicConstraints, true, new BasicConstraints(false))
                    .addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature))
                    .addExtension(Extension.extendedKeyUsage, false, purpose)
                    .addExtension(Extension.subjectAlternativeName, false, names)
                    .build(signer.build(ca.getPrivate()));
            var path = Files.createDirectories(dir(role));
            write(path.resolve("ca.pem"), "CERTIFICATE", root.getEncoded());
            write(path.resolve("cert.pem"), "CERTIFICATE", leaf.getEncoded());
            write(path.resolve("key.pem"), "PRIVATE KEY", keys.getPrivate().getEncoded());
        }
    }

    public Path dir(String role) {
        return directory.resolve(role);
    }

    private static JcaX509v3CertificateBuilder certificate(X500Name issuer, X500Name subject, KeyPair keys, int serial) {
        var now = Instant.now();
        return new JcaX509v3CertificateBuilder(issuer, BigInteger.valueOf(serial),
                Date.from(now.minusSeconds(60)), Date.from(now.plusSeconds(3600)), subject, keys.getPublic());
    }

    private static void write(Path path, String type, byte[] encoded) throws IOException {
        try (var writer = new PemWriter(Files.newBufferedWriter(path))) {
            writer.writeObject(new PemObject(type, encoded));
        }
    }
}
