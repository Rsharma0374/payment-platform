package com.guardianservices.payments.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code payments.security.*} configuration. {@code trustedProxies} are the addresses (Kong) whose {@code X-Real-IP} may
 * be believed; empty means no header is ever trusted.
 */
@ConfigurationProperties(prefix = "payments.security")
public record PaymentsSecurityProperties(
        String jwksUri,
        String issuer,
        String product,
        boolean permitSwagger,
        java.util.List<String> trustedProxies) {

    public PaymentsSecurityProperties {
        if (product == null || product.isBlank()) {
            product = "payments";
        }
        if (issuer == null || issuer.isBlank()) {
            issuer = "https://uam.guardianservices.in";
        }
        trustedProxies = trustedProxies == null ? java.util.List.of() : java.util.List.copyOf(trustedProxies);
        if (jwksUri == null || jwksUri.isBlank()) {
            jwksUri = "http://localhost:10009/auth-service/.well-known/jwks.json";
        }
    }
}
