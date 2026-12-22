package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;
import java.util.*;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtException;

class AccessTokensTest {
    private static final Clients.Pc BUYER = new Clients.Pc("buyer-pc","BUYER","unused","buyer-api","buyer.read");

    private static String issue(RSAKey key,String issuer,Instant end) throws Exception {
        var claims=new JWTClaimsSet.Builder().issuer(issuer).audience(BUYER.audience())
                .subject(UUID.randomUUID().toString()).claim("sid",UUID.randomUUID().toString())
                .claim("ver",1).claim("scope",List.of("openid",BUYER.scope()))
                .claim("domain",BUYER.domain()).claim("token_use","access")
                .issueTime(Date.from(end.minusSeconds(300))).expirationTime(Date.from(end)).build();
        var jwt=new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    @Test
    void rejectsUntrustedSignatureUnexpectedIssuerAndExpiry() throws Exception {
        var generator=new RSAKeyGenerator(2048).keyIDFromThumbprint(true);
        var key=generator.generate();
        var keys=new JWKSet(key.toPublicJWK());
        var check=new AccessTokens((selector,ctx)->selector.select(keys));
        Instant now=Instant.now();
        assertNotNull(check.verify(issue(key,SecurityConfig.ISSUER,now.plusSeconds(120)),BUYER));
        for (String bad: List.of(issue(key,"https://other.invalid",now.plusSeconds(120)),
                issue(generator.generate(),SecurityConfig.ISSUER,now.plusSeconds(120)),
                issue(key,SecurityConfig.ISSUER,now))) {
            assertThrows(JwtException.class,()->check.verify(bad,BUYER));
        }
    }

}
