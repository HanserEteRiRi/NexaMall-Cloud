package com.nexamall.merchant;

import static com.nexamall.merchant.InvitationIT.template;
import static com.nexamall.merchant.MerchantService.JSON;
import static com.nexamall.merchant.StaffIT.*;
import static org.junit.jupiter.api.Assertions.*;

import com.nexamall.access.MerchantRoute;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class TenureIT {
    private static final String EMAIL = "staff@example.invalid";

    private static Map<String,Object> grant(String shop,String role) {
        return Map.of("shop",shop,"role",role,"version",1);
    }

    private static String invite(BusinessLab l,Actor sender,String email,String role,String... shops) {
        var grants = Arrays.stream(shops).map(shop -> grant(shop,role)).toList();
        String invitation = id(l.call(sender,M+"invitations",UUID.randomUUID().toString(),
                Map.of("email",email,"grants",grants)));
        assertEquals(1,l.db.update("UPDATE merchant.invitation SET digest=? WHERE id=?::uuid",
                Invitations.digest(invitation+"."+"T".repeat(43)),invitation));
        return invitation;
    }

    private static String accept(BusinessLab l,Actor user,String email,String invitation) {
        var request = new Actor(user.domain(),user.subject(),UUID.randomUUID(),Acceptance.binding(email));
        String path = M+"invitations/"+invitation+"/accept";
        return l.service.execute(request,MerchantRoute.match("POST",path),path,invitation,
                Map.of("token",invitation+"."+"T".repeat(43)));
    }

    private static JsonNode detail(BusinessLab l,Actor user,String shop) {
        return JSON.readTree(l.call(user,M+"shops/"+shop,"",null));
    }

    private static List<String> invalidated(BusinessLab l,String member) {
        return l.db.queryForList("""
                SELECT invitation_id::text FROM merchant.staff_audit
                WHERE employment_id=?::uuid AND action='INVALIDATE' ORDER BY invitation_id
                """,String.class,member);
    }

    @Test
    void sameNameShopsHaveDistinctOwnershipAndActionsOnBothReads() throws Exception {
        try (var l = new BusinessLab()) {
            String first = onboard(l,l.owner,"First"), second = onboard(l,l.other,"Second");
            String a = open(l,l.owner,"Twin"), b = open(l,l.other,"Twin"), hidden = open(l,l.other,"Hidden");
            accept(l,l.owner,EMAIL,invite(l,l.other,EMAIL,template(l,second,"READER"),b));
            var list = JSON.readTree(l.call(l.owner,M+"shops/page/0","",null));
            assertEquals(2,list.size());
            var seen = new HashSet<String>();
            for (var item : list) {
                String shop = item.get("id").asString();
                seen.add(shop);
                var full = detail(l,l.owner,shop);
                for (var field : List.of("id","name","business","relationship","actions"))
                    assertEquals(item.get(field),full.get(field));
                assertEquals("Twin",item.get("name").asString());
                assertEquals(a.equals(shop) ? first : second,item.get("business").asString());
                assertEquals(a.equals(shop) ? "OWNER" : "STAFF",item.get("relationship").asString());
                var actions = JSON.readValue(item.get("actions").toString(),String[].class);
                assertEquals(a.equals(shop) ? Set.of("VIEW","PAUSE","RESUME","INVITE","CLOSE") : Set.of("VIEW"),
                        Set.of(actions));
            }
            assertEquals(Set.of(a,b),seen);
            assertEquals(404,assertThrows(Rejected.class,()->detail(l,l.owner,hidden)).status);
            var pause = Map.<String,Object>of("version",1,"action","PAUSE","reason","Test");
            assertEquals(403,assertThrows(Rejected.class,()->l.call(l.owner,M+"shops/"+b+"/state","b",pause)).status);
            l.call(l.owner,M+"shops/"+a+"/state","a",pause);
        }
    }

    @Test
    void removalInvalidatesEntireOverlappingInviteOnly() throws Exception {
        try (var l = new BusinessLab()) {
            String first = onboard(l,l.owner,"First"), second = onboard(l,l.other,"Second");
            String a = open(l,l.owner,"Alpha"), c = open(l,l.owner,"Charlie"), b = open(l,l.other,"Bravo");
            String role = template(l,first,"READER");
            var user = BusinessLab.actor("MERCHANT");
            String member = id(accept(l,user,EMAIL,invite(l,l.owner,EMAIL,role,a)));
            String mixed = invite(l,l.owner,EMAIL,role,a,c);
            String independent = invite(l,l.owner,EMAIL,role,c);
            String external = invite(l,l.other,EMAIL,template(l,second,"READER"),b);
            String path = M+"staff/"+member+"/remove";
            var body = grant(a,role);
            assertEquals(403,assertThrows(Rejected.class,()->l.call(user,path,"self",body)).status);
            String reply = l.call(l.owner,path,"remove",body);
            assertEquals(reply,l.call(l.owner,path,"remove",body));
            assertEquals(List.of(mixed),invalidated(l,member));
            assertEquals(409,assertThrows(Rejected.class,()->accept(l,user,EMAIL,mixed)).status);
            assertEquals("[]",l.call(user,M+"shops/page/0","",null));
            assertEquals(member,id(accept(l,user,EMAIL,independent)));
            accept(l,user,EMAIL,external);
            assertEquals(404,assertThrows(Rejected.class,()->detail(l,user,a)).status);
            assertEquals(c,detail(l,user,c).get("id").asString());
            assertEquals(b,detail(l,user,b).get("id").asString());
            assertEquals(member,id(accept(l,user,EMAIL,invite(l,l.owner,EMAIL,role,a))));
            assertEquals(a,detail(l,user,a).get("id").asString());
        }
    }

    @Test
    void departureEndsIncomingAndDelegatedInvitesAndReentryStartsFresh() throws Exception {
        try (var l = new BusinessLab()) {
            String first = onboard(l,l.owner,"First"), second = onboard(l,l.other,"Second");
            String a = open(l,l.owner,"Alpha"), c = open(l,l.owner,"Charlie"), b = open(l,l.other,"Bravo");
            String reader = template(l,first,"READER");
            var user = BusinessLab.actor("MERCHANT");
            String original = invite(l,l.owner,EMAIL,reader,a);
            String member = id(accept(l,user,EMAIL,original));
            accept(l,user,EMAIL,invite(l,l.other,EMAIL,template(l,second,"READER"),b));
            String staff = M+"staff/"+member;
            var admin = grant(a,template(l,first,"ADMIN"));
            assertEquals(403,assertThrows(Rejected.class,()->l.call(user,staff+"/grant","self",admin)).status);
            String catalog = M+"shops/"+a+"/roles/page/0";
            assertEquals(403,assertThrows(Rejected.class,()->l.call(user,catalog,"",null)).status);
            l.call(l.owner,staff+"/grant","add",admin);
            String available = l.call(user,catalog,"",null);
            assertTrue(available.contains(reader) && available.contains("OPERATOR") && !available.contains("ADMIN"));
            assertEquals(404,assertThrows(Rejected.class,()->l.call(user,M+"shops/"+c+"/roles/page/0","",null)).status);
            String pending = invite(l,l.owner,EMAIL,reader,a,c);
            String delegated = invite(l,user,"peer@example.invalid",reader,a);
            String state = M+"shops/"+a+"/state";
            var pause = Map.<String,Object>of("version",1,"action","PAUSE","reason","Test");
            l.call(user,state,"pause",pause);
            var leave = Map.<String,Object>of("generation",1);
            assertEquals(403,assertThrows(Rejected.class,()->l.call(user,staff+"/leave","self",leave)).status);
            l.call(l.owner,staff+"/leave","end",leave);
            assertEquals(List.of(pending,delegated).stream().sorted().toList(),invalidated(l,member));
            assertEquals(404,assertThrows(Rejected.class,()->l.call(user,state,"pause",pause)).status);
            assertEquals(404,assertThrows(Rejected.class,()->accept(l,user,EMAIL,original)).status);
            assertEquals(409,assertThrows(Rejected.class,()->accept(l,user,EMAIL,pending)).status);
            assertEquals(409,assertThrows(Rejected.class,()->accept(l,BusinessLab.actor("MERCHANT"),
                    "peer@example.invalid",delegated)).status);
            assertEquals(b,detail(l,user,b).get("id").asString());
            String next = accept(l,user,EMAIL,invite(l,l.owner,EMAIL,reader,c));
            assertNotEquals(member,id(next));
            assertEquals(2,JSON.readTree(next).get("generation").asInt());
            assertEquals(404,assertThrows(Rejected.class,()->l.call(user,state,"pause",pause)).status);
            assertEquals(404,assertThrows(Rejected.class,()->accept(l,user,EMAIL,original)).status);
            assertEquals(JSON.readTree("[\"VIEW\"]"),detail(l,user,c).get("actions"));
            assertEquals(b,detail(l,user,b).get("id").asString());
            assertEquals(0,l.db.queryForObject("""
                    SELECT count(*) FROM merchant.shop_grant WHERE employment_id=?::uuid AND revoked_at IS NULL
                    """,Integer.class,member));
            assertEquals(1,l.db.queryForObject("SELECT count(*) FROM merchant.shop_audit WHERE shop_id=?::uuid",
                    Integer.class,a));
        }
    }
}
