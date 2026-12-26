package com.nexamall.merchant;

import static com.nexamall.merchant.StaffIT.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class InvitationIT {
    static String template(BusinessLab l,String business,String name) {
        return l.db.queryForObject("SELECT id::text FROM merchant.staff_role WHERE business_id=?::uuid AND name=?",
                String.class,business,name);
    }

    static Map<String,Object> packet(String email,String shop,String role) {
        return Map.of("email",email,"grants",List.of(Map.of("shop",shop,"role",role,"version",1)));
    }

    @Test
    void noEmploymentBeforeAcceptanceAndOldCredentialsCannotBeReissuedByReplay() throws Exception {
        try (var l = new BusinessLab()) {
            String business = onboard(l,l.owner,"One");
            String shop = open(l,l.owner,"Alpha");
            String role = template(l,business,"OPERATOR");
            String path = M+"invitations";
            var body = packet("Staff@example.invalid",shop,role);
            String reply = l.call(l.owner,path,"send",body);
            String id = id(reply);
            assertTrue(MerchantService.JSON.readTree(reply).size()==3 && !reply.contains("@"));
            assertEquals(reply,l.call(l.owner,path,"send",body));
            assertEquals(409,assertThrows(Rejected.class,()->l.call(l.owner,path,"send",
                    packet("other@example.invalid",shop,role))).status);
            assertEquals(1,l.db.queryForObject("""
                    SELECT count(*) FROM merchant.invitation WHERE octet_length(digest)=32
                    AND expires_at BETWEEN now()+interval '23 hours 59 minutes' AND now()+interval '24 hours'
                    """,Integer.class));
            String digest = "SELECT encode(digest,'hex') FROM merchant.invitation";
            var prior = l.db.queryForObject(digest,String.class);
            String target = path+"/"+id;
            var v1 = Map.<String,Object>of("version",1);
            var resend = l.call(l.owner,target+"/resend","again",v1);
            var next = l.db.queryForObject(digest,String.class);
            assertFalse(Objects.equals(prior,next));
            assertEquals(resend,l.call(l.owner,target+"/resend","again",v1));
            assertTrue(Objects.equals(next,l.db.queryForObject(digest,String.class)));
            assertEquals(404,assertThrows(Rejected.class,()->l.call(l.other,target+"/cancel","x",v1)).status);
            l.call(l.owner,target+"/cancel","cancel",Map.of("version",2));
            assertEquals(409,assertThrows(Rejected.class,()->l.call(l.owner,target+"/resend","late",
                    Map.of("version",3))).status);
            for (int n=0;n<3;n++) l.call(l.owner,path,"invite-"+n,body);
            assertEquals(429,assertThrows(Rejected.class,()->l.call(l.owner,path,"limited",body)).status);
            assertEquals(0,l.db.queryForObject("SELECT count(*) FROM merchant.employment",Integer.class));
            assertEquals(0,l.db.queryForObject("SELECT count(*) FROM merchant.shop_grant",Integer.class));
            assertEquals(6,l.db.queryForObject("SELECT count(*) FROM merchant.staff_audit",Integer.class));
        }
    }
}
