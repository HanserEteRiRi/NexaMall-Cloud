package com.nexamall.identity;

import static com.nexamall.identity.MerchantScene.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MerchantAccessIT {
    @Test
    void scopeAndReviewerAuthorityAndOnlineStatusAreIndependent(@TempDir Path dir) throws Exception {
        try (var s = new MerchantScene(dir)) {
            var db = s.lab.db();
            String upload = M+"materials";
            String review = P+"reviewer";
            var data = material("proof");
            String oldAdmin = s.grant(s.admin,"platform",false);
            s.call(s.readOnly,upload,"one",data,403);
            s.call(s.reviewer,upload,"one",data,403);
            s.get(s.merchant,review,403);
            s.get(oldAdmin,review,403);
            assertEquals(0,s.server.count("merchant request="));
            s.get(s.reviewer,review,403);
            s.authorize(s.reviewer);
            s.get(s.reviewer,review,200);
            assertTrue(s.get(s.readOnly,M+"categories",200).contains("DIGITAL"));
            String result = s.call(s.merchant,upload,"one",data,200);
            assertTrue(result.equals(s.call(s.merchant,upload,"one",data,200)));
            s.call(s.merchant,upload,"one",material("different"),409);
            assertEquals(200,s.owner.post(s.identity,"/auth/merchant/logout",Map.of()).statusCode());
            s.call(s.merchant,upload,"one",data,401);
            s.call(s.merchant,upload,"revoked",data,401);
            s.identity.close();
            s.get(s.reviewer,review,503);
            assertEquals(1,db.queryForObject("SELECT count(*) FROM merchant.material",Integer.class));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM merchant.command",Integer.class));
            System.out.println("M7-D access initialDenials=4 unassigned=403 authorized=200 uploads=1 replays=1 revoked=401 offline=503");
        }
    }
}
