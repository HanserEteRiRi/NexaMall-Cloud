package com.nexamall.access;

import java.util.*;
import org.springframework.security.oauth2.jwt.Jwt;

/** Only explicit external methods and raw paths have a matching merchant operation. */
public record MerchantRoute(String area, String name, boolean write) {
    public static MerchantRoute match(String method, String path) {
        return switch (method + " " + path) {
            case "GET /api/merchant/categories" -> new MerchantRoute("merchant", "categories", false);
            case "POST /api/merchant/materials" -> new MerchantRoute("merchant", "upload", true);
            case "GET /api/platform/reviewer" -> new MerchantRoute("platform", "reviewer", false);
            default -> null;
        };
    }

    public boolean permits(Jwt jwt) {
        if (!AccessPolicy.permits(jwt, area)) return false;
        if (!write && area.equals("merchant")) return true;
        String required = area.equals("merchant") ? "merchant.write" : "platform.review";
        Object scope = jwt.getClaims().get("scope");
        return scope instanceof Collection<?> values && values.contains(required)
                || scope instanceof String value && Arrays.asList(value.split(" ")).contains(required);
    }
}
