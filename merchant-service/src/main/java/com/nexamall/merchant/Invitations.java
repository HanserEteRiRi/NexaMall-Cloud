package com.nexamall.merchant;

import static com.nexamall.merchant.Rejected.require;
import static com.nexamall.merchant.StaffRights.uuid;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import com.nexamall.access.MailAddress;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class Invitations {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcTemplate db;
    private final StaffRoles roles;
    private final StaffRights rights;
    private final InvitationMail mail;

    Invitations(JdbcTemplate db,StaffRoles roles,StaffRights rights,InvitationMail mail) {
        this.db = db;
        this.roles = roles;
        this.rights = rights;
        this.mail = mail;
    }

    record Target(String shop,String role,int version) {}
    record Invite(String id,String business,String inviter,String delegate,String recipient,int version,String status) {
        @Override public String toString() { return "[invitation]"; }
    }

    static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static String secret(String id) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return id+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static List<Target> parse(Object input) {
        if (!(input instanceof List<?> items) || items.isEmpty() || items.size()>12) throw new Rejected(400);
        var seen = new HashSet<String>();
        var targets = new ArrayList<Target>();
        for (var item : items) {
            if (!(item instanceof Map<?,?> m) || !m.keySet().equals(Set.of("shop","role","version")))
                throw new Rejected(400);
            String shop = uuid(m.get("shop")), role = uuid(m.get("role"));
            require(seen.add(shop+role),400);
            targets.add(new Target(shop,role,StaffRights.version(m.get("version"))));
        }
        targets.sort(Comparator.comparing(Target::shop).thenComparing(Target::role));
        return targets;
    }

    private static String recipient(Map<String,Object> body) {
        require(body.keySet().equals(Set.of("email","grants")),400);
        if (!(body.get("email") instanceof String email)) throw new Rejected(400);
        try {
            return MailAddress.parse(email).key();
        } catch (IllegalArgumentException invalid) {
            throw new Rejected(400);
        }
    }

    Invite get(String id) {
        return db.query("""
                SELECT id,business_id,inviter,delegated_by,recipient,version,status FROM merchant.invitation WHERE id=?::uuid
                """,(rs,n)->new Invite(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),
                rs.getString(5),rs.getInt(6),rs.getString(7)),id).stream().findFirst().orElseThrow(()->new Rejected(404));
    }

    List<Target> targets(String id) {
        return db.query("""
                SELECT shop_id,role_id,role_version FROM merchant.invite_role
                WHERE invitation_id=?::uuid ORDER BY shop_id,role_id
                """,(rs,n)->new Target(rs.getString(1),rs.getString(2),rs.getInt(3)),id);
    }

    String validate(String business,String actor,String email,List<Target> targets) {
        String member = null;
        if (!rights.owner(business,actor)) {
            member = rights.member(business,actor);
            require(member!=null,404);
            require(!Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT FROM merchant.invitation WHERE accepted_by=?::uuid AND recipient=?)
                    """,Boolean.class,member,email)),403);
        }
        require(!targets.isEmpty(),409);
        for (Target target : targets) {
            require(business.equals(rights.business(target.shop())),404);
            var actions = rights.actions(actor,target.shop());
            if (member!=null) {
                require(actions.contains("VIEW"),404);
                require(actions.contains("INVITE"),403);
            }
            var role = roles.get(business,target.role());
            require(role.shop()==null || role.shop().equals(target.shop()),404);
            require(role.version()==target.version() && role.enabled(),409);
            if (member!=null) require(!role.actions().contains("INVITE") && actions.containsAll(role.actions()),403);
        }
        return member;
    }

    void authorize(Actor actor,String action,String path,Map<String,Object> body) {
        if (action.equals("invite")) {
            var items = parse(body.get("grants"));
            String business = rights.business(items.getFirst().shop());
            rights.lock(business,true);
            validate(business,actor.id(),recipient(body),items);
            return;
        }
        String id = path.split("/")[4];
        rights.lock(get(id).business(),true);
        var invite = get(id);
        boolean owner = rights.owner(invite.business(),actor.id());
        require(owner || invite.inviter().equals(actor.id()),404);
        if (action.equals("resend") || !owner) {
            require(invite.inviter().equals(actor.id()),403);
            recheck(invite);
        }
    }

    void recheck(Invite invite) {
        String member = validate(invite.business(),invite.inviter(),invite.recipient(),targets(invite.id()));
        require(Objects.equals(member,invite.delegate()),403);
    }

    private void throttle(String actor,String business,String email) {
        require(Boolean.TRUE.equals(db.queryForObject("""
                SELECT count(*) FILTER(WHERE a.actor=?::uuid)<20 AND
                       count(*) FILTER(WHERE i.business_id=?::uuid AND i.recipient=?)<5
                FROM merchant.staff_audit a JOIN merchant.invitation i ON i.id=a.invitation_id
                WHERE a.action IN ('INVITE','RESEND') AND a.occurred_at>clock_timestamp()-interval '1 minute'
                """,Boolean.class,actor,business,email)),429);
    }

    Object issue(Actor actor,Map<String,Object> body) {
        var items = parse(body.get("grants"));
        String business = rights.business(items.getFirst().shop());
        String email = recipient(body);
        String member = rights.owner(business,actor.id()) ? null : rights.member(business,actor.id());
        throttle(actor.id(),business,email);
        String id = UUID.randomUUID().toString();
        String token = secret(id);
        db.update("""
                INSERT INTO merchant.invitation(id,business_id,inviter,delegated_by,recipient,digest)
                VALUES (?::uuid,?::uuid,?,?::uuid,?,?)
                """,id,business,actor.subject(),member,email,digest(token));
        for (var t : items) {
            db.update("""
                    INSERT INTO merchant.invite_role(business_id,invitation_id,shop_id,role_id,scope_id,role_version)
                    SELECT business_id,?::uuid,?::uuid,id,scope_id,version FROM merchant.staff_role WHERE id=?::uuid
                    """,id,t.shop(),t.role());
        }
        rights.audit(actor,business,"INVITE",1,null,member,null,id);
        mail.afterCommit(email,token);
        return Map.of("id",id,"version",1,"status","PENDING");
    }

    Object update(Actor actor,String path,Map<String,Object> body,boolean resend) {
        require(body.keySet().equals(Set.of("version")),400);
        var invite = get(path.split("/")[4]);
        int version = StaffRights.version(body.get("version"));
        String id = invite.id();
        if (resend) {
            throttle(actor.id(),invite.business(),invite.recipient());
            String token = secret(id);
            require(db.update("""
                    UPDATE merchant.invitation SET version=version+1,digest=?,expires_at=clock_timestamp()+interval '24 hours'
                    WHERE id=?::uuid AND status='PENDING' AND version=?
                    """,digest(token),id,version)==1,409);
            mail.afterCommit(invite.recipient(),token);
        } else {
            require(db.update("""
                    UPDATE merchant.invitation SET version=version+1,status='REVOKED'
                    WHERE id=?::uuid AND status='PENDING' AND version=?
                    """,id,version)==1,409);
        }
        rights.audit(actor,invite.business(),resend ? "RESEND" : "REVOKE_INVITE",version+1,null,invite.delegate(),null,id);
        return Map.of("id",id,"version",version+1,"status",resend ? "PENDING" : "REVOKED");
    }
}
