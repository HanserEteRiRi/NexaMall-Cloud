package com.nexamall.identity;

import java.time.*;
import java.util.*;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;

@Component
final class AccessTokens {
    private final NimbusJwtDecoder decoder;
    private final String kid;

    AccessTokens(JWKSource<SecurityContext> source) throws Exception {
        var key=(RSAKey)source.get(new JWKSelector(new JWKMatcher.Builder().keyType(KeyType.RSA).build()),null)
                .getFirst();
        kid=key.getKeyID();
        decoder=NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build();
        decoder.setJwtValidator(new org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator<>(
                new JwtIssuerValidator(SecurityConfig.ISSUER),new JwtTimestampValidator(Duration.ZERO)));
    }

    private static boolean scope(Object value,String expected) {
        return value instanceof Collection<?> scopes ? scopes.contains(expected)
                : value instanceof String scope && Arrays.asList(scope.split(" ")).contains(expected);
    }

    Jwt verify(String raw,Clients.Pc pc) {
        Jwt jwt=decoder.decode(raw);
        Instant expires=jwt.getExpiresAt(), issued=jwt.getIssuedAt();
        if (!kid.equals(jwt.getHeaders().get("kid")) || !List.of(pc.audience()).equals(jwt.getAudience())
                || !"access".equals(jwt.getClaimAsString("token_use"))
                || !pc.domain().equals(jwt.getClaimAsString("domain")) || expires==null
                || !Instant.now().isBefore(expires) || issued==null
                || expires.isAfter(issued.plusSeconds(301))
                || jwt.getSubject()==null || jwt.getClaimAsString("sid")==null
                || !(jwt.getClaims().get("ver") instanceof Number)
                || !scope(jwt.getClaims().get("scope"),pc.scope()))
            throw new BadJwtException("Invalid access token");
        return jwt;
    }
}
