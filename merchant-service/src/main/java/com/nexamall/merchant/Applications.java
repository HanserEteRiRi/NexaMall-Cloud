package com.nexamall.merchant;

import static com.nexamall.merchant.Rejected.require;
import java.util.*;

import org.springframework.stereotype.Component;

@Component
final class Applications {
    private final ApplicationStore store;
    private final ShopStore shops;
    private final CategoryMapper categories;

    Applications(ApplicationStore store, CategoryMapper categories, ShopStore shops) {
        this.shops = shops;
        this.store = store;
        this.categories = categories;
    }

    static String text(Object value, int max) {
        if (!(value instanceof String s) || s.isBlank() || s.length() > max || !s.equals(s.strip())
                || s.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c)==Character.SURROGATE))
            throw new Rejected(400);
        return s;
    }

    static Set<String> entries(Object value, int max) {
        if (!(value instanceof List<?> items) || items.isEmpty() || items.size() > max) throw new Rejected(400);
        var result = new TreeSet<String>();
        for (Object item : items) require(result.add(text(item, 64)), 400);
        return result;
    }

    Object submit(Actor actor, Map<String,Object> fields, boolean extend) {
        require(fields.keySet().equals(extend ? Set.of("contact","categories","materials")
                : Set.of("legalName","contact","categories","materials")),400);
        var owner = shops.owner(actor.id());
        require(extend == (owner != null),409);
        String legal = owner == null ? text(fields.get("legalName"),100) : owner.legalName();
        String contact = text(fields.get("contact"),100);
        var codes = entries(fields.get("categories"), 3);
        var proofs = entries(fields.get("materials"), 3);
        for (String code : codes) require(categories.selectById(code) != null,400);
        for (String proof : proofs) {
            require(proof.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"),400);
            require(store.material(proof,actor.id(),false) != null,404);
        }
        require(!store.pending(actor.id()),409);
        if (owner != null) require(Collections.disjoint(codes,shops.authorized(owner.business())),409);
        return append(actor, extend ? "EXTEND" : "ONBOARD", legal, contact, codes, proofs);
    }

    private Object append(Actor actor, String purpose, String legal, String contact,
                          Set<String> codes, Set<String> proofs) {
        String id = UUID.randomUUID().toString();
        int version = store.next(actor.id());
        store.submit(id,actor.id(),version,purpose,legal,contact);
        for (String code : codes) store.category(id,code);
        for (String proof : proofs) store.attach(id,actor.id(),proof);
        return Map.of("id",id,"version",version,"status","PENDING");
    }

    Object read(Actor actor, String name, String path) {
        boolean reviewer = actor.domain().equals("PLATFORM");
        String key = path.substring(path.lastIndexOf('/')+1);
        if (name.equals("history") || name.equals("pending"))
            return store.page(actor.id(), reviewer, Integer.parseInt(key)*20);
        if (name.equals("material")) {
            var data = store.material(key,actor.id(),reviewer);
            if (data == null) throw new Rejected(404);
            return Map.of("id",key,"type","text/plain","content",data);
        }
        var detail = store.detail(key,actor.id(),reviewer);
        if (detail == null) throw new Rejected(404);
        return Map.of("application",detail,"categories",store.categories(key),"materials",store.proofs(key));
    }
}
