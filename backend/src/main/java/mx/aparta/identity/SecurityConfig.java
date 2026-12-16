package mx.aparta.identity;

import jakarta.servlet.DispatcherType;
import mx.aparta.shared.AppConfig;
import mx.aparta.shared.RequestGuard;
import org.springframework.boot.jackson.autoconfigure.JsonFactoryBuilderCustomizer;
import org.springframework.boot.web.servlet.ServletListenerRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.web.util.HttpSessionMutexListener;
import tools.jackson.core.StreamReadConstraints;

@Configuration
class SecurityConfig {

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    ServletListenerRegistrationBean<HttpSessionMutexListener> sessionMutex() {
        return new ServletListenerRegistrationBean<>(new HttpSessionMutexListener());
    }

    @Bean
    JsonFactoryBuilderCustomizer jsonLimits() {
        return builder -> builder.streamReadConstraints(
                StreamReadConstraints.builder().maxNestingDepth(16).maxStringLength(8192)
                        .maxNumberLength(24).maxDocumentLength(RequestGuard.BODY_LIMIT)
                        .maxTokenCount(4096).build());
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, AppConfig config, RequestGuard guard, AccountAccess accounts) throws Exception {
        http.authorizeHttpRequests(auth -> auth
                .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.FORWARD).permitAll()
                .requestMatchers(HttpMethod.GET, "/api/auth/csrf", "/api/config", "/api/public/*").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/webhooks/pey", "/api/public/*/simular").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/auth/login", "/api/registration", "/api/registration/verify",
                        "/api/registration/finish", "/api/registration/cancel", "/api/account/email/challenges",
                        "/api/account/email/verifications", "/api/mfa/options", "/api/mfa/verify",
                        "/api/recovery/start", "/api/recovery/proof", "/api/recovery/finish").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/registration").permitAll()
                .requestMatchers("/api/reviews", "/api/reviews/**").hasRole("ACCOUNT_REVIEW")
                .requestMatchers("/api/support/**").hasRole("ACCOUNT_SUPPORT")
                .requestMatchers("/api/account", "/api/account/**").hasAnyRole("MERCHANT", "ACCOUNT_REVIEW", "ACCOUNT_SUPPORT")
                .requestMatchers("/api/**").hasRole("MERCHANT")
                .requestMatchers(HttpMethod.GET, "/", "/index.html", "/assets/**", "/p", "/nuevo", "/historial",
                        "/pedidos/*", "/registro", "/acceso-seguro", "/recuperar", "/cuenta", "/actuator/health",
                        "/favicon.svg", "/marca.jpg").permitAll()
                .anyRequest().denyAll());
        http.securityContext(context -> context.securityContextRepository(accounts.contexts()));
        http.addFilterAfter(accounts.validator(), SecurityContextHolderFilter.class);
        http.csrf(csrf -> csrf.csrfTokenRepository(accounts.csrf()).ignoringRequestMatchers(request ->
                request.getMethod().equals("POST") && request.getRequestURI().equals("/api/webhooks/pey")));
        http.logout(logout -> logout.logoutUrl("/api/auth/logout").deleteCookies("APARTA_SESSION")
                .logoutSuccessHandler((request, response, auth) -> response.setStatus(204)));
        http.sessionManagement(sessions -> sessions.sessionFixation().changeSessionId());
        http.exceptionHandling(exceptions -> exceptions
                .authenticationEntryPoint((request, response, failure) ->
                        guard.reject(response, 401, "Inicia sesión para continuar."))
                .accessDeniedHandler((request, response, failure) ->
                        guard.reject(response, 403, "La solicitud no está autorizada. Actualiza la página.")));
        http.requestCache(cache -> cache.disable());
        http.headers(headers -> headers
                .contentSecurityPolicy(csp -> csp.policyDirectives("""
                        default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; \
                        connect-src 'self'; font-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'
                        """.strip()))
                .frameOptions(frame -> frame.deny())
                .referrerPolicy(referrer -> referrer.policy(ReferrerPolicy.NO_REFERRER))
                .permissionsPolicyHeader(policy -> policy.policy("camera=(), microphone=(), geolocation=()"))
                .httpStrictTransportSecurity(hsts -> hsts.requestMatcher(request -> config.secureCookie()))
                .contentTypeOptions(Customizer.withDefaults()));
        return http.build();
    }
}
