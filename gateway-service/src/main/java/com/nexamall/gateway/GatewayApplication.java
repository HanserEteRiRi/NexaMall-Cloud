package com.nexamall.gateway;

import java.io.IOException;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import com.nexamall.access.AccessPolicy;
import com.nexamall.access.MerchantRoute;
import java.util.*;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.server.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.csrf.CsrfWebFilter;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.web.server.*;
import reactor.core.publisher.Mono;

@SpringBootApplication
public class GatewayApplication {
    static final List<String> AREAS = List.of("buyer","merchant","platform");

    private static final java.util.regex.Pattern ORDER = java.util.regex.Pattern.compile(
            "/api/buyer/orders(?:/(?:before/)?[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12})?");

    public static void main(String[] args) throws IOException {
        var network = com.nexamall.access.PcNetwork.check("gateway", System.getenv(), args);
        if (network == com.nexamall.access.PcNetwork.ISOLATED) {
            args = new String[]{"--server.address=" + network.bind(), "--server.shutdown=graceful"};
        }
        var context = SpringApplication.run(GatewayApplication.class,args);
        var app = (ReactiveWebServerApplicationContext)context;
        LoggerFactory.getLogger(GatewayApplication.class).info("gateway-ready port={}",Objects.requireNonNull(app.getWebServer()).getPort());
        if (Boolean.parseBoolean(System.getenv("GATEWAY_EXIT_ON_EOF"))) {
            try (context) {
                System.in.transferTo(java.io.OutputStream.nullOutputStream());
            }
        }
    }

    @Bean
    ReactiveJwtDecoder decoder() throws Exception {
        var key = AccessPolicy.trustedKey();
        var decoder = NimbusReactiveJwtDecoder.withPublicKey(key).build();
        decoder.setJwtValidator(new AccessPolicy(key));
        return decoder;
    }

