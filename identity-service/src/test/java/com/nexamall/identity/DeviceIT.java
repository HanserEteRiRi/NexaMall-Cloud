package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.ADDRESS;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.util.JSONObjectUtils;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.BadJwtException;

class DeviceIT {
    static void login(Browser b,IdentityLab.Child app,String password) throws Exception {
        assertEquals(200,b.post(app,"/auth/buyer/password",Map.of("email",ADDRESS,"password",password)).statusCode());
    }

    static String renew(Browser b,IdentityLab.Child app) throws Exception {
        var pc=new Oidc("buyer");
        return pc.access(pc.exchange(b,app,pc.authorize(b,app)));
    }

    static UUID sid(IdentityLab lab,Browser b) {
        return lab.db().queryForObject("SELECT id FROM identity.browser WHERE secret=?",UUID.class,
                Login.digest(b.cookie("NM_BUYER")));
    }

    @Test
    void revokeOneWithoutAffectingOtherAndCheckSignedTokenOnline() throws Exception {
        try (var lab=new IdentityLab(); var app=lab.start(); var a=new Browser(); var b=new Browser()) {
            String pwd=Login.random();
            LoginIT.active(lab,"BUYER",pwd);
            login(a,app,pwd);
            login(b,app,pwd);
            String target=sid(lab,b).toString();
            String root="/auth/buyer/";
            var label=Map.of("label","Second PC");
            assertEquals(200,b.post(app,root+"label",label).statusCode());
            String devices=a.get(app,root+"devices").body();
            assertTrue(devices.contains("Second PC") && devices.contains(target));
            var revoke=Map.of("id",target);
            assertEquals(403,a.postWithoutCsrf(app,root+"revoke",revoke).statusCode());
            assertEquals(401,a.post(app,"/auth/merchant/revoke",revoke).statusCode());
            var oidc=new Oidc("buyer");
            var response=oidc.exchange(b,app,oidc.authorize(b,app));
            String token=oidc.access(response);
            String id=JSONObjectUtils.getString(JSONObjectUtils.parse(response.body()),"id_token");
            assertEquals(200,b.resource(app,"buyer",token));
            assertEquals(401,b.resource(app,"merchant",token));
            assertEquals(401,b.resource(app,"buyer",id));
            var pending=new Oidc("buyer");
            String code=pending.authorize(b,app);
            assertEquals(200,a.post(app,root+"revoke",revoke).statusCode());
            assertEquals(401,b.resource(app,"buyer",token));
            assertEquals(401,pending.request(b,app).statusCode());
            assertTrue(pending.exchange(b,app,code).statusCode()>=400);
            assertFalse(a.get(app,root+"devices").body().contains(target));
            assertTrue(a.get(app,root+"history").body().contains(target));
            var keys=JWKSet.parse(app.get("/oauth2/jwks").body());
            var offline=new AccessTokens((selector,ctx)->selector.select(keys));
            var buyer=new Clients(lab.runtime()).pc("buyer-pc");
            assertNotNull(offline.verify(token,buyer));
            assertThrows(BadJwtException.class,()->offline.verify(id,buyer));
            String fresh=renew(a,app);
            assertEquals(200,a.resource(app,"buyer",fresh));
            assertEquals(200,a.post(app,root+"logout",Map.of()).statusCode());
            assertEquals(401,a.resource(app,"buyer",fresh));
            assertEquals(401,pending.request(a,app).statusCode());
            assertEquals(2,lab.db().queryForObject("SELECT count(*) FROM identity.audit WHERE event IN ('REVOKE','LOGOUT')",
                    Integer.class));
            lab.assertRedacted(ADDRESS,pwd,token,id,fresh,code);
            System.out.println("M7-B.5 devices=2 offlineAfterRevoke=1 onlineAfterRevoke=0 renewedOther=1 logout=1");
        }
    }

    @Test
    void idleAndAbsoluteDeadlinesAndDisablementBlockBothGrants() throws Exception {
        try (var lab=new IdentityLab(); var app=lab.start(); var b=new Browser()) {
            String pwd=Login.random();
            LoginIT.active(lab,"BUYER",pwd);
            for (String change:List.of("UPDATE identity.browser SET seen=now()-interval '30 minutes'",
                    "UPDATE identity.browser SET created=now()-interval '8 hours'",
                    "UPDATE identity.account SET status='DISABLED'")) {
                login(b,app,pwd);
                var pc=new Oidc("buyer");
                String code=pc.authorize(b,app);
                lab.db().update(change);
                assertEquals(401,pc.request(b,app).statusCode());
                assertTrue(pc.exchange(b,app,code).statusCode()>=400);
            }
            assertEquals(0,lab.db().queryForObject("SELECT count(*) FROM identity.grant_code WHERE redeemed IS NOT NULL",
                    Integer.class));
        }
    }
}
