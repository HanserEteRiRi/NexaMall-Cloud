package com.nexamall.trade;

import java.util.Map;
import java.util.UUID;

import com.nexamall.access.AccessPolicy;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** One-shot database jobs for the isolated PC demonstration. No Spring context or listeners. */
final class TradeSetup {
    private TradeSetup() {}

    static void run(Map<String, String> env, String... args) {
        boolean migrate = "migrate".equals(env.get("TRADE_ROLE"));
        if ((!migrate && !"prepare".equals(env.get("TRADE_ROLE"))) || args.length != 0
                || env.containsKey("NM_PC_NETWORK") || env.containsKey("SPRING_PROFILES_ACTIVE")
                || env.containsKey("SPRING_APPLICATION_JSON") || env.containsKey("TRADE_ACTION")
                || (migrate && env.containsKey("PC_BUYER_ID")) || (!migrate && env.containsKey("PC_PREVIOUS"))) {
            throw new IllegalArgumentException("Invalid trade setup mode");
        }
        String user = migrate ? "trade_migrate" : "trade_seed";
        String url = env.get("SPRING_DATASOURCE_URL");
        String password = env.get("SPRING_DATASOURCE_PASSWORD");
        if (!user.equals(env.get("SPRING_DATASOURCE_USERNAME")) || password == null || password.isBlank()
                || url == null || !url.startsWith("jdbc:postgresql://")) {
            throw new IllegalArgumentException("Dedicated trade setup credentials required");
        }
        var source = new DriverManagerDataSource(url, user, password);
        var db = new JdbcTemplate(source);
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT current_database()='trade' AND session_user=current_user AND current_user=?
                """, Boolean.class, user))) {
            throw new IllegalStateException("Unexpected setup database or login");
        }
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        if (migrate) {
            var config = Flyway.configure().dataSource(source);
            switch (env.getOrDefault("PC_PREVIOUS", "false")) {
                case "true" -> config.target("15");
                case "false" -> { }
                default -> throw new IllegalArgumentException("Invalid migration target");
            }
            var flyway = config.load();
            flyway.migrate();
            flyway.validate();
            tx.executeWithoutResult(status -> grant(db));
        } else {
            String id = env.get("PC_BUYER_ID");
            if (id == null || !id.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
                throw new IllegalArgumentException("Synthetic buyer UUID required");
            }
            tx.executeWithoutResult(status -> prepare(db, UUID.fromString(id)));
        }
    }

    private static void grant(JdbcTemplate db) {
        db.execute("GRANT USAGE ON SCHEMA trade_access, trade TO trade_reader, trade_seed");
        db.execute("GRANT SELECT (issuer,domain,subject,buyer_id) ON trade_access.buyer_binding TO trade_reader, trade_seed");
        db.execute("GRANT SELECT (id,buyer_id,phase,currency,total) ON trade.purchase TO trade_reader, trade_seed");
        db.execute("GRANT SELECT (purchase_id,shop_id,total,fulfillment) ON trade.shop_order TO trade_reader, trade_seed");
        db.execute("GRANT INSERT (issuer,domain,subject,buyer_id) ON trade_access.buyer_binding TO trade_seed");
        db.execute("""
                GRANT SELECT (submit_key,request), INSERT (id,buyer_id,submit_key,request,currency,total,phase)
                ON trade.purchase TO trade_seed
                """);
        db.execute("GRANT INSERT (purchase_id,shop_id,total) ON trade.shop_order TO trade_seed");
        db.execute("""
                GRANT SELECT (purchase_id,shop_id,sku_id,quantity,unit_price,state),
                      INSERT (purchase_id,shop_id,sku_id,quantity,unit_price,reservation_id,state)
                ON trade.line TO trade_seed
                """);
    }

    private static void prepare(JdbcTemplate db, UUID subject) {
        // Serialize only fixture writers. Never attach an existing unbound purchase to a new identity.
        db.execute("SELECT pg_advisory_xact_lock(7303,7)");
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT NOT EXISTS (SELECT 1 FROM trade.purchase WHERE buyer_id=7)
                   AND NOT EXISTS (SELECT 1 FROM trade_access.buyer_binding WHERE buyer_id=7 OR subject=?)
                """, Boolean.class, subject))) {
            UUID id = Ids.v7();
            db.update("""
                    INSERT INTO trade.purchase(id,buyer_id,submit_key,request,currency,total,phase)
                    VALUES (?,7,'pc-demo','1:87:1,1:88:2,2:87:1','JPY',19500,'PREPARING')
                    """, id);
            db.update("INSERT INTO trade.shop_order(purchase_id,shop_id,total) VALUES (?,1,12000),(?,2,7500)", id, id);
            db.update("""
                    INSERT INTO trade.line(purchase_id,shop_id,sku_id,quantity,unit_price,reservation_id,state)
                    VALUES (?,1,87,1,8000,?,'NEW'),(?,1,88,2,2000,?,'NEW'),(?,2,87,1,7500,?,'NEW')
                    """, id, Ids.v7(), id, Ids.v7(), id, Ids.v7());
            db.update("""
                    INSERT INTO trade_access.buyer_binding(issuer,domain,subject,buyer_id) VALUES (?,'BUYER',?,7)
                    """, AccessPolicy.ISSUER, subject);
        }
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT (SELECT count(buyer_id) FROM trade.purchase WHERE buyer_id=7)=1 AND EXISTS (
                    SELECT 1 FROM trade.purchase p JOIN trade_access.buyer_binding b ON p.buyer_id=b.buyer_id
                    WHERE b.issuer=? AND b.domain='BUYER' AND b.subject=? AND b.buyer_id=7
                      AND p.submit_key='pc-demo' AND p.request='1:87:1,1:88:2,2:87:1'
                      AND p.phase='PREPARING' AND p.currency='JPY' AND p.total=19500
                      AND (SELECT count(shop_id)=2 AND bool_and(fulfillment='BLOCKED'
                               AND (shop_id,total) IN ((1,12000),(2,7500)))
                           FROM trade.shop_order WHERE purchase_id=p.id)
                      AND (SELECT count(sku_id)=3 AND bool_and(state='NEW'
                               AND (shop_id,sku_id,quantity,unit_price) IN ((1,87,1,8000),(1,88,2,2000),(2,87,1,7500)))
                           FROM trade.line WHERE purchase_id=p.id))
                """, Boolean.class, AccessPolicy.ISSUER, subject))) {
            throw new IllegalStateException("Conflicting trade fixture");
        }
    }
}
