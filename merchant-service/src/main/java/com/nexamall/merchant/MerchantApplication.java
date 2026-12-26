package com.nexamall.merchant;

import java.io.IOException;
import java.io.OutputStream;

import org.flywaydb.core.Flyway;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootApplication
public class MerchantApplication {
    public static void main(String[] args) throws IOException {
        com.nexamall.access.PcNetwork.check("merchant", System.getenv(), args);
        var env = System.getenv();
        var user = env.get("SPRING_DATASOURCE_USERNAME");
        var mode = env.getOrDefault("MERCHANT_MODE", "serve");
        if ("migrate".equals(mode) && "merchant_migrate".equals(user)) {
            Flyway.configure().dataSource(env.get("SPRING_DATASOURCE_URL"), user,
                    env.get("SPRING_DATASOURCE_PASSWORD")).cleanDisabled(true).load().migrate();
            return;
        }
        if (!"serve".equals(mode) || !"merchant_app".equals(user) || args.length != 0) {
            throw new IllegalArgumentException("Unexpected merchant process configuration");
        }
        var context = SpringApplication.run(MerchantApplication.class);
        var db = context.getBean(JdbcTemplate.class);
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT current_user='merchant_app' AND current_database()='merchant'
                   AND NOT has_schema_privilege('merchant','CREATE')
                   AND NOT has_table_privilege('merchant.reviewer','INSERT,UPDATE,DELETE,TRUNCATE')
                """, Boolean.class))) {
            context.close();
            throw new IllegalStateException("Restricted merchant database role required");
        }
        LoggerFactory.getLogger(MerchantApplication.class).info("merchant-ready categories={}",
                context.getBean(CategoryMapper.class).selectCount(null));
        if (Boolean.parseBoolean(env.get("MERCHANT_EXIT_ON_EOF"))) {
            try (context) {
                System.in.transferTo(OutputStream.nullOutputStream());
            }
        }
    }
}
