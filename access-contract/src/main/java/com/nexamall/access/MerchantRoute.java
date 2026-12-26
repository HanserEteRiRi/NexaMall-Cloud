package com.nexamall.access;

import java.util.*;
import java.util.regex.Pattern;
import org.springframework.security.oauth2.jwt.Jwt;

/** Only explicit external methods and canonical paths have a merchant operation. */
public record MerchantRoute(String area, String name, boolean write) {
    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern PAGE = Pattern.compile("0|[1-9][0-9]{0,3}");

    public static MerchantRoute match(String method, String path) {
        if (!method.equals("GET") && !method.equals("POST")) return null;
        var parts = path.split("/", -1);
        if (parts.length < 4 || !parts[0].isEmpty() || !parts[1].equals("api")
                || !(parts[2].equals("merchant") || parts[2].equals("platform"))) return null;
        boolean write = method.equals("POST");
        String area = parts[2];
        boolean owner = area.equals("merchant");
        String operation = null;
        if (parts.length == 4) {
            operation = switch (method + " " + area + "/" + parts[3]) {
                case "POST merchant/invitations" -> "invite";
                case "POST merchant/roles" -> "createRole";
                case "POST merchant/extensions" -> "extend";
                case "GET merchant/entitlements" -> "entitlements";
                case "POST merchant/shops" -> "open";
                case "GET merchant/categories" -> "categories";
                case "POST merchant/materials" -> "upload";
                case "GET platform/reviewer" -> "reviewer";
                case "POST merchant/applications" -> "apply";
                default -> null;
            };
        } else if (parts.length == 5 && write && owner && parts[3].equals("roles") && ID.matcher(parts[4]).matches()) {
            operation = "reviseRole";
        } else if (parts.length == 5 && ID.matcher(parts[4]).matches() && !write) {
            operation = switch (parts[3]) {
                case "shops" -> owner ? "shop" : null;
                case "applications" -> "application";
                case "materials" -> "material";
                default -> null;
            };
        } else if (parts.length == 6 && owner && write && parts[3].equals("staff")
                && ID.matcher(parts[4]).matches()) {
            operation = switch (parts[5]) {
                case "grant", "remove", "leave" -> parts[5];
                default -> null;
            };
        } else if (parts.length == 6 && owner && write && parts[3].equals("invitations")
                && ID.matcher(parts[4]).matches()) {
            operation = switch (parts[5]) {
                case "accept" -> "accept";
                case "resend" -> "resend";
                case "cancel" -> "cancel";
                default -> null;
            };
        } else if (parts.length == 6 && parts[3].equals("shops") && ID.matcher(parts[4]).matches()
                && parts[5].equals("state")) {
            operation = write ? "change" : "state";
        } else if (parts.length == 6 && write && !owner && parts[3].equals("applications")
                && ID.matcher(parts[4]).matches() && parts[5].equals("decision")) {
            operation = "decision";
        } else if (parts.length == 6 && !write && parts[4].equals("page") && PAGE.matcher(parts[5]).matches()) {
            operation = switch (parts[3]) {
                case "memberships" -> owner ? "memberships" : null;
                case "roles" -> owner ? "roles" : null;
                case "staff" -> owner ? "staff" : null;
                case "shops" -> owner ? "shops" : null;
                case "notifications" -> owner ? "inbox" : null;
                case "businesses" -> owner ? null : "businesses";
                case "applications" -> owner ? "history" : "pending";
                default -> null;
            };
        }
        if (parts.length == 8 && !write && ID.matcher(parts[4]).matches()
                && parts[6].equals("page") && PAGE.matcher(parts[7]).matches()) {
            operation = switch (area + "/" + parts[3] + "/" + parts[5]) {
                case "merchant/shops/roles" -> "delegable";
                case "merchant/shops/invitations" -> "invitations";
                case "merchant/shops/sources" -> "sources";
                case "platform/applications/history" -> "applicantHistory";
                case "platform/businesses/shops" -> "businessShops";
                default -> null;
            };
        }
        if (parts.length == 9 && owner && !write && parts[3].equals("shops") && ID.matcher(parts[4]).matches()
                && parts[5].equals("staff") && ID.matcher(parts[6]).matches()
                && parts[7].equals("page") && PAGE.matcher(parts[8]).matches()) operation = "staffGrants";
        if (parts.length == 7 && owner && !write && parts[3].equals("shops") && ID.matcher(parts[4]).matches()
                && parts[5].equals("categories") && parts[6].matches("[A-Z]{1,24}")) operation = "allowed";
        return operation == null ? null : new MerchantRoute(area, operation, write);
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
