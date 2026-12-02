package com.guardianservices.payments.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

class JwtRoleConverterTest {

    private final JwtRoleConverter converter = new JwtRoleConverter();

    private static Jwt jwt(Object roles, String product) {
        Jwt.Builder b = Jwt.withTokenValue("t").header("alg", "RS256").subject("u1")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).claim("product", product);
        if (roles != null) {
            b.claim("roles", roles);
        }
        return b.build();
    }

    @Test
    void mapsKnownRolesAndDropsUnknown() {
        var auths = converter.convert(jwt(List.of("MAKER", "checker", "ROLE_OPS", "SUPERUSER"), "payments"));
        assertThat(auths.stream().map(GrantedAuthority::getAuthority))
                .containsExactlyInAnyOrder("ROLE_MAKER", "ROLE_CHECKER", "ROLE_OPS");
    }

    @Test
    void missingRolesClaimGivesNoAuthorities() {
        assertThat(converter.convert(jwt(null, "payments"))).isEmpty();
    }

    @Test
    void spaceSeparatedStringSupported() {
        assertThat(converter.convert(jwt("MAKER ADMIN", "payments"))).hasSize(2);
    }

    @Test
    void validatorRequiresPaymentsProduct() {
        var validator = new RequiredClaimsValidator("payments");
        assertThat(validator.validate(jwt(List.of("MAKER"), "payments")).hasErrors()).isFalse();
        assertThat(validator.validate(jwt(List.of("MAKER"), "other")).hasErrors()).isTrue();
        assertThat(validator.validate(jwt(List.of("MAKER"), null)).hasErrors()).isTrue();
        assertThat(validator.validate(jwt(null, "payments")).hasErrors()).isTrue();
    }
}
