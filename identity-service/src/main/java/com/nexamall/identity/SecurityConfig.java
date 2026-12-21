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
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.oauth2.server.authorization.OAuth2AuthorizationServerConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.*;

@Configuration(proxyBeanMethods = false)
class SecurityConfig {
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
    @Order(1)
    SecurityFilterChain protocol(HttpSecurity http) throws Exception {
        var server = new OAuth2AuthorizationServerConfigurer();
        http.securityMatcher(server.getEndpointsMatcher()).with(server, s -> s.oidc(Customizer.withDefaults()))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .authorizeHttpRequests(a -> a.anyRequest().authenticated());
        return http.build();
    }

    @Bean
    SecurityFilterChain endpoints(HttpSecurity http) throws Exception {
        http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable()).logout(c -> c.disable())
                .csrf(c -> c.csrfTokenRepository(new CookieCsrfTokenRepository())
                        .ignoringRequestMatchers(r -> !r.getRequestURI().startsWith("/auth/") && r.getHeader("Cookie") == null && r.getHeader("Origin") == null
                                && r.getHeader("Sec-Fetch-Site") == null))
                .authorizeHttpRequests(a -> a.requestMatchers("/health", "/csrf", "/auth/**",
                        "/buyer/register", "/buyer/activate", "/buyer/forgot", "/buyer/reset",
                        "/merchant/register", "/merchant/activate", "/merchant/forgot", "/merchant/reset")
                        .permitAll().anyRequest().denyAll())
                .exceptionHandling(e -> e.accessDeniedHandler((r,s,x) -> s.setStatus(403)).authenticationEntryPoint((r, s, x) -> {
                    s.setStatus(404);
                    s.getWriter().write("NOT_FOUND");
                }));
        return http.build();
    }
}
