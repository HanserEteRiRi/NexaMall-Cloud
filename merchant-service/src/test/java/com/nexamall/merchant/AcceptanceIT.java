package com.nexamall.merchant;

import static com.nexamall.merchant.StaffIT.*;
import static org.junit.jupiter.api.Assertions.*;

import com.nexamall.access.MerchantRoute;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

class AcceptanceIT {
    @Test
    void auditFailureRollsBackReceiptStintAndBothGrants() throws Exception {
        try (var l = new BusinessLab()) {
            String business = onboard(l,l.owner,"One");
            String a = open(l,l.owner,"Alpha"), c = open(l,l.owner,"Charlie");
            String role = InvitationIT.template(l,business,"READER");
            String email = "member@example.invalid";
            String invitation = id(l.call(l.owner,M+"invitations","send",Map.of("email",email,"grants",
                    List.of(Map.of("shop",a,"role",role,"version",1),Map.of("shop",c,"role",role,"version",1)))));
            String token = invitation+"."+"T".repeat(43);
            l.db.update("UPDATE merchant.invitation SET digest=?",Invitations.digest(token));
            var actor = new Actor("MERCHANT",UUID.randomUUID(),UUID.randomUUID(),Acceptance.binding(email));
            String path = M+"invitations/"+invitation+"/accept";
            var route = MerchantRoute.match("POST",path);
            Map<String,Object> body = Map.of("token",token);
            l.db.execute("REVOKE INSERT ON merchant.staff_audit FROM merchant_app");
            assertThrows(DataAccessException.class,()->l.service.execute(actor,route,path,"join",body));
            assertEquals("PENDING",l.db.queryForObject("SELECT status FROM merchant.invitation",String.class));
            assertEquals(0,l.db.queryForObject("SELECT count(*) FROM merchant.command WHERE operation='accept'",Integer.class));
            for (var table : List.of("employment","shop_grant"))
                assertEquals(0,l.db.queryForObject("SELECT count(*) FROM merchant."+table,Integer.class));
            l.db.execute("GRANT INSERT ON merchant.staff_audit TO merchant_app");
            String reply = l.service.execute(actor,route,path,"join",body);
            assertEquals(reply,l.service.execute(actor,route,path,"join",body));
            assertEquals(1,l.db.queryForObject("SELECT count(*) FROM merchant.employment",Integer.class));
            assertEquals(2,l.db.queryForObject("SELECT count(*) FROM merchant.shop_grant",Integer.class));
            assertEquals(3,l.db.queryForObject("SELECT count(*) FROM merchant.staff_audit WHERE actor=?",
                    Integer.class,actor.subject()));
        }
    }
}
