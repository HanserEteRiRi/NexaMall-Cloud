package com.nexamall.merchant;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import static org.junit.jupiter.api.Assertions.*;

class StaffIT {
    static final String M = "/api/merchant/";

    static String id(String response) {
        return MerchantService.JSON.readTree(response).get("id").asString();
    }

    static String onboard(BusinessLab lab, Actor owner, String name) {
        var app = lab.apply(owner,"apply",name,lab.upload(owner,"upload"),"DIGITAL");
        lab.call(lab.reviewer,"/api/platform/applications/"+app+"/decision",app,
                Map.of("version",1,"decision","APPROVED","reason",""));
        return lab.db.queryForObject("SELECT business_id::text FROM merchant.proprietor WHERE subject=?",
                String.class,owner.subject());
    }

    static String open(BusinessLab lab,Actor owner,String name) {
        return id(lab.call(owner,M+"shops",name,Map.of("name",name,"categories",List.of("DIGITAL"))));
    }

    @Test
    void oneActiveStintPerBusinessAndOnlyExplicitShopScopes() throws Exception {
        try (var l = new BusinessLab()) {
            String first = onboard(l,l.owner,"First");
            String second = onboard(l,l.other,"Second");
            String a = open(l,l.owner,"Alpha"), c = open(l,l.owner,"Charlie"), b = open(l,l.other,"Bravo");
            var employee = BusinessLab.actor("MERCHANT");
            String join = """
                    INSERT INTO merchant.employment(id,business_id,subject,generation)
                    VALUES (gen_random_uuid(),?::uuid,?,?) RETURNING id::text
                    """;
            String member = l.db.queryForObject(join,String.class,first,employee.subject(),1);
            assertThrows(DataIntegrityViolationException.class,()->l.db.queryForObject(join,String.class,first,
                    employee.subject(),2));
            String another = l.db.queryForObject(join,String.class,second,employee.subject(),1);
            assertEquals(2,MerchantService.JSON.readTree(l.call(employee,M+"memberships/page/0","",null)).size());
            String staff = l.call(l.owner,M+"staff/page/0","",null);
            assertTrue(staff.contains(member) && !staff.contains(another));
            assertEquals("[]",l.call(employee,M+"shops/page/0","",null));
            String role = UUID.randomUUID().toString();
            l.db.update("""
                    WITH created AS (
                       INSERT INTO merchant.staff_role(id,business_id,shop_id,name)
                       VALUES(?::uuid,?::uuid,?::uuid,'Alpha Role') RETURNING id)
                    INSERT INTO merchant.role_revision SELECT id,1,true,ARRAY['VIEW'] FROM created
                    """,role,first,a);
            String grant = """
                    INSERT INTO merchant.shop_grant(id,business_id,employment_id,shop_id,role_id,scope_id,granted_version)
                    VALUES(gen_random_uuid(),?::uuid,?::uuid,?::uuid,?::uuid,?::uuid,1)
                    """;
            assertThrows(DataIntegrityViolationException.class,()->l.db.update(grant,first,member,c,role,a));
            assertThrows(DataIntegrityViolationException.class,()->l.db.update(grant,first,member,b,role,b));
            assertThrows(DataIntegrityViolationException.class,()->l.db.update(grant,first,another,a,role,a));
            l.db.update(grant,first,member,a,role,a);
            String list = l.call(employee,M+"shops/page/0","",null);
            assertTrue(list.contains(a) && !list.contains(b) && !list.contains(c));
            assertTrue(l.call(employee,M+"shops/"+a,"",null).contains(a));
            assertEquals(404,assertThrows(Rejected.class,()->l.call(employee,M+"shops/"+c,"",null)).status);
            l.db.update("UPDATE merchant.employment SET ended_at=now() WHERE id=?::uuid",member);
            l.db.queryForObject(join,String.class,first,employee.subject(),2);
            assertEquals("[]",l.call(employee,M+"shops/page/0","",null));
        }
    }
}
