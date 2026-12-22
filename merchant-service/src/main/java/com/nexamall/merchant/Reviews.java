package com.nexamall.merchant;

import static com.nexamall.merchant.Rejected.require;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
final class Reviews {
    private final ReviewStore store;
    private final ApplicationStore applications;

    Reviews(ReviewStore store, ApplicationStore applications) {
        this.store = store;
        this.applications = applications;
    }

    Object inbox(Actor actor, String path) {
        return store.inbox(actor.id(),Integer.parseInt(path.substring(path.lastIndexOf('/')+1))*20);
    }

    Object decide(Actor actor,String path,Map<String,Object> body) {
        require(body.keySet().equals(Set.of("version","decision","reason")),400);
        if (!(body.get("version") instanceof Integer version) || version < 1) throw new Rejected(400);
        String decision = Applications.text(body.get("decision"),8);
        require(decision.equals("APPROVED") || decision.equals("REJECTED"),400);
        String reason = decision.equals("APPROVED") && "".equals(body.get("reason"))
                ? "" : Applications.text(body.get("reason"),200);
        String id = path.split("/")[4];
        if (store.decide(id,version,decision,reason) != 1) {
            throw new Rejected(applications.detail(id,actor.id(),true) == null ? 404 : 409);
        }
        var submission = Objects.requireNonNull(applications.detail(id,actor.id(),true));
        store.audit(id,actor.id(),actor.request().toString());
        if (decision.equals("APPROVED")) {
            require(submission.purpose().equals("ONBOARD"),409);
            String business = UUID.randomUUID().toString();
            store.open(business,submission.legalName());
            store.link(id,business);
            require(store.grant(id,business)>0,409);
        }
        store.notifyOwner(id);
        return Map.of("id",id,"version",version,"decision",decision);
    }
}
