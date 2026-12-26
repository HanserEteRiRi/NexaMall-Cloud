package com.nexamall.gateway;

import com.nexamall.access.ServiceTls;
import com.nexamall.fixtures.TestPki;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static com.nexamall.access.PcNetwork.ISOLATED;
import static org.junit.jupiter.api.Assertions.*;

class PcTlsTest {
    private static final int TIMEOUT_MS = 5000;

    @Test
    void isolatedNamesAndClientRoles(@TempDir Path directory) throws Exception {
        var pki = new TestPki(directory, true);
        var server = ServiceTls.context(pki.dir("identity"), "identity", "gateway", ISOLATED);
        var gateway = ServiceTls.context(pki.dir("gateway"), "gateway", "identity", ISOLATED);
        var trade = ServiceTls.context(pki.dir("trade"), "trade", "identity", ISOLATED);
        var anonymous = SSLContext.getInstance("TLS");
        anonymous.init(new KeyManager[0],
                ServiceTls.trust(pki.dir("gateway"), "identity", ISOLATED).getTrustManagers(), null);

        var host = ISOLATED.host("identity");
        assertEquals(new Failures(null, null), exchange(server, gateway, host));
        assertInstanceOf(SSLHandshakeException.class, exchange(server, gateway, ISOLATED.host("trade")).client());
        assertInstanceOf(SSLHandshakeException.class, exchange(server, gateway, "127.0.0.1").client());
        assertInstanceOf(SSLHandshakeException.class, exchange(server, trade, host).server());
        assertInstanceOf(SSLHandshakeException.class, exchange(server, anonymous, host).server());
    }

    private record Failures(IOException server, IOException client) {}

    private static Failures exchange(SSLContext server, SSLContext client, String host) throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                var listener = (SSLServerSocket) server.getServerSocketFactory()
                        .createServerSocket(0, 1, InetAddress.getLoopbackAddress());
                var tcp = new Socket()) {
            listener.setSoTimeout(TIMEOUT_MS);
            listener.setNeedClientAuth(true);
            var received = executor.submit(() -> accept(listener));
            tcp.connect(new InetSocketAddress(listener.getInetAddress(), listener.getLocalPort()), TIMEOUT_MS);
            IOException failure = null;
            // Layer TLS over the loopback connection so HTTPS checks the deployment DNS name.
            try (var socket = (SSLSocket) client.getSocketFactory()
                    .createSocket(tcp, host, listener.getLocalPort(), true)) {
                socket.setSoTimeout(TIMEOUT_MS);
                var parameters = socket.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(parameters);
                socket.startHandshake();
                // TLS 1.3 can reject the client after its local handshake completes.
                if (socket.getInputStream().read() != 1) failure = new EOFException("No authenticated reply");
            } catch (SSLException | SocketException rejected) {
                failure = rejected;
            }
            return new Failures(received.get(TIMEOUT_MS, TimeUnit.MILLISECONDS), failure);
        }
    }

    private static IOException accept(SSLServerSocket listener) throws IOException {
        try (var socket = (SSLSocket) listener.accept()) {
            socket.setSoTimeout(TIMEOUT_MS);
            socket.startHandshake();
            socket.getOutputStream().write(1);
            return null;
        } catch (SSLException | SocketException rejected) {
            return rejected;
        }
    }
}
