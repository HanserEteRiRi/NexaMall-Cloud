import java.sql.DriverManager;
import java.util.Set;
import org.flywaydb.core.Flyway;

/** Runs only in a migration Job, using the release image's JDBC driver, Flyway and SQL. */
public final class Migrate {
  public static void main(String[] args) throws Exception {
    String service = args[0];
    if (!Set.of("inventory", "trade", "payment", "channel").contains(service)) {
      throw new IllegalArgumentException("Unknown service");
    }
    String url = System.getenv("SPRING_DATASOURCE_URL");
    String user = System.getenv("DB_USER");
    String password = System.getenv("DB_PASSWORD");
    if (!user.equals(service + "_migrate")) {
      throw new IllegalArgumentException("Migration role required");
    }
    var flyway =
        Flyway.configure()
            .dataSource(url, user, password)
            .locations(
                args.length == 2
                    ? new String[] {"classpath:db/migration", "filesystem:/broken"}
                    : new String[] {"classpath:db/migration"})
            .cleanDisabled(true)
            .load();
    var result = flyway.migrate();
    flyway.validate();
    String schema = service.equals("inventory") ? "public" : service;
    String app = service + "_app";
    try (var db = DriverManager.getConnection(url, user, password);
        var sql = db.createStatement()) {
      db.setAutoCommit(false);
      sql.execute("GRANT USAGE ON SCHEMA " + schema + " TO " + app);
      sql.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA " + schema + " TO " + app);
      sql.execute("REVOKE ALL ON public.flyway_schema_history FROM " + app);
      sql.execute("GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA " + schema + " TO " + app);
      if (service.equals("trade")) {
        sql.execute("REVOKE ALL ON ALL TABLES IN SCHEMA trade FROM trade_api, trade_worker");
        sql.execute("GRANT USAGE ON SCHEMA trade TO trade_api, trade_worker");
        sql.execute("""
            GRANT SELECT ON trade.purchase, trade.shop_order, trade.line, trade.refund, trade.outbox
            TO trade_api, trade_worker
            """);
        sql.execute("GRANT INSERT (id,buyer_id,submit_key,request,currency,total,phase,origin_context) ON trade.purchase TO trade_api");
        sql.execute("GRANT INSERT (purchase_id,shop_id,total) ON trade.shop_order TO trade_api");
        sql.execute("""
            GRANT INSERT (purchase_id,shop_id,sku_id,quantity,unit_price,reservation_id,state)
            ON trade.line TO trade_api
            """);
        sql.execute("""
            GRANT INSERT (refund_id,purchase_id,shop_id,buyer_id,refund_key,attempt_id,amount,currency)
            ON trade.refund TO trade_api
            """);
        sql.execute("""
            GRANT INSERT (refund_line_id,refund_id,reservation_id,sku_id,quantity,subtotal)
            ON trade.refund_line TO trade_api
            """);
        sql.execute("GRANT UPDATE (phase, expires_at) ON trade.purchase TO trade_api, trade_worker");
        sql.execute("GRANT UPDATE (fulfillment) ON trade.shop_order TO trade_api, trade_worker");
        sql.execute("""
            GRANT UPDATE (state, last_failure, failure_trace, compensation_failure,
                          compensation_trace, compensation_failures) ON trade.line TO trade_api, trade_worker
            """);
        // Both initial submission and recovery can reach AWAITING_PAYMENT.
        sql.execute("GRANT INSERT ON trade.outbox TO trade_api, trade_worker");
        sql.execute("GRANT INSERT (purchase_id, kind, due_at) ON trade.work TO trade_api, trade_worker");
        sql.execute("""
            GRANT UPDATE (paid_attempt_id, closed_attempt_id, recovery_generation, recovery_owner,
                          recovery_until, recovery_failures, recovery_after) ON trade.purchase TO trade_worker
            """);
        sql.execute("""
            GRANT UPDATE (status, check_generation, check_result, check_state, check_after)
            ON trade.refund TO trade_worker
            """);
        sql.execute("GRANT SELECT, UPDATE (state) ON trade.refund_line TO trade_worker");
        sql.execute("""
            GRANT SELECT, UPDATE (state, generation, lease_until, retry_at, last_failure, completed_at)
            ON trade.work TO trade_worker
            """);
        sql.execute("GRANT SELECT, INSERT ON trade.inbox, trade.payment_inbox TO trade_worker");
        sql.execute("""
            GRANT SELECT, INSERT, UPDATE ON trade.notice, trade.isolated, trade.payment_review
            TO trade_worker
            """);
      } else if (service.equals("payment")) {
        sql.execute("REVOKE ALL ON ALL TABLES IN SCHEMA payment FROM payment_worker");
        sql.execute("GRANT USAGE ON SCHEMA payment TO payment_worker");
        sql.execute("GRANT SELECT (purchase_id,origin_context) ON payment.orders TO payment_worker");
        sql.execute("GRANT SELECT, UPDATE (generation, lease_until, sent_at) ON payment.outbox TO payment_worker");
      }
      db.commit();
    }
    System.out.println(service + " applied=" + result.migrationsExecuted);
  }
}
