package com.guardianservices.payments.common.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.ProblemDetailsAdvice;
import java.time.Duration;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.boot.actuate.health.HealthEndpoint;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * Default-deny OAuth2 resource server shared by every service. Only {@code /actuator/health}
 * (and Swagger in dev) is anonymous; everything else needs a valid RS256 token for the payments' product.
 */
@org.springframework.boot.autoconfigure.AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableConfigurationProperties(PaymentsSecurityProperties.class)
@EnableMethodSecurity
public class PaymentsSecurityAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(JwtDecoder.class)
    public JwtDecoder jwtDecoder(PaymentsSecurityProperties props) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(props.jwksUri())
                .jwsAlgorithm(SignatureAlgorithm.RS256).build();
        OAuth2TokenValidator<Jwt> issuer = new JwtClaimValidator<String>("iss", props.issuer()::equals);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(Duration.ofSeconds(30)),
                issuer,
                new RequiredClaimsValidator(props.product())));
        return decoder;
    }

    /** SECURITY A4: request bodies over 64 KB are refused. Runs before Spring Security so nothing is read first. */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<RequestSizeLimitFilter> requestSizeLimitFilter(
            ObjectMapper mapper, Environment env) {
        long limit = env.getProperty("payments.http.max-body-bytes", Long.class, 64L * 1024);
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
                new RequestSizeLimitFilter(limit, mapper));
        registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }

    @Bean
    public JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        JwtRoleConverter roles = new JwtRoleConverter();
        converter.setJwtGrantedAuthoritiesConverter(roles);
        return converter;
    }

    /**
     * Actuator (SECURITY A3/A8). When a separate management port is configured (loopback only), metrics are served
     * there without a token: the network boundary is the control, and it is what Prometheus scrapes. On the public
     * port everything under /actuator except /health (liveness only, no details) needs the ADMIN role.
     */
    @Bean
    @Order(1)
    public SecurityFilterChain actuatorSecurityFilterChain(HttpSecurity http, JwtAuthenticationConverter converter,
            ObjectMapper mapper, Environment env) throws Exception {
        RequestMatcher onManagementPort = request -> {
            Integer management = env.getProperty("local.management.port", Integer.class);
            int server = env.getProperty("local.server.port", Integer.class, -1);
            // numeric comparison on purpose: boxed Integers above 127 are different objects, so == / != would lie
            return management != null && management.intValue() != server && request.getLocalPort() == management.intValue();
        };
        http.securityMatcher(EndpointRequest.toAnyEndpoint())
                .authorizeHttpRequests(a -> a
                        .requestMatchers(onManagementPort).permitAll()
                        .requestMatchers(EndpointRequest.to(HealthEndpoint.class)).permitAll()
                        .anyRequest().hasRole("ADMIN"));
        return resourceServer(http, converter, mapper).build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain securityFilterChain(HttpSecurity http, PaymentsSecurityProperties props,
            JwtAuthenticationConverter converter, ObjectMapper mapper) throws Exception {
        resourceServer(http, converter, mapper).authorizeHttpRequests(a -> {
            a.requestMatchers("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness")
                    .permitAll();
            if (props.permitSwagger()) {
                a.requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**").permitAll();
            }
            a.anyRequest().authenticated();
        });
        return http.build();
    }

    /** Stateless bearer-token API: JSON problem responses for 401/403, no cache, RS256 JWT validation. */
    private static HttpSecurity resourceServer(HttpSecurity http, JwtAuthenticationConverter converter,
            ObjectMapper mapper) throws Exception {
        AuthenticationEntryPoint entryPoint = (req, res, ex) -> writeProblem(mapper, res,
                ErrorCode.UNAUTHENTICATED, 401, "Authentication required");
        AccessDeniedHandler denied = (req, res, ex) -> writeProblem(mapper, res,
                ErrorCode.FORBIDDEN, 403, "Access denied");
        return http.csrf(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(h -> h.cacheControl(Customizer.withDefaults())
                        .contentTypeOptions(Customizer.withDefaults())
                        // only emitted on HTTPS requests (Spring ignores it on plain HTTP); Kong sets it at the edge too
                        .httpStrictTransportSecurity(hsts -> hsts.maxAgeInSeconds(31_536_000).includeSubDomains(true)))
                .exceptionHandling(e -> e.authenticationEntryPoint(entryPoint).accessDeniedHandler(denied))
                .oauth2ResourceServer(o -> o
                        .jwt(j -> j.jwtAuthenticationConverter(converter))
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(denied));
    }

    private static void writeProblem(ObjectMapper mapper, jakarta.servlet.http.HttpServletResponse res,
            ErrorCode code, int status, String detail) throws java.io.IOException {
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        res.setHeader("Cache-Control", "no-store");
        mapper.writeValue(res.getOutputStream(), ProblemDetailsAdvice.problem(code, detail));
    }
}
