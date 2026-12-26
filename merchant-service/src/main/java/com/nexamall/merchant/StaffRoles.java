package com.nexamall.merchant;

import static com.nexamall.merchant.Rejected.require;
import java.sql.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class StaffRoles {
    private final StaffRights rights;
    private final JdbcTemplate db;
    private static final String SELECT = """
            SELECT r.id,r.name,r.shop_id,r.template,r.version,v.enabled,array_to_string(v.actions,',') AS actions,
                   r.scope_id
            FROM merchant.staff_role r JOIN merchant.role_revision v ON v.role_id=r.id AND v.version=r.version
            WHERE r.business_id=?::uuid
            """;

    StaffRoles(StaffRights rights,JdbcTemplate db) {
        this.rights = rights;
        this.db = db;
    }

    record Role(String id,String name,String shop,boolean template,int version,boolean enabled,
                List<String> actions,String scope) {}

    private static Role map(ResultSet row,int index) throws SQLException {
        return new Role(row.getString("id"),row.getString("name"),row.getString("shop_id"),
                row.getBoolean("template"),row.getInt("version"),row.getBoolean("enabled"),
                List.of(row.getString("actions").split(",")),row.getString("scope_id"));
    }

    Role get(String business,String id) {
        return db.query(SELECT+" AND r.id=?::uuid",StaffRoles::map,business,id)
                .stream().findFirst().orElseThrow(()->new Rejected(404));
    }

    List<Role> page(Actor actor,String path) {
        return db.query(SELECT+" ORDER BY r.template DESC,r.id LIMIT 20 OFFSET ?",StaffRoles::map,
                rights.owned(actor),20*Integer.parseInt(path.split("/")[5]));
    }

    List<Role> sources(Actor actor,String path) {
        var fields = path.split("/");
        String shop = fields[4];
        String business = rights.business(shop);
        rights.lock(business,false);
        require(rights.actions(actor.id(),shop).contains("VIEW"),404);
        return grants(business,shop,rights.member(business,actor.id()),false,Integer.parseInt(fields[7]));
    }

    List<Role> staffGrants(Actor actor,String path) {
        var fields = path.split("/");
        String shop = fields[4];
        String member = fields[6];
        String business = rights.owned(actor);
        require(rights.business(shop).equals(business),404);
        rights.lock(business,false);
        require(Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT FROM merchant.employment
                    WHERE business_id=?::uuid AND id=?::uuid AND ended_at IS NULL)
                """,Boolean.class,business,member)),404);
        return grants(business,shop,member,true,Integer.parseInt(fields[8]));
    }

    private List<Role> grants(String business,String shop,String member,boolean includeDisabled,int page) {
        return db.query(SELECT+"""
                AND (? OR v.enabled) AND EXISTS (
                    SELECT FROM merchant.shop_grant g
                    WHERE g.business_id=r.business_id AND g.role_id=r.id AND g.scope_id=r.scope_id
                    AND g.employment_id=?::uuid AND g.shop_id=?::uuid AND g.revoked_at IS NULL)
                ORDER BY r.template DESC,r.id LIMIT 20 OFFSET ?
                """,StaffRoles::map,business,includeDisabled,member,shop,page*20);
    }

    List<Role> delegable(Actor actor,String path) {
        var fields = path.split("/");
        String shop = fields[4];
        String business = rights.business(shop);
        rights.lock(business,false);
        boolean owner = rights.owner(business,actor.id());
        if (!owner) {
            var available = rights.actions(actor.id(),shop);
            require(available.contains("VIEW"),404);
            require(available.contains("INVITE"),403);
        }
        return db.query(SELECT+"""
                AND v.enabled AND (r.shop_id IS NULL OR r.shop_id=?::uuid)
                AND (? OR (NOT ('INVITE'=ANY(v.actions)) AND v.actions <@ ARRAY(
                    SELECT action FROM merchant.active_action WHERE subject=? AND shop_id=?::uuid)))
                ORDER BY r.template DESC,r.id LIMIT 20 OFFSET ?
                """,StaffRoles::map,business,shop,owner,actor.subject(),shop,Integer.parseInt(fields[7])*20);
    }

    private static Set<String> actions(Object value) {
        var items = Applications.entries(value,4);
        require(items.contains("VIEW") && Set.of("VIEW","PAUSE","RESUME","INVITE").containsAll(items),400);
        return items;
    }

    private Role append(Actor actor,String business,String id,int version,boolean enabled,Collection<String> actions) {
        db.update("""
                INSERT INTO merchant.role_revision(role_id,version,enabled,actions)
                VALUES(?::uuid,?,?,string_to_array(?,','))
                """,id,version,enabled,String.join(",",actions));
        Role role = get(business,id);
        rights.audit(actor,business,version==1 ? "CREATE_ROLE" : "REVISE_ROLE",version,role.shop(),null,id,null);
        return role;
    }

    Role create(Actor actor,Map<String,Object> body) {
        String business = rights.owned(actor);
        boolean copy = body.containsKey("template");
        String field = copy ? "template" : "actions";
        require(body.keySet().equals(Set.of("name",field)) || body.keySet().equals(Set.of("name",field,"shop")),400);
        String name = Applications.text(body.get("name"),60);
        String shop = body.containsKey("shop") ? StaffRights.uuid(body.get("shop")) : null;
        if (shop!=null) require(rights.business(shop).equals(business),404);
        Collection<String> capabilities;
        if (copy) {
            Role from = get(business,StaffRights.uuid(body.get(field)));
            require(from.template(),400);
            capabilities = from.actions();
        } else capabilities = actions(body.get(field));
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO merchant.staff_role(id,business_id,shop_id,name) VALUES(?::uuid,?::uuid,?::uuid,?)",
                id,business,shop,name);
        return append(actor,business,id,1,true,capabilities);
    }

    Role revise(Actor actor,String path,Map<String,Object> body) {
        String business = rights.owned(actor);
        Role old = get(business,path.split("/")[4]);
        require(!old.template(),403);
        require(body.keySet().equals(Set.of("version","enabled","actions")),400);
        int version = StaffRights.version(body.get("version"));
        if (!(body.get("enabled") instanceof Boolean enabled)) throw new Rejected(400);
        var capabilities = actions(body.get("actions"));
        require(old.version()==version && db.update("""
                UPDATE merchant.staff_role SET version=version+1
                WHERE id=?::uuid AND business_id=?::uuid AND version=? AND NOT template
                """,old.id(),business,version)==1,409);
        return append(actor,business,old.id(),version+1,enabled,capabilities);
    }
}
