package com.nexamall.merchant;

import static com.nexamall.merchant.Rejected.require;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
final class Shops {
    private final ShopStore store;

    private final StaffDirectory directory;

    Shops(ShopStore store, StaffDirectory directory) {
        this.directory = directory;
        this.store = store;
    }

    void requireOwner(Actor actor) {
        require(store.owner(actor.id()) != null,403);
    }

    Object open(Actor actor,Map<String,Object> body) {
        require(body.keySet().equals(Set.of("name","categories")),400);
        String name = Applications.text(body.get("name"),60);
        var codes = Applications.entries(body.get("categories"),3);
        String business = Objects.requireNonNull(store.owner(actor.id())).business();
        require(store.authorized(business).containsAll(codes),403);
        String id = UUID.randomUUID().toString();
        store.open(id,business,name);
        for (String code : codes) store.assign(id,business,code);
        return Map.of("id",id,"name",name,"categories",codes);
    }

    Object read(Actor actor,String operation,String path) {
        var fields = path.split("/");
        if (operation.equals("memberships")) return directory.mine(actor.id(),Integer.parseInt(fields[5])*20);
        if (operation.equals("staff")) {
            var owner = store.owner(actor.id());
            if (owner == null) throw new Rejected(403);
            return directory.staff(owner.business(),Integer.parseInt(fields[5])*20);
        }
        if (operation.equals("shops")) return store.page(actor.id(),Integer.parseInt(fields[5])*20)
                .stream().map(ShopStore.Shop::view).toList();
        if (operation.equals("entitlements")) {
            var owner = store.owner(actor.id());
            if (owner == null) throw new Rejected(403);
            return store.authorized(owner.business());
        }
        var shop = store.detail(actor.id(),fields[4]);
        if (shop == null) throw new Rejected(404);
        var categories = store.categories(shop.id());
        if (operation.equals("allowed")) return Map.of("allowed",categories.contains(fields[6]));
        var detail = new HashMap<>(shop.view());
        detail.put("categories",categories);
        return detail;
    }
}
