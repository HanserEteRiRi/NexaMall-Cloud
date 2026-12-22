package com.nexamall.identity;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import org.springframework.security.oauth2.server.authorization.settings.*;

@Component
final class Clients implements RegisteredClientRepository {
    record Pc(String id, String domain, String callback, String audience, String scope) {
        private Set<String> allowed() {
            return switch (id) {
                case "merchant-pc" -> Set.of("openid", scope, "merchant.write");
                case "platform-pc" -> Set.of("openid", scope, "platform.review");
                default -> Set.of("openid", scope);
            };
        }

        boolean accepts(Set<String> requested) {
            return requested.contains("openid") && requested.contains(scope) && allowed().containsAll(requested);
        }

        boolean accepts(String raw) {
            var fields = raw.split(" ", -1);
            var requested = Set.copyOf(List.of(fields));
            return requested.size() == fields.length && accepts(requested);
        }

        RegisteredClient registration() {
            return RegisteredClient.withId(id).clientId(id).redirectUri(callback)
                    .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                    .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                    .scopes(values -> values.addAll(allowed()))
                    .clientSettings(ClientSettings.builder().requireProofKey(true).build())
                    .tokenSettings(TokenSettings.builder().authorizationCodeTimeToLive(Duration.ofSeconds(60))
                            .accessTokenTimeToLive(Duration.ofMinutes(5)).build()).build();
        }
    }
    private final List<Pc> clients;

    Clients(JdbcTemplate db) {
        clients = db.query("SELECT client_id,domain,redirect_uri,audience,scope FROM identity.client",
                (r, i) -> new Pc(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5)));
    }

    Pc pc(String id) {
        return clients.stream().filter(c -> c.id.equals(id)).findFirst().orElse(null);
    }

    public RegisteredClient findById(String id) {
        return findByClientId(id);
    }

    public RegisteredClient findByClientId(String id) {
        Pc pc = pc(id);
        return pc == null ? null : pc.registration();
    }

    public void save(RegisteredClient client) {
        throw new UnsupportedOperationException("Static clients");
    }
}
