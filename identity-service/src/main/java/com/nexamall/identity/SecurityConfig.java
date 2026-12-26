package com.nexamall.identity;

import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.*;
import java.util.Base64;

import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;

import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.oauth2.server.authorization.OAuth2AuthorizationServerConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.*;

@Configuration(proxyBeanMethods = false)
class SecurityConfig {
    private static final String LEGACY = "/(buyer|merchant)/(register|activate|forgot|reset)";
    static final String ISSUER = "http://127.0.0.1:9081";

    @Bean
    AuthorizationServerSettings settings() {
        return AuthorizationServerSettings.builder().issuer(ISSUER).build();
    }

    @Bean
    JWKSource<SecurityContext> keys() throws Exception {
        var factory = KeyFactory.getInstance("RSA");
        var key = (RSAPrivateCrtKey) factory.generatePrivate(new PKCS8EncodedKeySpec(
                Base64.getDecoder().decode(System.getenv("IDENTITY_SIGNING_KEY"))));
        if (key.getModulus().bitLength() < 2048) throw new IllegalStateException("Invalid signing key");
        var pub = (RSAPublicKey) factory.generatePublic(new RSAPublicKeySpec(key.getModulus(), key.getPublicExponent()));
        var jwks = new JWKSet(new RSAKey.Builder(pub).privateKey(key).keyIDFromThumbprint().build());
        return (selector, context) -> selector.select(jwks);
    }

    @Bean
    org.springframework.security.oauth2.server.authorization.token.OAuth2TokenCustomizer<
            org.springframework.security.oauth2.server.authorization.token.JwtEncodingContext> claims(Clients clients) {
        return context -> {
            var principal=context.getPrincipal();
            if (principal==null || !(principal.getDetails() instanceof Sessions.User user)) throw Grants.invalid();
            var pc=clients.pc(context.getRegisteredClient().getId());
            if (!pc.domain().equals(user.domain())) throw Grants.invalid();
            boolean access="access_token".equals(context.getTokenType().getValue());
            context.getClaims().subject(user.account().toString())
                    .audience(java.util.List.of(access ? pc.audience() : pc.id()))
                    .claim("domain",user.domain()).claim("ver",user.version())
                    .claim("token_use",access?"access":"id").claim("sid",user.id().toString())
                    .claim("amr",java.util.List.of(user.method().split("[+]")))
                    .expiresAt(java.time.Instant.now().plusSeconds(300));
        };
    }

    private static void capabilities(java.util.Map<String,Object> values) {
        values.keySet().removeIf(k -> k.startsWith("revocation_") || k.startsWith("introspection_")
                || k.startsWith("device_") || k.startsWith("pushed_") || k.startsWith("userinfo_")
                || k.startsWith("end_session_") || k.startsWith("registration_"));
        values.put("grant_types_supported",java.util.List.of("authorization_code"));
        values.put("response_types_supported",java.util.List.of("code"));
        values.put("token_endpoint_auth_methods_supported",java.util.List.of("none"));
        values.put("code_challenge_methods_supported",java.util.List.of("S256"));
        values.put("scopes_supported",java.util.List.of("openid","buyer.read","merchant.read","platform.read",
                "merchant.write","platform.review"));
    }

    @Bean
    AccountPages accountPages() throws java.io.IOException {
        return new AccountPages(System.getenv("NM_ACCOUNT_DIST"));
    }

    @Bean
    @Order(1)
    SecurityFilterChain protocol(HttpSecurity http, Clients clients, Sessions sessions, AccountPages pages) throws Exception {
        var server = new OAuth2AuthorizationServerConfigurer();
        http.addFilterAfter(new ProtocolBoundary(clients,sessions,pages),
                        org.springframework.security.web.context.SecurityContextHolderFilter.class)
                .securityMatcher(server.getEndpointsMatcher()).with(server, s -> s
                        .authorizationServerMetadataEndpoint(e -> e.authorizationServerMetadataCustomizer(
                                m -> m.claims(SecurityConfig::capabilities)))
                        .oidc(o -> o.providerConfigurationEndpoint(e -> e.providerConfigurationCustomizer(
                                m -> m.claims(SecurityConfig::capabilities)))))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .authorizeHttpRequests(a -> a.anyRequest().authenticated());
        return http.build();
    }

    @Bean
    SecurityFilterChain endpoints(HttpSecurity http, AccountPages pages) throws Exception {
        http.addFilterBefore(pages::serve, org.springframework.security.web.access.intercept.AuthorizationFilter.class)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable()).logout(c -> c.disable())
                .csrf(c -> c.csrfTokenRepository(new CookieCsrfTokenRepository())
                        .ignoringRequestMatchers(r -> r.getRequestURI().matches(LEGACY)
                                && r.getHeader("Cookie") == null && r.getHeader("Origin") == null
                                && r.getHeader("Sec-Fetch-Site") == null))
                .authorizeHttpRequests(a -> a.requestMatchers("/health", "/csrf", "/auth/**",
                        "/buyer/register", "/buyer/activate", "/buyer/forgot", "/buyer/reset",
                        "/merchant/register", "/merchant/activate", "/merchant/forgot", "/merchant/reset")
                        .permitAll().anyRequest().denyAll())
                .exceptionHandling(e -> e.accessDeniedHandler((r,s,x) -> {
                    if (r.getRequestURI().startsWith("/auth/") || r.getRequestURI().matches(LEGACY)) {
                        s.setStatus(403);
                    } else {
                        s.setStatus(404);
                        s.getWriter().write("NOT_FOUND");
                    }
                }).authenticationEntryPoint((r, s, x) -> {
                    s.setStatus(404);
                    s.getWriter().write("NOT_FOUND");
                }));
        return http.build();
    }
}
