package com.nexamall.merchant;

import static com.nexamall.merchant.Rejected.require;
import java.util.*;
import com.nexamall.merchant.StateStore.State;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

@Component
final class ShopOperations {
    private final StateStore store;
    private final Clearance clearance;

    ShopOperations(StateStore store, ObjectProvider<Clearance> checks) {
        this.store = store;
        this.clearance = checks.getIfAvailable(() -> shop -> null);
    }

    State access(Actor actor, String path) {
        State state = store.read(path.split("/")[4],actor.id(),actor.domain().equals("PLATFORM"));
        if (state == null) throw new Rejected(404);
        return state;
    }

    OperatingPolicy change(Actor actor,String path,Map<String,Object> body) {
        require(body.keySet().equals(Set.of("version","action","reason")),400);
        if (!(body.get("version") instanceof Integer version) || version < 1) throw new Rejected(400);
        String action = Applications.text(body.get("action"),32);
        String reason = Applications.text(body.get("reason"),200);
        String shop = path.split("/")[4];
        State old = access(actor,path);
        require(!old.closed() && old.version()==version,409);
        State next = actor.domain().equals("MERCHANT") ? owner(old,action,shop) : platform(old,action);
        require(store.change(shop,next)==1,409);
        store.audit(shop,next.version(),actor.id(),actor.domain(),action,reason,actor.request().toString());
        return OperatingPolicy.evaluate(next);
    }

    private State owner(State old,String action,String shop) {
        if (action.equals("CLOSE")) {
            require(clearance.settled(shop),409);
            return new State(old.version()+1,old.intent(),old.restriction(),true);
        }
        String intent = switch(action) {
            case "RESUME" -> "OPEN";
            case "PAUSE" -> "PAUSED";
            default -> throw new Rejected(403);
        };
        require(!intent.equals(old.intent()),409);
        return new State(old.version()+1,intent,old.restriction(),false);
    }

    private static State platform(State old,String action) {
        String restriction = switch(action) {
            case "FREEZE_BUSINESS" -> "BUSINESS";
            case "FREEZE_RISK" -> "RISK";
            case "UNFREEZE" -> "NONE";
            default -> throw new Rejected(403);
        };
        require(!restriction.equals(old.restriction()),409);
        return new State(old.version()+1,old.intent(),restriction,false);
    }
}
