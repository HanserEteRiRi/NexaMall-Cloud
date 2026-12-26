package com.nexamall.identity;

import static com.nexamall.identity.MerchantScene.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class MerchantAccessIT {
    private static final String BUSINESSES = P+"businesses/";

    @Test
    void reviewerFollowsApplicantAndBusinessIdsAcrossMatchingNames(@TempDir Path dir) throws Exception {
        try (var s = new MerchantScene(dir)) {
            String other = s.secondMerchant();
            String first = submit(s,s.merchant,"Shared",1);
            String rejected = submit(s,other,"Shared",1);
            String history = P+"applications/"+rejected+"/history/page/";
            var basic = s.grant(s.admin,"platform",false);
            for (String path : List.of(history+"0",BUSINESSES+"page/0",BUSINESSES+UUID.randomUUID()+"/shops/page/0")) {
                s.get(s.merchant,path,403);
                s.get(basic,path,403);
                s.get(s.reviewer,path,403);
            }
            s.authorize(s.reviewer);
            assertEquals("[]",s.get(s.reviewer,BUSINESSES+"page/0",200));
            decide(s,first,1,true);
            decide(s,rejected,1,false);
            String revised = submit(s,other,"Revised",2);
            var json = JsonMapper.builder().build();
            assertEquals(1,json.readTree(s.get(s.reviewer,BUSINESSES+"page/0",200)).size());
            assertTrue(s.get(s.reviewer,history+"0",200).equals(s.get(other,M+"applications/page/0",200)));
            decide(s,revised,2,true);
            var rows = json.readTree(s.get(s.reviewer,history+"0",200));
            assertEquals(2,rows.size());
            assertEquals(revised,rows.get(0).get("id").asString());
            assertEquals("APPROVED",rows.get(0).get("status").asString());
            assertEquals(rejected,rows.get(1).get("id").asString());
            assertEquals("REJECTED",rows.get(1).get("status").asString());
            assertEquals("[]",s.get(s.reviewer,history+"1",200));
            var businesses = json.readTree(s.get(s.reviewer,BUSINESSES+"page/0",200));
            assertEquals(2,businesses.size());
            assertEquals("[]",s.get(s.reviewer,BUSINESSES+"page/1",200));
            var shops = Map.of("Shared",open(s,s.merchant),"Revised",open(s,other));
            for (var row : businesses) {
                assertEquals(5,row.size());
                boolean original = row.get("legalName").asString().equals("Shared");
                assertEquals(original ? first : revised,row.get("application").asString());
                assertEquals(original ? 1 : 2,row.get("version").asInt());
                String name = row.get("legalName").asString();
                String owner = name.equals("Shared") ? s.merchant : other;
                assertEquals(SignedJWT.parse(owner).getJWTClaimsSet().getSubject(),row.get("applicant").asString());
                String business = row.get("business").asString();
                String path = BUSINESSES+business+"/shops/page/";
                var page = json.readTree(s.get(s.reviewer,path+"0",200));
                assertEquals(1,page.size());
                var shop = page.get(0);
                assertEquals(5,shop.size());
                assertEquals(1,shop.get("version").asInt());
                assertEquals(shops.get(name),shop.get("id").asString());
                assertEquals("Alpha",shop.get("name").asString());
                assertEquals(business,shop.get("business").asString());
                assertEquals("",shop.get("restrictionReason").asString());
                assertEquals("[]",s.get(s.reviewer,path+"1",200));
                if (name.equals("Shared")) verifyReason(s,path+"0",shops.get(name));
            }
        }
    }

    private static void verifyReason(MerchantScene s,String page,String shop) throws Exception {
        var json = JsonMapper.builder().build();
        int version = 1;
        for (String action : List.of("FREEZE_BUSINESS","FREEZE_RISK","PAUSE","UNFREEZE")) {
            boolean pause = action.equals("PAUSE");
            s.call(pause ? s.merchant : s.reviewer,(pause ? M : P)+"shops/"+shop+"/state",action,
                    Map.of("version",version++,"action",action,"reason","SYNTHETIC-"+action),200);
            String expected = switch (action) {
                case "UNFREEZE" -> "";
                case "PAUSE" -> "SYNTHETIC-FREEZE_RISK";
                default -> "SYNTHETIC-"+action;
            };
            var result = json.readTree(s.get(s.reviewer,page,200));
            assertEquals(version,result.get(0).get("version").asInt());
            assertTrue(expected.equals(result.get(0).get("restrictionReason").asString()));
            assertFalse(s.get(s.merchant,M+"shops/"+shop,200).contains("restrictionReason"));
        }
    }

    private static String submit(MerchantScene s,String owner,String name,int version) throws Exception {
        String proof = StaffScene.id(s.call(owner,M+"materials","proof",material("digital"),200));
        return StaffScene.id(s.call(owner,M+"applications","submit-"+version,Map.of("legalName",name,
                "contact","SYNTHETIC-owner","materials",List.of(proof),"categories",List.of("DIGITAL")),200));
    }

    private static void decide(MerchantScene s,String app,int version,boolean approve) throws Exception {
        s.call(s.reviewer,P+"applications/"+app+"/decision",app,Map.of("version",version,
                "decision",approve ? "APPROVED" : "REJECTED","reason",approve ? "" : "SYNTHETIC-change"),200);
    }

    private static String open(MerchantScene s,String owner) throws Exception {
        return StaffScene.id(s.call(owner,M+"shops","open",Map.of("name","Alpha","categories",List.of("DIGITAL")),200));
    }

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
