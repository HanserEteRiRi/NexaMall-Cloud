package com.nexamall.merchant;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import static org.junit.jupiter.api.Assertions.*;

class ReviewIT {
    @Test
    void notificationFailureRollsBackAllGrantsAndReplayChecksCurrentAuthority() throws Exception {
        try (var lab = new BusinessLab()) {
            var proof = lab.upload(lab.owner, "one");
            var id = lab.apply(lab.owner, "submit", "Synthetic A", proof, "DIGITAL");
            String path = "/api/platform/applications/"+id+"/decision";
            var yes = Map.<String,Object>of("version",1,"decision","APPROVED","reason","");
            var no = Map.<String,Object>of("version",1,"decision","REJECTED","reason","");
            assertEquals(400,assertThrows(Rejected.class,()->lab.call(lab.reviewer,path,"review",no)).status);
            lab.db.execute("REVOKE INSERT ON merchant.notification FROM merchant_app");
            assertThrows(DataAccessException.class,()->lab.call(lab.reviewer,path,"review",yes));
            assertEquals("PENDING",lab.db.queryForObject("SELECT status FROM merchant.application",String.class));
            for (var table : new String[]{"decision","business","proprietor","entitlement","notification"}) {
                assertEquals(0,lab.db.queryForObject("SELECT count(*) FROM merchant."+table,Integer.class));
            }
            lab.db.execute("GRANT INSERT ON merchant.notification TO merchant_app");
            String reply = lab.call(lab.reviewer,path,"review",yes);
            assertEquals(reply,lab.call(lab.reviewer,path,"review",yes));
            assertEquals(409,assertThrows(Rejected.class,()->lab.call(lab.reviewer,path,"review",no)).status);
            assertEquals(409,assertThrows(Rejected.class,()->lab.call(lab.reviewer,path,"late",yes)).status);
            assertTrue(lab.call(lab.owner,"/api/merchant/notifications/page/0","",null).contains(id));
            assertEquals("[]",lab.call(lab.other,"/api/merchant/notifications/page/0","",null));
            assertEquals(lab.reviewer.subject(),lab.db.queryForObject("SELECT reviewer FROM merchant.decision",UUID.class));
            lab.db.execute("DELETE FROM merchant.reviewer");
            assertEquals(403,assertThrows(Rejected.class,()->lab.call(lab.reviewer,path,"review",yes)).status);
        }
    }
}
