package com.nexamall.trade;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import com.nexamall.access.AccessPolicy;
import com.nexamall.access.ServiceTls;
import com.sun.net.httpserver.HttpExchange;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jwt.*;
import tools.jackson.databind.json.JsonMapper;

/** Separate process. Never starts the local command API, migrations or workers. */
final class OrderServer {
    private static final String UUID_PATTERN="[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final Pattern ORDER=Pattern.compile("/internal/buyer/orders(?:/(before/)?("+UUID_PATTERN+"))?");
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private final AtomicLong calls=new AtomicLong();
    private final OnlineClient online;
    private final NimbusJwtDecoder decoder;
    private final OrderReader reader;

    private OrderServer(OrderReader reader,OnlineClient online) throws Exception {
        this.reader=reader;
        this.online=online;
        var key=AccessPolicy.trustedKey();
        decoder=NimbusJwtDecoder.withPublicKey(key).build();
        decoder.setJwtValidator(new AccessPolicy(key));
    }

    static void run() throws Exception {
        var env=System.getenv();
        if (!"trade_reader".equals(env.get("SPRING_DATASOURCE_USERNAME")))
            throw new IllegalArgumentException("Dedicated database reader required");
        var dir=Path.of(env.get("NM_TLS_DIR"));
        try (var pool=new HikariDataSource();
             var online=new OnlineClient(dir,Integer.parseInt(env.get("NM_GRPC_PORT")));
             var threads=Executors.newFixedThreadPool(8)) {
            pool.setJdbcUrl(env.get("SPRING_DATASOURCE_URL"));
            pool.setUsername("trade_reader");
            pool.setPassword(env.get("SPRING_DATASOURCE_PASSWORD"));
            pool.setMaximumPoolSize(4);
            pool.setConnectionTimeout(750);
            pool.setReadOnly(true);
            pool.addDataSourceProperty("socketTimeout","2");
            pool.addDataSourceProperty("connectTimeout","1");
            var app=new OrderServer(new OrderReader(pool),online);
            var server=ServiceTls.server(dir,"trade","gateway",Integer.parseInt(env.get("ORDER_PORT")));
            server.createContext("/",app::handle);
            server.setExecutor(threads);
            server.start();
            try {
                LoggerFactory.getLogger(OrderServer.class).info("orders-ready port={}",server.getAddress().getPort());
                if (Boolean.parseBoolean(env.get("ORDER_EXIT_ON_EOF"))) {
                    System.in.transferTo(java.io.OutputStream.nullOutputStream());
                } else {
                    new CountDownLatch(1).await();
                }
            } finally {
                server.stop(0);
            }
        }
    }

    private record Reply(int status,Object body) {}

    private Reply read(HttpExchange e,UUID request) {
        var path=ORDER.matcher(e.getRequestURI().toString());
        if (!"GET".equals(e.getRequestMethod()) || !path.matches())
            return new Reply(404,Map.of("error","NOT_FOUND"));
        var auth=e.getRequestHeaders().get("Authorization");
        var invalid=new Reply(401,Map.of("error","UNAUTHORIZED"));
        if (auth==null || auth.size()!=1 || !auth.getFirst().startsWith("Bearer ")) return invalid;
        String raw=auth.getFirst().substring(7);
        Jwt jwt;
        try {
            jwt=decoder.decode(raw);
        } catch (JwtException | IllegalArgumentException rejected) {
            return invalid;
        }
        if (!AccessPolicy.permits(jwt,"buyer")) return new Reply(403,Map.of("error","FORBIDDEN"));
        String issuer=jwt.getClaimAsString("iss"), domain=jwt.getClaimAsString("domain");
        UUID subject=UUID.fromString(Objects.requireNonNull(jwt.getSubject()));
        String key=path.group(2);
        UUID id=key==null ? null : UUID.fromString(key);
        Object result=id==null || path.group(1)!=null
                ? reader.page(issuer,domain,subject,id) : reader.read(issuer,domain,subject,id);
        // Recheck immediately before disclosure, even for an absent row.
        if (!online.check(raw,request)) return invalid;
        return result==null ? new Reply(404,Map.of("error","NOT_FOUND")) : new Reply(200,result);
    }

    private void handle(HttpExchange e) throws IOException {
        long start=System.nanoTime();
        long count=calls.incrementAndGet();
        try (e) {
            var ids=e.getRequestHeaders().get("X-Request-Id");
            boolean valid=ids!=null && ids.size()==1 && ids.getFirst().matches(UUID_PATTERN);
            UUID request=valid ? UUID.fromString(ids.getFirst()) : UUID.randomUUID();
            Reply reply;
            try {
                reply=valid ? read(e,request) : new Reply(401,Map.of("error","UNAUTHORIZED"));
            } catch (RuntimeException unavailable) {
                reply=new Reply(503,Map.of("error","SERVICE_UNAVAILABLE"));
            }
            var body=JSON.writeValueAsBytes(reply.body());
            LoggerFactory.getLogger(OrderServer.class).info("order-read request={} count={} result={} elapsedUs={}",
                    request,count,reply.status(),(System.nanoTime()-start)/1000);
            e.getResponseHeaders().set("Content-Type","application/json");
            e.getResponseHeaders().set("Cache-Control","no-store");
            e.sendResponseHeaders(reply.status(),body.length);
            e.getResponseBody().write(body);
        }
    }
}
