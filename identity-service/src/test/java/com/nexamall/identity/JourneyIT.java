package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.*;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class JourneyIT {
    private static String authorize(String area,Browser b,IdentityLab.Child app) throws Exception {
        var pc=new Oidc(area);
        return pc.access(pc.exchange(b,app,pc.authorize(b,app)));
    }

    @Test
    void threeDomainsTwoBuyersAndPasswordRecovery() throws Exception {
        try (var lab=new IdentityLab(); var mail=new TestMailbox(); var browser=new Browser(); var other=new Browser()) {
            var options=new HashMap<>(mail.options());
            options.put("IDENTITY_BOOTSTRAP_EMAIL",ADDRESS);
            String buyer=Login.random(),merchant=Login.random(),admin=Login.random();
            LoginIT.active(lab,"BUYER",buyer);
            LoginIT.active(lab,"MERCHANT",merchant);
            try (var app=lab.start(options)) {
                var invite=mail.take();
                assertEquals(200,browser.post(app,"/auth/platform/accept",
                        Map.of("token",invite.token(),"password",admin)).statusCode());
                assertEquals(401,new Oidc("platform").request(browser,app).statusCode());
                AdminIT.login(lab,browser,app,Map.of("email",ADDRESS,"password",admin));
                DeviceIT.login(browser,app,buyer);
                DeviceIT.login(other,app,buyer);
                var m=Map.of("email",ADDRESS,"password",merchant);
                byte[] seed=Base64.getDecoder().decode(browser.post(app,"/auth/merchant/enroll",m).body());
                long left=30000-System.currentTimeMillis()%30000;
                if (left<5000) Thread.sleep(left);
                long now=java.time.Instant.now().getEpochSecond()/30;
                assertEquals(200,browser.post(app,"/auth/merchant/bind",Map.of("email",ADDRESS,"password",merchant,
                        "otp",Totp.at(seed,now-1))).statusCode());
                var flow=browser.post(app,"/auth/merchant/mail",MAIL);
                var step=browser.post(app,"/auth/merchant/code",Map.of("flow",flow.body(),"code",mail.take().token()));
                assertEquals(202,step.statusCode());
                assertEquals(401,new Oidc("merchant").request(browser,app).statusCode());
                assertEquals(200,browser.post(app,"/auth/merchant/totp",
                        Map.of("ticket",step.body(),"otp",Totp.at(seed,now))).statusCode());
                String a=authorize("buyer",browser,app), b=authorize("buyer",other,app);
                String c=authorize("merchant",browser,app), d=authorize("platform",browser,app);
                assertEquals(200,browser.post(app,"/auth/buyer/revoke",
                        Map.of("id",DeviceIT.sid(lab,other).toString())).statusCode());
                assertEquals(401,other.resource(app,"buyer",b));
                assertEquals(200,browser.resource(app,"buyer",a));
                DeviceIT.login(other,app,buyer);
                var held=new Oidc("buyer");
                String code=held.authorize(browser,app);
                assertEquals(202,browser.post(app,"/buyer/forgot",MAIL).statusCode());
                var reset=mail.take();
                assertEquals(200,browser.post(app,"/buyer/reset",
                        Map.of("token",reset.token(),"password",Login.random())).statusCode());
                assertTrue(held.exchange(browser,app,code).statusCode()>=400);
                assertEquals(401,held.request(browser,app).statusCode());
                assertEquals(401,held.request(other,app).statusCode());
                assertEquals(401,browser.resource(app,"buyer",a));
                assertEquals(200,browser.resource(app,"merchant",c));
                assertEquals(200,browser.resource(app,"platform",d));
                assertEquals(2,lab.db().queryForObject("SELECT count(*) FROM identity.browser WHERE revoked IS NULL",
                        Integer.class));
                lab.assertRedacted(ADDRESS,a,b,c,d,code,buyer,merchant,admin,step.body(),reset.token());
                System.out.println("M7-B.6 domains=3 buyerDevices=2 revokedOther=1 buyerAfterReset=0 merchant=1 platform=1");
            }
        }
    }
}
