package com.guardianservices.payments.common.security;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

/** Maps the {@code roles} claim to {@code ROLE_*} authorities; unknown roles are ignored. */
public class JwtRoleConverter implements Converter<Jwt, Collection<GrantedAuthority>> {

    public static final Set<String> KNOWN_ROLES = Set.of("MAKER", "CHECKER", "OPS", "ADMIN");

    @Override
    public Collection<GrantedAuthority> convert(Jwt jwt) {
        Object claim = jwt.getClaim("roles");
        List<?> raw;
        if (claim instanceof Collection<?> c) {
            raw = List.copyOf(c);
        } else if (claim instanceof String s) {
            raw = List.of(s.split("[ ,]+"));
        } else {
            return List.of();
        }
        return raw.stream()
                .map(String::valueOf)
                .map(r -> r.trim().toUpperCase())
                .map(r -> r.startsWith("ROLE_") ? r.substring(5) : r)
                .filter(KNOWN_ROLES::contains)
                .distinct()
                .<GrantedAuthority>map(r -> new SimpleGrantedAuthority("ROLE_" + r))
                .toList();
    }
}
