package com.nexamall.gateway;

import java.io.IOException;
import com.nexamall.access.AccessPolicy;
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
import org.springframework.web.server.*;
import reactor.core.publisher.Mono;

@SpringBootApplication
public class GatewayApplication {
    static final List<String> AREAS = List.of("buyer","merchant","platform");

    private static final java.util.regex.Pattern ORDER = java.util.regex.Pattern.compile(
            "/api/buyer/orders/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    public static void main(String[] args) throws IOException {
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

    @Bean
    @Order(-200)
    WebFilter ingress() {
        return (exchange,chain)->{
            var req=exchange.getRequest();
            var headers=exchange.getResponse().getHeaders();
            String id=UUID.randomUUID().toString();
            headers.set("X-Request-Id",id);
            headers.setCacheControl("no-store");
            String path=req.getURI().getRawPath();
            if (req.getMethod()!=HttpMethod.GET || req.getURI().getRawQuery()!=null
                    || !ORDER.matcher(path).matches() && AREAS.stream().noneMatch(a->path.equals("/api/"+a+"/status"))) return stop(exchange,404);
            var auth=req.getHeaders().getOrEmpty(HttpHeaders.AUTHORIZATION);
            if (auth.size()!=1 || !auth.getFirst().matches("(?i)Bearer [A-Za-z0-9_.-]+")) return stop(exchange,401);
            var clean=req.mutate().headers(h->{
                h.clear();
                h.set(HttpHeaders.AUTHORIZATION,"Bearer "+auth.getFirst().substring(7));
                h.set("X-Request-Id",id);
            }).build();
            return chain.filter(exchange.mutate().request(clean).build()).onErrorResume(e->stop(exchange,503));
        };
    }

    @Bean
    SecurityWebFilterChain security(ServerHttpSecurity http) {
        return http.authorizeExchange(a->a.anyExchange().authenticated())
                .oauth2ResourceServer(o->o.jwt(Customizer.withDefaults())
                        .authenticationEntryPoint((e,x)->stop(e,401)))
                .logout(l->l.disable()).requestCache(c->c.disable()).build();
    }

    @Bean
    RouteLocator routes(RouteLocatorBuilder builder,@Value("${IDENTITY_PORT:9081}") int port,@Value("${ORDER_PORT:0}") int orderPort) {
        var routes=builder.routes();
        for (String area:AREAS) {
            routes.route(area+"-status",r->r.path("/api/"+area+"/status").and().method(HttpMethod.GET)
                    .filters(f->f.filter((e,chain)->e.<org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken>getPrincipal()
                            .flatMap(p->AccessPolicy.permits(p.getToken(),area)
                                    ? chain.filter(e) : stop(e,403)))
                            .removeRequestHeader("Cookie").setPath("/internal/"+area+"/status"))
                    .uri("https://127.0.0.1:"+port));
        }
        if (orderPort>0) {
            routes.route("buyer-orders",r->r.path("/api/buyer/orders/{id}").and().method(HttpMethod.GET)
                    .filters(f->f.filter((e,chain)->e.<org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken>getPrincipal()
                            .flatMap(p->AccessPolicy.permits(p.getToken(),"buyer")
                                    ? chain.filter(e) : stop(e,403)))
                            .setPath("/internal/buyer/orders/{id}"))
                    .uri("https://127.0.0.1:"+orderPort));
        }
        return routes.build();
    }
}
