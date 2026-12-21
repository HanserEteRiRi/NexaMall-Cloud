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
      db.commit();
    }
    System.out.println(service + " applied=" + result.migrationsExecuted);
  }
}
