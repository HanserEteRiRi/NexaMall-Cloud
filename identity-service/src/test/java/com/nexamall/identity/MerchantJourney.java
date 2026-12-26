package com.nexamall.identity;

import static com.nexamall.identity.MerchantScene.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import com.nimbusds.jose.util.JSONObjectUtils;
import org.springframework.jdbc.core.JdbcTemplate;

/** Continues the actual two-process review race, retaining the same owner, grants and database. */
final class MerchantJourney {
    private final MerchantScene s;
    private final JdbcTemplate db;
    private final String owner;
    private int denials;

    MerchantJourney(MerchantScene scene) {
        s = scene;
        db = s.lab.db();
        owner = s.merchant;
    }

    private static String id(String response) throws Exception {
        return UUID.fromString((String) JSONObjectUtils.parse(response).get("id")).toString();
    }

    private static Map<String,?> shop(String name,String... categories) {
        return Map.of("name",name,"categories",List.of(categories));
    }

    private static Map<String,?> change(int version,String action) {
        return Map.of("version",version,"action",action,"reason","SYNTHETIC-rule");
    }

    // A new tuple or update changes the physical row and transaction identifiers. Never read payloads here.
    private List<String> snapshot() {
        var tables = db.queryForList("SELECT tablename FROM pg_tables WHERE schemaname='merchant' ORDER BY 1",
                String.class);
        assertTrue(tables.containsAll(List.of("command","shop","shop_audit","application","entitlement")));
        var rows = new ArrayList<String>();
        for (var table : tables) {
            assertTrue(table.matches("[a-z_]+"));
            rows.addAll(db.queryForList("SELECT tableoid::text||':'||xmin::text||':'||ctid::text FROM merchant."
                    + table + " ORDER BY 1",String.class));
        }
        return rows;
    }

    private void denied(String token,String path,String key,Map<String,?> body,int status) throws Exception {
        var before = snapshot();
        s.call(token,path,key,body,status);
        assertTrue(before.equals(snapshot()),"Denied request changed merchant data");
        denials++;
    }

    private void decide(String application,int version,boolean approved) throws Exception {
        s.call(s.reviewer,P+"applications/"+application+"/decision",application,Map.of(
                "version",version,"decision",approved ? "APPROVED" : "REJECTED",
                "reason",approved ? "" : "SYNTHETIC-update"),200);
    }

