package com.nexamall.telemetry;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;

import javax.sql.DataSource;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.micrometer.metrics.autoconfigure.MeterRegistryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

@AutoConfiguration
@ConditionalOnProperty(name = "nm.metrics.enabled", havingValue = "true")
public final class TelemetryConfiguration {
    @Bean(destroyMethod = "close")
    LedgerMetrics ledgerMetrics(DataSource db, Environment env) {
        return new LedgerMetrics(db, env.getRequiredProperty("nm.service"), env.getRequiredProperty("nm.role"));
    }

    @Bean(destroyMethod = "close")
    AutoCloseable tracing(DataSource db, Environment env) {
        return Signals.start(env.getRequiredProperty("nm.service"), env.getRequiredProperty("nm.role"),
                env.getProperty("HOSTNAME", "local"), db, env.getProperty("nm.tracing.enabled", Boolean.class, false));
    }

    @Bean
    MeterRegistryCustomizer<PrometheusMeterRegistry> serviceTags(Environment env) {
        String service = env.getRequiredProperty("nm.service");
        String role = env.getRequiredProperty("nm.role");
        if (!Set.of("trade", "inventory", "payment", "channel").contains(service)
                || !Set.of("server", "api", "worker", "consumer").contains(role)) {
            throw new IllegalArgumentException("Unknown metrics identity");
        }
        return registry -> registry.config().commonTags("service", service, "role", role)
                .meterFilter(new MeterFilter() {
                    @Override
                    public DistributionStatisticConfig configure(Meter.Id id, DistributionStatisticConfig config) {
                        if (!id.getName().equals("nm.calls")) return config;
                        return DistributionStatisticConfig.builder().serviceLevelObjectives(
                                1e6, 5e6, 1e7, 2.5e7, 5e7, 1e8, 2.5e8, 5e8, 1e9, 2.5e9, 5e9, 1e10)
                                .expiry(Duration.ofMinutes(2)).build().merge(config);
                    }
                });
    }

    @Bean(destroyMethod = "close")
    AutoCloseable internalMetrics(HealthEndpoint health, PrometheusMeterRegistry registry, Environment env)
            throws IOException {
        String address = switch (env.getProperty("nm.metrics.mode", "local")) {
            case "local" -> "127.0.0.1";
            case "container" -> "0.0.0.0";
            default -> throw new IllegalArgumentException("Unexpected metrics binding");
        };
        var server = HttpServer.create(new InetSocketAddress(address,
                env.getProperty("nm.metrics.port", Integer.class, 9464)), 4);
        server.createContext("/", request -> {
            try (request) {
                if (!"GET".equals(request.getRequestMethod()) || request.getRequestURI().getRawQuery() != null) {
                    request.sendResponseHeaders(404, -1);
                    return;
                }
                switch (request.getRequestURI().getRawPath()) {
                    case "/actuator/health" -> {
                        boolean up = Status.UP.equals(health.health().getStatus());
                        send(request, up ? 200 : 503, "application/json", up ? "{\"status\":\"UP\"}" : "{\"status\":\"DOWN\"}");
                    }
                    case "/actuator/prometheus" ->
                            send(request, 200, "text/plain; version=0.0.4; charset=utf-8", registry.scrape());
                    default -> request.sendResponseHeaders(404, -1);
                }
            }
        });
        server.start();
        return () -> server.stop(0);
    }

    private static void send(HttpExchange request, int status, String type, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        request.getResponseHeaders().set("Content-Type", type);
        request.sendResponseHeaders(status, bytes.length);
        request.getResponseBody().write(bytes);
    }
}
