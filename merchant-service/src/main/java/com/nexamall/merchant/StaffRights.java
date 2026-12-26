package com.nexamall.merchant;

import static com.nexamall.merchant.Rejected.require;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class StaffRights {
    private final JdbcTemplate db;
    private final ShopStore shops;

    StaffRights(JdbcTemplate db,ShopStore shops) {
        this.db = db;
        this.shops = shops;
    }

    static String uuid(Object input) {
        if (input instanceof String id && id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) return id;
        throw new Rejected(400);
    }

    static int version(Object input) {
        if (input instanceof Integer n && n>0) return n;
        throw new Rejected(400);
    }

    boolean owner(String business,String subject) {
        var owner = shops.owner(subject);
        return owner!=null && owner.business().equals(business);
    }

    String member(String business,String subject) {
        return db.query("""
                SELECT id FROM merchant.employment
                WHERE business_id=?::uuid AND subject=?::uuid AND ended_at IS NULL
                """,(rs,n)->rs.getString(1),business,subject).stream().findFirst().orElse(null);
    }

    List<String> actions(String subject,String shop) {
        return db.queryForList("""
                SELECT DISTINCT action FROM merchant.active_action
                WHERE subject=?::uuid AND shop_id=?::uuid ORDER BY action
                """,String.class,subject,shop);
    }

    String authorizeChange(Actor actor,String path,Map<String,Object> body) {
        if (actor.domain().equals("PLATFORM")) return null;
        String shop = path.split("/")[4];
        String business = business(shop);
        lock(business,false);
        if (owner(business,actor.id())) return null;
        var available = actions(actor.id(),shop);
        require(available.contains("VIEW"),404);
        String action = Applications.text(body.get("action"),32);
        require((action.equals("PAUSE") || action.equals("RESUME")) && available.contains(action),403);
        return Objects.requireNonNull(member(business,actor.id()));
    }

    void auditChange(Actor actor,String path,String member,Object action) {
        require(db.update("""
                INSERT INTO merchant.staff_audit(request_id,actor,business_id,action,version,shop_id,employment_id,role_id)
                SELECT ?,?,business_id,action,version,shop_id,employment_id,role_id FROM merchant.active_action
                WHERE employment_id=?::uuid AND shop_id=?::uuid AND action=?
                """,actor.request(),actor.subject(),member,path.split("/")[4],action)>0,409);
    }

    String owned(Actor actor) {
        var owner = shops.owner(actor.id());
        if (owner == null) throw new Rejected(403);
        return owner.business();
    }

    // Always after the subject command lock. The next statement sees the latest committed permissions.
    void lock(String business,boolean exclusive) {
        String sql = exclusive ? "SELECT pg_advisory_xact_lock(hashtextextended(?,1))"
                : "SELECT pg_advisory_xact_lock_shared(hashtextextended(?,1))";
        db.queryForObject(sql,Object.class,business);
    }

    String business(String shop) {
        return db.query("SELECT business_id::text FROM merchant.shop WHERE id=?::uuid",
                (rs,n)->rs.getString(1),shop).stream().findFirst().orElseThrow(()->new Rejected(404));
    }

    void audit(Actor actor,String business,String action,int version,String shop,
               String member,String role,String invitation) {
        require(db.update("""
                INSERT INTO merchant.staff_audit(request_id,actor,business_id,action,version,
                    shop_id,employment_id,role_id,invitation_id)
                VALUES(?,?,?::uuid,?,?,?::uuid,?::uuid,?::uuid,?::uuid)
                """,actor.request(),actor.subject(),business,action,version,shop,member,role,invitation)==1,409);
    }
}
