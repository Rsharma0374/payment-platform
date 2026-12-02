package com.guardianservices.payments.ledger.support;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import java.util.Arrays;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

public final class Auth {

    private Auth() {
    }

    /** An authenticated caller with the given subject and roles (without the ROLE_ prefix). */
    public static RequestPostProcessor as(String subject, String... roles) {
        return jwt().jwt(j -> j.subject(subject).claim("product", "payments"))
                .authorities(Arrays.stream(roles).<GrantedAuthority>map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList());
    }
}
