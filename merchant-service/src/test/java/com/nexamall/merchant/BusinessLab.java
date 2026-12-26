package com.nexamall.merchant;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.nexamall.access.MerchantRoute;
import com.nexamall.fixtures.MerchantLab;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

final class BusinessLab implements AutoCloseable {
    private final MerchantLab lab = new MerchantLab();
    private final ConfigurableApplicationContext context;
    final JdbcTemplate db = lab.db();
    final MerchantService service;
    final Actor owner = actor("MERCHANT");
    final Actor other = actor("MERCHANT");
    final Actor reviewer = actor("PLATFORM");

    BusinessLab() throws Exception {
        this(null);
    }

    BusinessLab(Clearance clearance) throws Exception {
        try {
            db.update("INSERT INTO merchant.reviewer(subject) VALUES (?)", reviewer.subject());
            var env = lab.env();
            context = new SpringApplicationBuilder(MerchantApplication.class)
                    .web(WebApplicationType.NONE)
                    .initializers(app -> {
                        if (clearance != null) app.getBeanFactory().registerSingleton("testClearance",clearance);
                    })
                    .run("--spring.datasource.url=" + env.get("SPRING_DATASOURCE_URL"),
                            "--spring.datasource.username=" + env.get("SPRING_DATASOURCE_USERNAME"),
                            "--spring.datasource.password=" + env.get("SPRING_DATASOURCE_PASSWORD"));
            try {
                service = context.getBean(MerchantService.class);
            } catch (RuntimeException | Error failure) {
                context.close();
                throw failure;
            }
        } catch (RuntimeException | Error failure) {
            lab.close();
            throw failure;
        }
    }

    static Actor actor(String domain) {
        return new Actor(domain, UUID.randomUUID(), UUID.randomUUID());
    }

    String call(Actor actor, String path, String key, Map<String,Object> body) {
        var route = Objects.requireNonNull(MerchantRoute.match(body == null ? "GET" : "POST", path), path);
        var request = new Actor(actor.domain(), actor.subject(), UUID.randomUUID());
        return service.execute(request, route, path, key, body == null ? Map.of() : body);
    }

    String upload(Actor actor, String key) {
        return id(call(actor, "/api/merchant/materials", key,
                Map.of("type", "text/plain", "content", "SYNTHETIC-proof")));
    }

    String apply(Actor actor, String key, String legal, String proof, String category) {
        return id(call(actor, "/api/merchant/applications", key, Map.of("legalName", legal,
                "contact", "Test Contact", "materials", List.of(proof), "categories", List.of(category))));
    }

    private static String id(String response) {
        return UUID.fromString((String) MerchantService.JSON.readValue(response, Map.class).get("id")).toString();
    }

    @Override
    public void close() throws IOException {
        try (lab) {
            context.close();
        }
    }
}
