package com.nexamall.merchant;

import static com.nexamall.merchant.MerchantService.JSON;
import static com.nexamall.merchant.StaffIT.*;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class RoleIT {
    private static final String ROLES = M + "roles";

    private static Map<String,JsonNode> roles(BusinessLab lab, Actor actor) {
        Map<String,JsonNode> result = new HashMap<>();
        for (var role : JSON.readTree(lab.call(actor,ROLES+"/page/0","",null))) {
            assertNull(result.put(role.get("name").asString(),role));
        }
        return result;
    }

    private static Map<String,Object> revision(int version, boolean enabled, String... actions) {
        return Map.of("version",version,"enabled",enabled,"actions",List.of(actions));
    }

    @Test
    void templatesAreImmutableAndCopiesArePrivateToTheOwner() throws Exception {
        try (var l = new BusinessLab()) {
            onboard(l,l.owner,"First");
            onboard(l,l.other,"Second");
            String a = open(l,l.owner,"Alpha");
            var originals = roles(l,l.owner);
            var others = roles(l,l.other);
            assertEquals(Set.of("READER","OPERATOR","ADMIN"),originals.keySet());
            var operator = originals.get("OPERATOR");
            String source = operator.get("id").asString();
            assertTrue(operator.get("template").asBoolean());
            assertNotEquals(source,others.get("OPERATOR").get("id").asString());
            var update = revision(1,true,"VIEW","RESUME");
            assertEquals(403,assertThrows(Rejected.class,()->
                    l.call(l.owner,ROLES+"/"+source,"immutable",update)).status);
            var copy = JSON.readTree(l.call(l.owner,ROLES,"copy",
                    Map.of("name","Local","template",source,"shop",a)));
            String target = ROLES+"/"+copy.get("id").asString();
            assertFalse(copy.get("template").asBoolean());
            assertEquals(a,copy.get("shop").asString());
            assertEquals(operator.get("actions"),copy.get("actions"));
            assertEquals(404,assertThrows(Rejected.class,()->l.call(l.other,target,"foreign",update)).status);
            assertEquals(404,assertThrows(Rejected.class,()->l.call(l.other,ROLES,"foreign-source",
                    Map.of("name","Foreign","template",source))).status);
            assertEquals(404,assertThrows(Rejected.class,()->l.call(l.other,ROLES,"foreign-shop",
                    Map.of("name","Foreign","shop",a,"actions",List.of("VIEW")))).status);
            assertEquals(403,assertThrows(Rejected.class,()->
                    l.call(BusinessLab.actor("MERCHANT"),target,"stranger",update)).status);
            for (var actions : List.of(List.of("PAUSE"),List.of("VIEW","FREEZE"),List.of("VIEW","CLOSE"),
                    List.of("VIEW","REVIEW"),List.of("VIEW","OPEN"))) {
                assertEquals(400,assertThrows(Rejected.class,()->l.call(l.owner,ROLES,"invalid",
                        Map.of("name","Invalid","actions",actions))).status);
            }
            String changed = l.call(l.owner,target,"edit",update);
            assertEquals(changed,l.call(l.owner,target,"edit",update));
            assertEquals(409,assertThrows(Rejected.class,()->l.call(l.owner,target,"stale",update)).status);
            var after = roles(l,l.owner);
            var local = after.remove("Local");
            assertEquals(2,local.get("version").asInt());
            assertEquals(a,local.get("shop").asString());
            assertEquals(originals,after);
            assertEquals(others,roles(l,l.other));
            assertEquals(List.of("CREATE_ROLE","REVISE_ROLE"),l.db.queryForList("""
                    SELECT action FROM merchant.staff_audit WHERE role_id=?::uuid AND shop_id=?::uuid
                    AND actor=? AND result='APPLIED' ORDER BY version
                    """,String.class,copy.get("id").asString(),a,l.owner.subject()));
        }
    }

    private static Set<String> actions(BusinessLab lab, String member, String shop) {
        return new HashSet<>(lab.db.queryForList("""
                SELECT action FROM merchant.active_action WHERE employment_id=?::uuid AND shop_id=?::uuid
                """,String.class,member,shop));
    }

    @Test
    void activeGrantsUseCurrentUnionAndRetainTheGrantedRevision() throws Exception {
        try (var l = new BusinessLab()) {
            String business = onboard(l,l.owner,"First");
            String a = open(l,l.owner,"Alpha"), c = open(l,l.owner,"Charlie");
            var both = List.of("VIEW","PAUSE");
            String shared = id(l.call(l.owner,ROLES,"shared",Map.of("name","Shared","actions",both)));
            String local = id(l.call(l.owner,ROLES,"local",Map.of("name","Local","actions",both,"shop",a)));
            String member = l.db.queryForObject("""
                    INSERT INTO merchant.employment(id,business_id,subject,generation)
                    VALUES(gen_random_uuid(),?::uuid,gen_random_uuid(),1) RETURNING id::text
                    """,String.class,business);
            String grant = """
                    INSERT INTO merchant.shop_grant(id,business_id,employment_id,shop_id,role_id,scope_id,granted_version)
                    SELECT gen_random_uuid(),business_id,?::uuid,?::uuid,id,scope_id,version
                    FROM merchant.staff_role WHERE id=?::uuid
                    """;
            for (String shop : List.of(a,c)) l.db.update(grant,member,shop,shared);
            l.db.update(grant,member,a,local);
            assertEquals(Set.copyOf(both),actions(l,member,a));
            assertEquals(Set.copyOf(both),actions(l,member,c));
            l.call(l.owner,ROLES+"/"+shared,"reduce",revision(1,true,"VIEW"));
            assertEquals(Set.copyOf(both),actions(l,member,a));
            assertEquals(Set.of("VIEW"),actions(l,member,c));
            assertEquals(1,l.db.update("UPDATE merchant.shop_grant SET revoked_at=now() WHERE role_id=?::uuid",local));
            assertEquals(Set.of("VIEW"),actions(l,member,a));
            l.call(l.owner,ROLES+"/"+shared,"disable",revision(2,false,"VIEW"));
            assertTrue(actions(l,member,a).isEmpty());
            assertTrue(actions(l,member,c).isEmpty());
            assertFalse(roles(l,l.owner).get("Shared").get("enabled").asBoolean());
            assertEquals(2,l.db.queryForObject("""
                    SELECT count(*) FROM merchant.shop_grant g JOIN merchant.role_revision r
                    ON (r.role_id,r.version)=(g.role_id,g.granted_version)
                    WHERE g.role_id=?::uuid AND r.version=1 AND r.enabled AND 'PAUSE'=ANY(r.actions)
                    """,Integer.class,shared));
            assertEquals(List.of(1,2,3),l.db.queryForList("""
                    SELECT version FROM merchant.staff_audit WHERE role_id=?::uuid ORDER BY version
                    """,Integer.class,shared));
        }
    }
}
