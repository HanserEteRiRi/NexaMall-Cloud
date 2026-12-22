package com.nexamall.identity;

import com.nexamall.access.ServiceTls;
import com.sun.net.httpserver.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="nm.tls.dir")
final class InternalStatus implements AutoCloseable {
    private final HttpsServer server;
    private final Devices devices;
    private final ExecutorService executor=Executors.newFixedThreadPool(4);

    InternalStatus(Devices devices) throws Exception {
        this.devices=devices;
        server=ServiceTls.server(Path.of(System.getenv("NM_TLS_DIR")),"identity","gateway",
                Integer.parseInt(System.getenv("NM_STATUS_PORT")));
        server.createContext("/",this::status);
        server.setExecutor(executor);
        server.start();
        LoggerFactory.getLogger(InternalStatus.class).info("status-ready port={}",server.getAddress().getPort());
    }

    private void status(HttpExchange e) throws IOException {
        long start=System.nanoTime();
        try (e) {
            int result=404;
            String request=e.getRequestHeaders().getFirst("X-Request-Id");
            String area=switch(e.getRequestURI().toString()) {
                case "/internal/buyer/status" -> "buyer";
                case "/internal/merchant/status" -> "merchant";
                case "/internal/platform/status" -> "platform";
                default -> null;
            };
            if (area!=null && "GET".equals(e.getRequestMethod()) && request!=null
                    && request.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                var auth=e.getRequestHeaders().get("Authorization");
                try {
                    result=auth!=null && auth.size()==1 && auth.getFirst().startsWith("Bearer ")
                            && devices.online(area,auth.getFirst().substring(7)) ? 200 : 401;
                } catch (RuntimeException unavailable) {
                    result=503;
                }
                LoggerFactory.getLogger(InternalStatus.class).info("status request={} result={} us={}",
                        request,result,(System.nanoTime()-start)/1000);
            }
            byte[] body=(result==200 ? "{\"active\":true}" : result==401 ? "{\"error\":\"UNAUTHORIZED\"}"
                    : result==404 ? "{\"error\":\"NOT_FOUND\"}" : "{\"error\":\"SERVICE_UNAVAILABLE\"}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            e.getResponseHeaders().set("Content-Type","application/json");
            e.sendResponseHeaders(result,body.length);
            e.getResponseBody().write(body);
        }
    }

    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
