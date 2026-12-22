package com.nexamall.access;

import java.time.*;
import java.util.*;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.security.KeyFactory;
import com.nimbusds.jose.jwk.RSAKey;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jwt.*;

public final class AccessPolicy implements OAuth2TokenValidator<Jwt> {
    public static final String ISSUER="http://127.0.0.1:9081";
    private final String kid;
    private final JwtTimestampValidator times=new JwtTimestampValidator(Duration.ZERO);

    public AccessPolicy(RSAPublicKey key) throws Exception {
        if (key.getModulus().bitLength()<2048) throw new IllegalArgumentException("Weak key");
        kid=new RSAKey.Builder(key).build().computeThumbprint().toString();
    }

    public static RSAPublicKey trustedKey() throws Exception {
        var spec=new X509EncodedKeySpec(Base64.getDecoder().decode(System.getenv("IDENTITY_PUBLIC_KEY")));
        return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(spec);
    }

    private static boolean uuid(Object input) {
        return input instanceof String s && UUID.fromString(s).toString().equals(s);
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        try {
            var c=jwt.getClaims();
            String domain=jwt.getClaimAsString("domain");
            Instant now=Instant.now(), iat=jwt.getIssuedAt(), exp=jwt.getExpiresAt();
            if ("RS256".equals(jwt.getHeaders().get("alg")) && kid.equals(jwt.getHeaders().get("kid"))
                    && ISSUER.equals(jwt.getClaimAsString("iss")) && "access".equals(c.get("token_use"))
                    && domain!=null && Set.of("BUYER","MERCHANT","PLATFORM").contains(domain)
                    && List.of(domain.toLowerCase(Locale.ROOT)+"-api").equals(jwt.getAudience())
                    && uuid(c.get("sub")) && uuid(c.get("sid"))
                    && c.get("ver") instanceof Long v && v>0
                    && iat!=null && exp!=null && !iat.isAfter(now) && exp.isAfter(now)
                    && !exp.isAfter(iat.plusSeconds(301)) && !times.validate(jwt).hasErrors())
                return OAuth2TokenValidatorResult.success();
        } catch (RuntimeException invalidClaim) {
            // Reject malformed claim types without reproducing their contents.
        }
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
    }

    public static boolean permits(Jwt jwt,String area) {
        Object scope=jwt.getClaims().get("scope");
        String required=area+".read";
        return area.toUpperCase(Locale.ROOT).equals(jwt.getClaimAsString("domain"))
                && (scope instanceof Collection<?> values && values.contains(required)
                    || scope instanceof String s && Arrays.asList(s.split(" ")).contains(required));
    }
}