    private String openTwice(EdgeChild peer) throws Exception {
        var request = shop("Alpha","DIGITAL");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> s.send(peer,owner,M+"shops","open",request));
            var second = s.call(owner,M+"shops","open",request,200);
            var response = first.get(10,TimeUnit.SECONDS);
            assertEquals(200,response.statusCode());
            assertTrue(second.equals(response.body()));
            assertEquals(1,count("shop"));
            return id(second);
        }
    }

    private String onboardOther(String other) throws Exception {
        String proof = id(s.call(other,M+"materials","proof",material("other"),200));
        String app = id(s.call(other,M+"applications","submit-1",Map.of("legalName","SYNTHETIC-other",
                "contact","SYNTHETIC-owner","materials",List.of(proof),"categories",List.of("DIGITAL")),200));
        decide(app,1,true);
        return id(s.call(other,M+"shops","open",shop("Bravo","DIGITAL"),200));
    }

    private static String state(String shop) {
        return "shops/"+shop+"/state";
    }

    private void verify(String token,String shop,String reason,int version,boolean allowNew) throws Exception {
        var policy = JSONObjectUtils.parse(s.get(token,M+state(shop),200));
        assertEquals(reason,policy.get("reason"));
        assertEquals(version,((Number)policy.get("version")).intValue());
        assertEquals(allowNew,policy.get("newOrders"));
    }

    private void expand(String a,String c,String other) throws Exception {
        String proof = id(s.call(owner,M+"materials","proof",material("digital"),200));
        denied(other,M+"materials/"+proof,null,null,404);
        for (int version : List.of(3,4)) {
            String app = id(s.call(owner,M+"extensions","extend-"+version,Map.of(
                    "contact","SYNTHETIC-contact-"+version,"materials",List.of(proof),"categories",List.of("FOOD")),200));
            denied(other,M+"applications/"+app,null,null,404);
            assertTrue(s.get(s.reviewer,P+"applications/page/0",200).contains(app));
            assertTrue(s.get(s.reviewer,P+"applications/"+app,200).contains(proof));
            verify(owner,a,"OPEN",1,true);
            denied(owner,M+"shops","food",shop("Food","FOOD"),403);
            decide(app,version,version==4);
            if (version==3) {
                verify(owner,c,"OPEN",1,true);
                denied(owner,M+"shops","mixed",shop("Mixed","DIGITAL","FOOD"),403);
                denied(owner,M+"shops","food",shop("Food","FOOD"),403);
            }
        }
        String food = id(s.call(owner,M+"shops","food",shop("Food","FOOD"),200));
        for (var shop : List.of(a,c,food)) {
            var result = JSONObjectUtils.parse(s.get(owner,M+"shops/"+shop+"/categories/FOOD",200));
            assertEquals(shop.equals(food),result.get("allowed"));
        }
    }

    private void revokeInFlight(String c) throws Exception {
        // Block the UPDATE after the online session check. Logout cannot recall an admitted transaction.
        var source = Objects.requireNonNull(db.getDataSource());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
                var holder = source.getConnection(); var observer = source.getConnection();
                var monitor = observer.createStatement();
                var lock = holder.prepareStatement("SELECT id FROM merchant.shop WHERE id=? FOR UPDATE")) {
            holder.setAutoCommit(false);
            try {
                lock.setObject(1,UUID.fromString(c));
                try (var rows = lock.executeQuery()) {
                    assertTrue(rows.next());
                }
                var pending = pool.submit(() -> s.send(s.gateway,owner,M+state(c),"inflight",change(1,"PAUSE")));
                ReviewRaceIT.awaitWaiters(monitor,1);
                assertEquals(200,s.owner.post(s.identity,"/auth/merchant/logout",Map.of()).statusCode());
                holder.commit();
                assertEquals(200,pending.get(8,TimeUnit.SECONDS).statusCode());
            } finally {
                holder.rollback();
            }
        }
        denied(owner,M+state(c),"inflight",change(1,"PAUSE"),401);
        denied(owner,M+state(c),"after",change(2,"RESUME"),401);
    }

    private int count(String table) {
        return db.queryForObject("SELECT count(*) FROM merchant."+table,Integer.class);
    }

    void run(EdgeChild peer) throws Exception {
        String a = openTwice(peer);
        String c = id(s.call(owner,M+"shops","c",shop("Charlie","DIGITAL"),200));
        String other = s.secondMerchant();
        String b = onboardOther(other);
        for (var shop : List.of(a,c)) {
            denied(other,M+"shops/"+shop,null,null,404);
            denied(other,M+state(shop),"foreign",change(1,"PAUSE"),404);
        }
        denied(other,M+"shops/"+UUID.randomUUID(),null,null,404);
        expand(a,c,other);
        s.call(owner,M+state(a),"pause",change(1,"PAUSE"),200);
        s.call(s.reviewer,P+state(a),"freeze",change(2,"FREEZE_BUSINESS"),200);
        verify(owner,a,"BUSINESS",3,false);
        denied(owner,M+state(a),"bypass",change(3,"UNFREEZE"),403);
        s.call(s.reviewer,P+state(a),"lift",change(3,"UNFREEZE"),200);
        verify(owner,a,"PAUSED",4,false);
        verify(owner,c,"OPEN",1,true);
        verify(other,b,"OPEN",1,true);
        denied(owner,M+state(a),"close",change(4,"CLOSE"),409);
        revokeInFlight(c);
        s.identity.close();
        denied(other,M+state(b),"offline",change(1,"PAUSE"),503);
        assertEquals(List.of("1:REJECTED","2:APPROVED","3:REJECTED","4:APPROVED"),db.queryForList("""
                SELECT version||':'||status FROM merchant.application WHERE applicant=(
                    SELECT applicant FROM merchant.application WHERE version=4) ORDER BY version
                """,String.class));
        for (var table : List.of("application","decision","notification")) assertEquals(5,count(table));
        for (var table : List.of("business","proprietor")) assertEquals(2,count(table));
        assertEquals(3,count("entitlement"));
        assertEquals(4,count("shop"));
        assertEquals(4,count("shop_category"));
        assertEquals(4,count("shop_audit"));
        assertEquals(List.of("PAUSE","FREEZE_BUSINESS","UNFREEZE"),db.queryForList(
                "SELECT action FROM merchant.shop_audit WHERE shop_id=? ORDER BY version",String.class,UUID.fromString(a)));
        System.out.println("M7-D journey versions=4+1 decisions=5 notifications=5 proprietors=2 entitlements=3"
                +" shops=4 categories=4 audits=3+1 afterLift=PAUSED siblingsOpen=2 admittedBeforeLogout=200"
                +" revokedWrites=2 offlineWrite=503 deniedSnapshots="+denials+" changed=0");
    }
}
