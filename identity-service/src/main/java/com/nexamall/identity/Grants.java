package com.nexamall.identity;

import java.security.Principal;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.FactorGrantedAuthority;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.server.authorization.*;

@Service
class Grants implements OAuth2AuthorizationService {
    private final JdbcTemplate db;
    private final Clients clients;
    private final Sessions sessions;
    private final IdentityStore store;

    Grants(JdbcTemplate db,Clients clients,Sessions sessions,IdentityStore store) {
        this.db=db;
        this.clients=clients;
        this.sessions=sessions;
        this.store=store;
    }

    static Authentication principal(Sessions.User user) {
        var factors = Arrays.stream(user.method().split("[+]"))
                .map(f -> FactorGrantedAuthority.withFactor(switch (f) {
                    case "pwd" -> "PASSWORD";
                    case "email" -> "OTT";
                    case "totp" -> "TOTP";
                    default -> throw invalid();
                }).issuedAt(user.authenticated()).build()).toList();
        var p=UsernamePasswordAuthenticationToken.authenticated(user.account().toString(),null,factors);
        p.setDetails(user);
        return p;
    }

    static OAuth2AuthenticationException invalid() {
        return new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
    }

    @Override
    @Transactional
    public void save(OAuth2Authorization auth) {
        Authentication principal=auth.getAttribute(Principal.class.getName());
        if (principal==null || !(principal.getDetails() instanceof Sessions.User user)) throw invalid();
        var pc=clients.pc(auth.getRegisteredClientId());
        if (!user.equals(sessions.active(user.id(),pc.domain()))) throw invalid();
        var issued=auth.getToken(OAuth2AuthorizationCode.class);
        if (issued==null) throw invalid();
        var code=issued.getToken();
        var access=auth.getAccessToken();
        if (access==null && !issued.isInvalidated()) {
            OAuth2AuthorizationRequest r=auth.getAttribute(OAuth2AuthorizationRequest.class.getName());
            var granted=auth.getAuthorizedScopes();
            if (r==null || !pc.accepts(granted) || !granted.equals(r.getScopes())) throw invalid();
            db.update("""
                    INSERT INTO identity.grant_code(id,selector,browser,client,nonce,challenge,issued,expires,scopes)
                    VALUES(?,?,?,?,?,?,?,?,?)
                    """,auth.getId(),Login.digest(code.getTokenValue()),user.id(),pc.id(),
                    r.getAdditionalParameters().get("nonce"),r.getAdditionalParameters().get("code_challenge"),
                    java.sql.Timestamp.from(code.getIssuedAt()),java.sql.Timestamp.from(code.getExpiresAt()),
                    String.join(" ",new TreeSet<>(granted)));
            db.update("UPDATE identity.browser SET seen=clock_timestamp() WHERE id=?",user.id());
            audit(user,"AUTHORIZED");
        } else {
            int n=db.update("""
                    UPDATE identity.grant_code SET redeemed=clock_timestamp(),access_digest=?
                    WHERE id=? AND redeemed IS NULL AND expires>clock_timestamp()
                    """,access==null ? null : Login.digest(access.getToken().getTokenValue()),
                    auth.getId());
            if (n!=1) throw invalid();
            audit(user,access==null ? "CODE_INVALID" : "TOKEN");
        }
    }

    private void audit(Sessions.User u,String event) {
        store.audit(UUID.randomUUID().toString(),u.domain(),u.account().toString(),event);
    }

    public OAuth2Authorization findByToken(String token,OAuth2TokenType type) {
        if (type!=null && !"code".equals(type.getValue())) return null;
        var rows=db.query("""
                SELECT * FROM identity.grant_code WHERE selector=? AND redeemed IS NULL AND expires>clock_timestamp()
                """,(rs,i)->{
            var pc=clients.pc(rs.getString("client"));
            var user=sessions.active(rs.getObject("browser",UUID.class),pc.domain());
            if (user==null) return null;
            String saved=rs.getString("scopes");
            if (!pc.accepts(saved)) return null;
            var scopes=Set.of(saved.split(" "));
            var request=OAuth2AuthorizationRequest.authorizationCode().clientId(pc.id())
                    .authorizationUri(SecurityConfig.ISSUER+"/oauth2/authorize").redirectUri(pc.callback())
                    .scopes(scopes).additionalParameters(Map.of("nonce",rs.getString("nonce"),
                            "code_challenge",rs.getString("challenge"),"code_challenge_method","S256")).build();
            return OAuth2Authorization.withRegisteredClient(pc.registration()).id(rs.getString("id"))
                    .principalName(user.account().toString()).authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                    .attribute(Principal.class.getName(),principal(user))
                    .attribute(OAuth2AuthorizationRequest.class.getName(),request).authorizedScopes(scopes)
                    .token(new OAuth2AuthorizationCode(token,rs.getTimestamp("issued").toInstant(),
                            rs.getTimestamp("expires").toInstant())).build();
        },Login.digest(token));
        return rows.isEmpty()?null:rows.getFirst();
    }

    // Raw codes and issued tokens cannot be reconstructed by database id.
    public OAuth2Authorization findById(String id) { return null; }

    public void remove(OAuth2Authorization auth) {
        db.update("UPDATE identity.grant_code SET redeemed=clock_timestamp() WHERE id=? AND redeemed IS NULL",auth.getId());
    }
}
