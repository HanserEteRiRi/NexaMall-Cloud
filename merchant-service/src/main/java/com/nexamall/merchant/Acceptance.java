package com.nexamall.merchant;

import static com.nexamall.merchant.Rejected.require;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class Acceptance {
    private final JdbcTemplate db;
    private final Invitations invitations;
    private final StaffRights rights;

    Acceptance(JdbcTemplate db,Invitations invitations,StaffRights rights) {
        this.db = db;
        this.invitations = invitations;
        this.rights = rights;
    }

    static String binding(String recipient) {
        return HexFormat.of().formatHex(Invitations.digest(recipient));
    }

    // Unlocked, before mTLS. Unknown IDs still follow the normal online-session path.
    String bindingFor(String path) {
        return db.query("SELECT recipient FROM merchant.invitation WHERE id=?::uuid",
                (rs,n)->binding(rs.getString(1)),path.split("/")[4]).stream().findFirst().orElse("0".repeat(64));
    }

    void authorize(Actor actor,String path,Map<String,Object> body) {
        require(body.keySet().equals(Set.of("token")),400);
        String id = path.split("/")[4];
        if (!(body.get("token") instanceof String token) || token.length()!=80 || !token.startsWith(id+".")
                || !token.substring(37).matches("[a-zA-Z0-9_-]{43}")) throw new Rejected(404);
        rights.lock(invitations.get(id).business(),true);
        var invite = invitations.get(id);
        require(binding(invite.recipient()).equals(actor.verifiedRecipient()),404);
        require(Boolean.TRUE.equals(db.queryForObject("""
                SELECT digest=? AND (accepted_by IS NULL OR EXISTS (
                  SELECT FROM merchant.employment e WHERE e.id=accepted_by AND e.subject=? AND e.ended_at IS NULL))
                FROM merchant.invitation WHERE id=?::uuid
                """,Boolean.class,Invitations.digest(token),actor.subject(),id)),404);
        require(!rights.owner(invite.business(),actor.id()) && !actor.id().equals(invite.inviter()),403);
    }

    Object accept(Actor actor,String path) {
        String id = path.split("/")[4];
        var invite = invitations.get(id);
        require(invite.status().equals("PENDING"),409);
        invitations.recheck(invite);
        String business = invite.business();
        String member = rights.member(business,actor.id());
        if (member==null) {
            member = UUID.randomUUID().toString();
            db.update("""
                    INSERT INTO merchant.employment(id,business_id,subject,generation)
                    SELECT ?::uuid,?::uuid,?,coalesce(max(generation),0)+1 FROM merchant.employment
                    WHERE business_id=?::uuid AND subject=?
                    """,member,business,actor.subject(),business,actor.subject());
        }
        require(db.update("""
                UPDATE merchant.invitation SET status='ACCEPTED',accepted_by=?::uuid,version=version+1
                WHERE id=?::uuid AND status='PENDING' AND version=? AND expires_at>clock_timestamp()
                """,member,id,invite.version())==1,409);
        for (var target : invitations.targets(id)) {
            int changed = db.update("""
                    INSERT INTO merchant.shop_grant(id,business_id,employment_id,shop_id,role_id,scope_id,
                                                    granted_version,invitation_id)
                    SELECT gen_random_uuid(),business_id,?::uuid,shop_id,role_id,scope_id,role_version,invitation_id
                    FROM merchant.invite_role WHERE invitation_id=?::uuid AND shop_id=?::uuid AND role_id=?::uuid
                    ON CONFLICT (employment_id,shop_id,role_id) WHERE revoked_at IS NULL DO NOTHING
                    """,member,id,target.shop(),target.role());
            if (changed==1) rights.audit(actor,business,"GRANT",target.version(),target.shop(),member,target.role(),id);
        }
        rights.audit(actor,business,"ACCEPT",invite.version()+1,null,member,null,id);
        int generation = Objects.requireNonNull(db.queryForObject("SELECT generation FROM merchant.employment WHERE id=?::uuid",
                Integer.class,member));
        return Map.of("id",member,"generation",generation);
    }
}