    static Mono<Void> stop(ServerWebExchange exchange,int status) {
        var response=exchange.getResponse();
        if (response.isCommitted()) return Mono.empty();
        var code=HttpStatus.valueOf(status);
        response.setStatusCode(code);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] body=("{\"error\":\""+code.name()+"\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }

    private final Buckets addresses=new Buckets(2048,160,80,System::nanoTime);
    private final Buckets paths=new Buckets(64,100,50,System::nanoTime);
    private static final String MERCHANT_ROUTE=MerchantRoute.class.getName();
    private static final String KEY="Idempotency-Key";
    private final java.util.concurrent.ConcurrentMap<String,java.util.concurrent.atomic.LongAdder> counts=
            new java.util.concurrent.ConcurrentHashMap<>();

    private void record(ServerWebExchange exchange,String id,String route,long start) {
        var status=exchange.getResponse().getStatusCode();
        int code=status==null ? 503 : status.value();
        var counter=counts.computeIfAbsent(route+"."+code,k->new java.util.concurrent.atomic.LongAdder());
        counter.increment();
        LoggerFactory.getLogger(GatewayApplication.class).info(
                "ingress request={} route={} result={} count={} elapsedUs={}",id,route,code,counter.sum(),
                (System.nanoTime()-start)/1000);
    }

    @Bean
    @Order(-200)
    WebFilter ingress(@Value("${MERCHANT_PORT:0}") int merchantPort) {
        return (exchange,chain)->{
            long start=System.nanoTime();
            var req=exchange.getRequest();
            var headers=exchange.getResponse().getHeaders();
            String id=UUID.randomUUID().toString();
            headers.set("X-Request-Id",id);
            headers.setCacheControl("no-store");
            String path=req.getURI().getRawPath();
            var input=req.getHeaders();
            boolean preflight=req.getMethod()==HttpMethod.OPTIONS;
            String method=preflight ? Objects.toString(input.getFirst(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD),"")
                    : req.getMethod().name();
            MerchantRoute merchant=merchantPort>0 ? MerchantRoute.match(method,path) : null;
            boolean write=merchant!=null && merchant.write();
            boolean orders=ORDER.matcher(path).matches();
            String area=merchant!=null ? merchant.area() : orders ? "buyer" : AREAS.stream().filter(a->path.equals("/api/"+a+"/status"))
                    .findFirst().orElse("unknown");
            String route=merchant!=null ? merchant.name() : orders ? "buyer-orders" : area+"-status";
            exchange.getResponse().beforeCommit(()->{
                record(exchange,id,route,start);
                return Mono.empty();
            });
            var socket=req.getRemoteAddress();
            if (socket==null || !addresses.take(socket.getAddress().getHostAddress())) return stop(exchange,429);
            if ((!preflight && !write && req.getMethod()!=HttpMethod.GET) || req.getURI().getRawQuery()!=null
                    || area.equals("unknown")) return stop(exchange,404);
            if (!paths.take(route)) return stop(exchange,429);

            var origins=input.getOrEmpty(HttpHeaders.ORIGIN);
            headers.setVary(List.of("Origin","Access-Control-Request-Method","Access-Control-Request-Headers"));
            if (preflight || !origins.isEmpty()) {
                String allowed="http://127.0.0.1:"+(9101+AREAS.indexOf(area));
                if (!origins.equals(List.of(allowed))) return stop(exchange,403);
                if (preflight) {
                    var methods=input.getOrEmpty(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD);
                    var requested=input.getOrEmpty(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS);
                    var expected=write ? HttpMethod.POST : HttpMethod.GET;
                    var fields=write ? List.of(HttpHeaders.AUTHORIZATION,HttpHeaders.CONTENT_TYPE,KEY)
                            : List.of(HttpHeaders.AUTHORIZATION);
                    if (!methods.equals(List.of(expected.name())) || requested.size()!=1
                            || !exactHeaders(requested.getFirst(),fields)) return stop(exchange,403);
                    headers.setAccessControlAllowMethods(List.of(expected));
                    headers.setAccessControlAllowHeaders(fields);
                    headers.setAccessControlAllowOrigin(allowed);
                    exchange.getResponse().setStatusCode(HttpStatus.NO_CONTENT);
                    return exchange.getResponse().setComplete();
                }
                headers.setAccessControlAllowOrigin(allowed);
                headers.setAccessControlExposeHeaders(List.of("X-Request-Id"));
            }
            var auth=input.getOrEmpty(HttpHeaders.AUTHORIZATION);
            if (auth.size()!=1 || !auth.getFirst().matches("(?i)Bearer [A-Za-z0-9_.-]+")) return stop(exchange,401);
            if (merchant!=null) {
                if (!validPayload(input,write)) return stop(exchange,400);
                exchange.getAttributes().put(MERCHANT_ROUTE,merchant);
            }
            var clean=req.mutate().headers(h->{
                h.clear();
                h.set(HttpHeaders.AUTHORIZATION,"Bearer "+auth.getFirst().substring(7));
                h.set("X-Request-Id",id);
                if (write) {
                    h.setContentType(MediaType.APPLICATION_JSON);
                    h.setContentLength(input.getContentLength());
                    h.set(KEY,input.getFirst(KEY));
                }
            }).build();
            return chain.filter(exchange.mutate().request(clean).build()).timeout(java.time.Duration.ofSeconds(6))
                    .onErrorResume(e->stop(exchange,503));
        };
    }

    private static boolean exactHeaders(String requested,List<String> allowed) {
        var remaining=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        remaining.addAll(allowed);
        for (String field:requested.split(",",-1)) if (!remaining.remove(field.trim())) return false;
        return remaining.isEmpty();
    }

    private static boolean validPayload(HttpHeaders input,boolean write) {
        if (input.containsHeader(HttpHeaders.TRANSFER_ENCODING) || input.containsHeader(HttpHeaders.CONTENT_ENCODING))
            return false;
        var lengths=input.getOrEmpty(HttpHeaders.CONTENT_LENGTH);
        if (!write) return lengths.isEmpty() || lengths.equals(List.of("0"));
        var types=input.getOrEmpty(HttpHeaders.CONTENT_TYPE);
        var keys=input.getOrEmpty(KEY);
        return types.size()==1 && MediaType.APPLICATION_JSON_VALUE.equalsIgnoreCase(types.getFirst())
                && keys.size()==1 && keys.getFirst().matches("[A-Za-z0-9_-]{1,64}")
                && lengths.size()==1 && lengths.getFirst().matches("[1-9][0-9]{0,4}") && input.getContentLength()<=16384;
    }

    @Bean
    SecurityWebFilterChain security(ServerHttpSecurity http) {
        return http.authorizeExchange(a->a.anyExchange().authenticated())
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .csrf(c->c.requireCsrfProtectionMatcher(exchange->{
                    // Ingress strips cookies and requires an explicit Bearer token on these writes.
                    MerchantRoute route=exchange.getAttribute(MERCHANT_ROUTE);
                    return route!=null && route.write() ? ServerWebExchangeMatcher.MatchResult.notMatch()
                            : CsrfWebFilter.DEFAULT_CSRF_MATCHER.matches(exchange);
                }))
                .oauth2ResourceServer(o->o.jwt(Customizer.withDefaults())
                        .authenticationEntryPoint((e,x)->stop(e,401)))
                .logout(l->l.disable()).requestCache(c->c.disable()).build();
    }

    @Bean
    RouteLocator routes(RouteLocatorBuilder builder,@Value("${IDENTITY_PORT:9081}") int port,
            @Value("${MERCHANT_PORT:0}") int merchantPort,
            @Value("${ORDER_PORT:0}") int orderPort,@Value("${ORDER_ALT_PORT:0}") int alternate,
            @Value("${ORDER_CANARY:false}") boolean canary,@Value("${ORDER_CONCURRENCY:8}") int concurrency,
            @Value("${USER_BURST:32}") int burst,@Value("${USER_REFILL:16}") int refill) {
        var routes=builder.routes();
        var network=com.nexamall.access.PcNetwork.current();
        String identity="https://"+network.host("identity")+":";
        String merchantEndpoint="https://"+network.host("merchant")+":";
        String orders="https://"+network.host("trade")+":";
        if (concurrency<1 || concurrency>8 || canary && (orderPort<=0 || alternate<=0))
            throw new IllegalArgumentException("Invalid route configuration");
        var slots=new java.util.concurrent.Semaphore(concurrency);
        var users=new Buckets(4096,burst,refill,System::nanoTime);
        var sequence=new java.util.concurrent.atomic.AtomicInteger();
        for (String area:AREAS) {
            routes.route(area+"-status",r->r.path("/api/"+area+"/status").and().method(HttpMethod.GET)
                    .filters(f->f.filter(permission(area,users,null)).setPath("/internal/"+area+"/status"))
                    .uri(identity+port));
        }
        if (merchantPort>0) {
            routes.route("merchant-service",r->r.predicate(e->e.getAttribute(MERCHANT_ROUTE)!=null)
                    .filters(f->f.filter((e,chain)->e.<JwtAuthenticationToken>getPrincipal().flatMap(p->{
                        MerchantRoute route=e.getRequiredAttribute(MERCHANT_ROUTE);
                        var jwt=p.getToken();
                        if (!route.permits(jwt)) return stop(e,403);
                        if (!users.take(route.area()+"."+jwt.getSubject())) return stop(e,429);
                        return chain.filter(e);
                    })))
                    .uri(merchantEndpoint+merchantPort));
        }
        if (orderPort>0) {
            routes.route("buyer-orders",r->r.predicate(e->ORDER.matcher(e.getRequest().getURI().getRawPath()).matches())
                    .and().method(HttpMethod.GET)
                    .filters(f->f.filter(permission("buyer",users,slots))
                            .rewritePath("^/api/","/internal/")
                            .filter((e,chain)->{
                                if (canary && (sequence.getAndIncrement() & 1)==1) {
                                    var uri=java.net.URI.create(orders+alternate+e.getRequest().getURI().getRawPath());
                                    e.getAttributes().put(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR,uri);
                                }
                                return chain.filter(e);
                            },RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER+1))
                    .uri(orders+orderPort));
        }
        return routes.build();
    }

    private static GatewayFilter permission(String area,Buckets users,java.util.concurrent.Semaphore slots) {
        return (e,chain)->e.<JwtAuthenticationToken>getPrincipal().flatMap(p->{
            var jwt=p.getToken();
            if (!AccessPolicy.permits(jwt,area)) return stop(e,403);
            if (!users.take(area+"."+jwt.getSubject())) return stop(e,429);
            if (slots==null) return chain.filter(e);
            if (!slots.tryAcquire()) return stop(e,429);
            return Mono.defer(()->chain.filter(e)).doFinally(done->slots.release());
        });
    }
}
