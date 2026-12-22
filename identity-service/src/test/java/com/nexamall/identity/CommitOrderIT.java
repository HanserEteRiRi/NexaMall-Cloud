package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.*;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CommitOrderIT {
    private static final String LOCK="SELECT id FROM identity.account FOR UPDATE";

    @Test
    void revocationAndResetWinTheLockQueueAgainstRenewalAndOldPassword() throws Exception {
        try (var lab=new IdentityLab(); var mail=new TestMailbox(); var a=lab.start(mail.options());
                var b=lab.start(mail.options()); var owner=new Browser(); var device=new Browser()) {
            String password=Login.random(),fresh=Login.random();
            LoginIT.active(lab,"BUYER",password);
            DeviceIT.login(owner,a,password);
            DeviceIT.login(device,b,password);
            var db=lab.db();
            var target=Map.of("id",DeviceIT.sid(lab,device).toString());
            var pc=new Oidc("buyer");
            var revoke=IdentityRaceIT.race(db,LOCK,()->owner.post(a,"/auth/buyer/revoke",target),
                    ()->pc.request(device,b));
            assertEquals(200,revoke.getFirst().statusCode());
            assertEquals(401,revoke.getLast().statusCode());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM identity.grant_code",Integer.class));
            assertEquals(202,owner.post(a,"/buyer/forgot",MAIL).statusCode());
            String reset=mail.take().token();
            IdentityRaceIT.awaitDelivery(db);
            var change=IdentityRaceIT.race(db,LOCK,
                    ()->owner.post(a,"/buyer/reset",Map.of("token",reset,"password",fresh)),
                    ()->device.post(b,"/auth/buyer/password",Map.of("email",ADDRESS,"password",password)));
            assertEquals(200,change.getFirst().statusCode());
            assertEquals(401,change.getLast().statusCode());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM identity.browser WHERE revoked IS NULL",Integer.class));
            assertEquals(401,pc.request(owner,b).statusCode());
            assertTrue(db.queryForObject("""
                    SELECT count(*) FILTER (WHERE event='RESET')=1 AND count(*) FILTER (WHERE event='REVOKE')=1
                        AND count(*) FILTER (WHERE event='LOGIN')=2 AND count(*) FILTER (WHERE event='LOGIN_DENIED')=1
                        AND max(occurred_at) FILTER (WHERE event='LOGIN_DENIED')>max(occurred_at) FILTER (WHERE event='RESET')
                    FROM identity.audit
                    """,Boolean.class));
            DeviceIT.login(owner,b,fresh);
            lab.assertRedacted(ADDRESS,reset,password,fresh,device.cookie("NM_BUYER"));
            System.out.println("M7-B.6 queuedOrders=2 authorizedAfterRevoke=0 oldLoginAfterReset=0 freshLogin=1");
        }
    }
}
