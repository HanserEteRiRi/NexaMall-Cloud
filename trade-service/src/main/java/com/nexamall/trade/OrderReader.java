package com.nexamall.trade;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

public final class OrderReader {
    public record Summary(UUID id, String phase, String currency, String total) {}

    public record Page(List<Summary> items, UUID next) {
        public Page {
            items = List.copyOf(items);
        }
    }

    public record Shop(long shopId, long total, String fulfillment) {}

    public record Order(UUID id, String phase, String currency, long total, List<Shop> shops) {
        public Order {
            shops = List.copyOf(shops);
        }
    }

    private static final int PAGE_SIZE = 5;
    private static final String PAGE = """
            SELECT p.id, p.phase, p.currency, p.total
              FROM trade.purchase p
             WHERE p.buyer_id = (SELECT buyer_id FROM trade_access.buyer_binding
                                 WHERE issuer = ? AND domain = ? AND subject = ?)
            """;

    // Two fixed shapes keep the cursor bound usable even with a generic prepared plan.
    static String pageSql(boolean cursor) {
        return PAGE + (cursor ? " AND p.id < ?" : "") + " ORDER BY p.id DESC LIMIT ?";
    }

    private static final String DETAIL = """
            SELECT p.id, p.phase, p.currency, p.total, s.shop_id, s.total AS shop_total, s.fulfillment
              FROM trade_access.buyer_binding b
              JOIN trade.purchase p ON p.buyer_id = b.buyer_id
              JOIN trade.shop_order s ON s.purchase_id = p.id
             WHERE b.issuer = ? AND b.domain = ? AND b.subject = ? AND p.id = ?
             ORDER BY s.shop_id
            """;

    private final JdbcTemplate db;

    public OrderReader(DataSource source) {
        db = new JdbcTemplate(source);
        db.setQueryTimeout(1);
        // Fail at startup if a migration or application account was supplied by mistake.
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT current_user = 'trade_reader' AND session_user = current_user
                   AND NOT has_column_privilege('trade.purchase', 'request', 'SELECT')
                   AND NOT has_column_privilege('trade.purchase', 'submit_key', 'SELECT')
                   AND NOT EXISTS (
                       SELECT FROM pg_catalog.pg_class c
                       JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
                       WHERE n.nspname IN ('trade_access','trade') AND c.relkind IN ('r','p')
                         AND (has_any_column_privilege(c.oid, 'INSERT,UPDATE')
                              OR has_table_privilege(c.oid, 'DELETE,TRUNCATE')))
                """, Boolean.class))) {
            throw new IllegalStateException("Dedicated read-only trade_reader required");
        }
        // PostgreSQL checks the full projection and joins even with an empty result.
        db.query(DETAIL + " LIMIT 0", rs -> false, null, null, null, null);
    }

    /** Use only verified claims. Online authorization must succeed before disclosing this snapshot. */
    public Page page(String issuer, String domain, UUID subject, UUID before) {
        Object[] args = before == null ? new Object[]{issuer, domain, subject, PAGE_SIZE + 1}
                : new Object[]{issuer, domain, subject, before, PAGE_SIZE + 1};
        var rows = db.query(pageSql(before != null), (rs, index) -> new Summary(rs.getObject("id", UUID.class),
                rs.getString("phase"), rs.getString("currency"), Long.toString(rs.getLong("total"))),
                args);
        if (rows.size() <= PAGE_SIZE) return new Page(rows, null);
        var items = rows.subList(0, PAGE_SIZE);
        return new Page(items, items.getLast().id());
    }

    /** Use only verified claims. Online authorization must succeed before disclosing this snapshot. */
    public Order read(String issuer, String domain, UUID subject, UUID purchase) {
        return db.query(DETAIL, rs -> {
            if (!rs.next()) {
                return null;
            }
            var id = rs.getObject("id", UUID.class);
            var phase = rs.getString("phase");
            var currency = rs.getString("currency");
            long total = rs.getLong("total");
            var shops = new ArrayList<Shop>();
            do {
                shops.add(new Shop(rs.getLong("shop_id"), rs.getLong("shop_total"), rs.getString("fulfillment")));
            } while (rs.next());
            return new Order(id, phase, currency, total, shops);
        }, issuer, domain, subject, purchase);
    }
}
