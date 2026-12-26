package com.nexamall.merchant;

import static com.nexamall.merchant.Rejected.require;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

import com.nexamall.access.MerchantRoute;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Service
class MerchantService {
    static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final CategoryMapper categories;
    private final Applications applications;
    private final Reviews reviews;
    private final Shops shops;
    private final ShopOperations operations;
    private final Commands commands;
    private final StaffRights rights;
    private final StaffRoles roles;
    private final Invitations invitations;
    private final Acceptance acceptance;
    private final StaffChanges changes;

    MerchantService(CategoryMapper categories, Commands commands, Applications applications, Reviews reviews, Shops shops,
                    ShopOperations operations, StaffRights rights, StaffRoles roles, Invitations invitations,
                    Acceptance acceptance, StaffChanges changes) {
        this.changes = changes;
        this.acceptance = acceptance;
        this.invitations = invitations;
        this.rights = rights;
        this.roles = roles;
        this.operations = operations;
        this.shops = shops;
        this.reviews = reviews;
        this.applications = applications;
        this.categories = categories;
        this.commands = commands;
    }

    @Transactional(timeout = 3)
    public String execute(Actor actor, MerchantRoute route, String path, String key, Map<String,Object> body) {
        require(route.area().toUpperCase(Locale.ROOT).equals(actor.domain()),403);
        if (route.write()) commands.lock(actor.domain() + actor.id());
        if (route.area().equals("platform")) require(commands.reviewer(actor.id()), 403);
        if (!route.write()) return JSON.writeValueAsString(read(actor, route.name(), path));

        if (route.name().equals("open") || route.name().equals("extend")) shops.requireOwner(actor);
        String member = null;
        if (route.name().equals("change")) {
            member = rights.authorizeChange(actor,path,body);
            operations.access(actor,path);
        }
        if (Set.of("createRole","reviseRole","grant","remove","leave").contains(route.name()))
            rights.lock(rights.owned(actor),true);
        if (Set.of("invite","resend","cancel").contains(route.name()))
            invitations.authorize(actor,route.name(),path,body);
        if (route.name().equals("accept")) acceptance.authorize(actor,path,body);
        byte[] fingerprint = fingerprint(member==null ? path : member+path, body);
        var stored = commands.find(actor.domain(), actor.id(), route.name(), key, fingerprint);
        if (stored != null) {
            require(stored.matches(), 409);
            return stored.reply();
        }
        String reply = JSON.writeValueAsString(write(actor, route.name(), path, body));
        if (member!=null) rights.auditChange(actor,path,member,body.get("action"));
        commands.remember(actor.domain(), actor.id(), route.name(), key, fingerprint, reply);
        return reply;
    }

    private Object read(Actor actor, String name, String path) {
        return switch (name) {
            case "history", "pending", "material", "application" -> applications.read(actor, name, path);
            case "delegable" -> roles.delegable(actor,path);
            case "invitations" -> invitations.page(actor,path);
            case "sources" -> roles.sources(actor,path);
            case "staffGrants" -> roles.staffGrants(actor,path);
            case "roles" -> roles.page(actor,path);
            case "inbox" -> reviews.inbox(actor,path);
            case "applicantHistory", "businesses", "businessShops" -> reviews.directory(name,path);
            case "memberships", "staff", "shops", "shop", "allowed", "entitlements" -> shops.read(actor,name,path);
            case "state" -> OperatingPolicy.evaluate(operations.access(actor,path));
            case "categories" -> categories.selectList(null).stream().map(Category::code).sorted().toList();
            case "reviewer" -> Map.of("authorized", true);
            default -> throw new Rejected(404);
        };
    }

    private Object write(Actor actor, String name, String path, Map<String,Object> body) {
        return switch (name) {
            case "grant", "remove", "leave" -> changes.change(actor,name,path,body);
            case "accept" -> acceptance.accept(actor,path);
            case "invite" -> invitations.issue(actor,body);
            case "cancel", "resend" -> invitations.update(actor,path,body,name.equals("resend"));
            case "createRole" -> roles.create(actor,body);
            case "reviseRole" -> roles.revise(actor,path,body);
            case "decision" -> reviews.decide(actor,path,body);
            case "apply", "extend" -> applications.submit(actor,body,name.equals("extend"));
            case "change" -> operations.change(actor,path,body);
            case "open" -> shops.open(actor,body);
            case "upload" -> upload(actor, body);
            default -> throw new Rejected(404);
        };
    }

    private Object upload(Actor actor, Map<String,Object> fields) {
        require(fields.keySet().equals(Set.of("type","content")) && "text/plain".equals(fields.get("type")), 400);
        if (!(fields.get("content") instanceof String s) || !s.matches("SYNTHETIC-[A-Za-z0-9 _-]{1,4086}"))
            throw new Rejected(400);
        require(commands.materials(actor.id()) < 16, 409);
        String id = UUID.randomUUID().toString();
        commands.upload(id, actor.id(), s.getBytes(StandardCharsets.US_ASCII));
        return Map.of("id", id);
    }

    private static byte[] fingerprint(String path, Map<String,Object> body) {
        try {
            var canonical = new TreeMap<>(body);
            if (body.containsKey("grants")) canonical.put("grants",Invitations.parse(body.get("grants")));
            for (String field : List.of("materials", "categories", "actions")) {
                if (body.containsKey(field)) canonical.put(field, Applications.entries(body.get(field), field.equals("actions") ? 4 : 3));
            }
            return MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(List.of(path, canonical)));
        } catch (NoSuchAlgorithmException unsupported) {
            throw new IllegalStateException(unsupported);
        }
    }
}
