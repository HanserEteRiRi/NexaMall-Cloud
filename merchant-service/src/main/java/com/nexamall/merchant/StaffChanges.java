package com.nexamall.merchant;

import static com.nexamall.merchant.Rejected.require;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class StaffChanges {
    private final JdbcTemplate db;
    private final StaffRights rights;
    private final StaffRoles roles;

    StaffChanges(JdbcTemplate db, StaffRights rights, StaffRoles roles) {
        this.db = db;
        this.rights = rights;
        this.roles = roles;
    }

    Object change(Actor actor,String operation,String path,Map<String,Object> body) {
        String member = path.split("/")[4];
        String business = rights.owned(actor);
        int generation = db.query("""
                SELECT generation FROM merchant.employment WHERE id=?::uuid AND business_id=?::uuid
                AND subject<>? AND ended_at IS NULL
                """,(rs,n)->rs.getInt(1),member,business,actor.subject()).stream()
                .findFirst().orElseThrow(()->new Rejected(404));
        if (operation.equals("leave")) {
            require(body.keySet().equals(Set.of("generation")),400);
            require(StaffRights.version(body.get("generation"))==generation,409);
            leave(actor,business,member,generation);
        } else {
            require(body.keySet().equals(Set.of("shop","role","version")),400);
            String shop = StaffRights.uuid(body.get("shop"));
            require(rights.business(shop).equals(business),404);
            var role = roles.get(business,StaffRights.uuid(body.get("role")));
            require(role.shop()==null || role.shop().equals(shop),404);
            require(StaffRights.version(body.get("version"))==role.version(),409);
            if (operation.equals("grant")) {
                require(role.enabled(),409);
                require(db.update("""
                        INSERT INTO merchant.shop_grant(id,business_id,employment_id,shop_id,role_id,scope_id,granted_version)
                        VALUES(gen_random_uuid(),?::uuid,?::uuid,?::uuid,?::uuid,?::uuid,?)
                        ON CONFLICT (employment_id,shop_id,role_id) WHERE revoked_at IS NULL DO NOTHING
                        """,business,member,shop,role.id(),role.scope(),role.version())==1,409);
                rights.audit(actor,business,"GRANT",role.version(),shop,member,role.id(),null);
            } else {
                require(db.update("""
                        UPDATE merchant.shop_grant SET revoked_at=clock_timestamp()
                        WHERE employment_id=?::uuid AND shop_id=?::uuid AND role_id=?::uuid AND revoked_at IS NULL
                        """,member,shop,role.id())==1,409);
                invalidate(actor,business,member,shop,role.id());
                rights.audit(actor,business,"REMOVE",role.version(),shop,member,role.id(),null);
            }
        }
        return Map.of("id",member,"generation",generation,"operation",operation);
    }

    // The accepted invitations bind a stint to its normalized mailbox. Never cancel unrelated offers.
    private void invalidate(Actor actor,String business,String member,String shop,String role) {
        db.update("""
                WITH cancelled AS (
                    UPDATE merchant.invitation i SET status='REVOKED',version=version+1
                    WHERE i.business_id=?::uuid AND i.status='PENDING' AND (
                      (?::uuid IS NULL AND i.delegated_by=?::uuid)
                      OR (i.recipient IN (SELECT recipient FROM merchant.invitation WHERE accepted_by=?::uuid)
                          AND (?::uuid IS NULL OR EXISTS (SELECT FROM merchant.invite_role t
                            WHERE t.invitation_id=i.id AND t.shop_id=?::uuid AND t.role_id=?::uuid))))
                    RETURNING id,business_id,version)
                INSERT INTO merchant.staff_audit(request_id,actor,business_id,action,version,employment_id,invitation_id)
                SELECT ?,?,business_id,'INVALIDATE',version,?::uuid,id FROM cancelled
                """,business,shop,member,member,shop,shop,role,actor.request(),actor.subject(),member);
    }

    private void leave(Actor actor,String business,String member,int generation) {
        invalidate(actor,business,member,null,null);
        db.update("""
                WITH removed AS (
                    UPDATE merchant.shop_grant SET revoked_at=clock_timestamp()
                    WHERE employment_id=?::uuid AND revoked_at IS NULL
                    RETURNING business_id,shop_id,role_id,employment_id)
                INSERT INTO merchant.staff_audit(request_id,actor,business_id,action,version,shop_id,employment_id,role_id)
                SELECT ?,?,g.business_id,'REMOVE',r.version,g.shop_id,g.employment_id,g.role_id
                FROM removed g JOIN merchant.staff_role r ON r.id=g.role_id
                """,member,actor.request(),actor.subject());
        require(db.update("UPDATE merchant.employment SET ended_at=clock_timestamp() WHERE id=?::uuid AND ended_at IS NULL",
                member)==1,409);
        rights.audit(actor,business,"LEAVE",generation,null,member,null,null);
    }
}
