package com.nexamall.identity;

import java.util.*;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;

@Component
final class AccessTokens {
    private final NimbusJwtDecoder decoder;

    AccessTokens(JWKSource<SecurityContext> source) throws Exception {
        var key=(RSAKey)source.get(new JWKSelector(new JWKMatcher.Builder().keyType(KeyType.RSA).build()),null)
                .getFirst();
        decoder=NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build();
        decoder.setJwtValidator(new com.nexamall.access.AccessPolicy(key.toRSAPublicKey()));
    }

    Jwt verify(String raw,Clients.Pc pc) {
        Jwt jwt=decoder.decode(raw);
        if (!com.nexamall.access.AccessPolicy.permits(jwt,pc.domain().toLowerCase(Locale.ROOT)))
            throw new BadJwtException("Unexpected scope or domain");
        return jwt;
    }
}
