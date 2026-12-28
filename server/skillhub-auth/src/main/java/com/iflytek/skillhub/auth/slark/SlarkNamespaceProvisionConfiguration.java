package com.iflytek.skillhub.auth.slark;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/** Exact service-only POST chain. Neither native user auth nor browser CSRF exemptions are widened. */
@Configuration
@ConditionalOnProperty(prefix = "skillhub.auth.slark", name = {"enabled", "provisioning-enabled"}, havingValue = "true")
public class SlarkNamespaceProvisionConfiguration {
    @Bean SlarkNamespaceProvisionSettings slarkNamespaceProvisionSettings(SlarkBridgeSettings bridge,
            @Value("${skillhub.auth.slark.registry-id}") String registryId,
            @Value("${skillhub.auth.slark.provision-token}") String token,
            @Value("${skillhub.auth.slark.controlled-activation-enabled:false}") boolean controlledActivationEnabled,
            @Value("${skillhub.auth.slark.release-commit:}") String releaseCommit,
            @Value("${skillhub.auth.slark.image-digest:}") String imageDigest) {
        return SlarkNamespaceProvisionSettings.from(bridge, registryId, token,
                controlledActivationEnabled, releaseCommit, imageDigest);
    }
    @Bean @Order(-2)
    SecurityFilterChain slarkNamespaceProvisionChain(HttpSecurity http, SlarkNamespaceProvisionSettings settings) throws Exception {
        byte[] expected = ("Bearer " + settings.token()).getBytes(StandardCharsets.UTF_8);
        RequestMatcher provisionMatcher = new AntPathRequestMatcher("/api/v1/internal/slark/namespaces/provision", "POST");
        RequestMatcher migrationMatcher = new AntPathRequestMatcher("/api/v1/internal/slark/migration/import-legacy-skill", "POST");
        RequestMatcher matcher = settings.controlledActivationEnabled()
                ? new OrRequestMatcher(provisionMatcher,
                        new AntPathRequestMatcher("/api/v1/internal/slark/namespaces/transition", "POST"),
                        migrationMatcher)
                : new OrRequestMatcher(provisionMatcher, migrationMatcher);
        http.securityMatcher(matcher)
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .csrf(csrf -> csrf.disable()).requestCache(cache -> cache.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new OncePerRequestFilter() {
                    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                            throws IOException, ServletException {
                        response.setHeader("Cache-Control", "no-store");
                        response.setHeader("Pragma", "no-cache");
                        response.setHeader("Referrer-Policy", "no-referrer");
                        String supplied = request.getHeader("Authorization");
                        if (supplied == null || supplied.length()>263 || request.getHeader("X-Mock-User-Id") != null ||
                                !MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
                            SlarkBridgeGuardFilter.reject(response, 401, "AUTH_REQUIRED"); return;
                        }
                        long maxBytes = migrationMatcher.matches(request) ? 4L * 1024L * 1024L : 4096L;
                        if (request.getContentLengthLong()<0 || request.getContentLengthLong()>maxBytes) {
                            SlarkBridgeGuardFilter.reject(response, 413, "INVALID_REQUEST"); return;
                        }
                        chain.doFilter(request, response);
                    }
                }, CsrfFilter.class);
        return http.build();
    }
}
