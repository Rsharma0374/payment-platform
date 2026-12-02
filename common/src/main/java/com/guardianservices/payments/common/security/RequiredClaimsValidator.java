package com.guardianservices.payments.common.security;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/** Requires {@code sub}, {@code roles} and {@code product == payments} (SECURITY.md A2). */
public class RequiredClaimsValidator implements OAuth2TokenValidator<Jwt> {

    private final String product;

    public RequiredClaimsValidator(String product) {
        this.product = product;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        if (jwt.getSubject() == null || jwt.getSubject().isBlank()) {
            return failure("Missing sub claim");
        }
        if (jwt.getClaim("roles") == null) {
            return failure("Missing roles claim");
        }
        if (!product.equals(jwt.getClaimAsString("product"))) {
            return failure("Token is not issued for product " + product);
        }
        return OAuth2TokenValidatorResult.success();
    }

    private static OAuth2TokenValidatorResult failure(String description) {
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", description, null));
    }
}
