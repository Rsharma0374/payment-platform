package com.guardianservices.payments.common.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Collection;
import java.util.regex.Pattern;

/**
 * The caller's address for audit trails (SECURITY A4, UAM finding SEC-15). {@code X-Forwarded-For} is never used. The
 * proxy's {@code X-Real-IP} is believed only when the TCP peer is one of the configured trusted proxies, and only if it
 * is a plain IP literal (it ends up in logs and the audit table, so it must not carry anything else).
 */
public final class ClientIp {

    private static final Pattern IP_LITERAL = Pattern.compile("^[0-9A-Fa-f:.]{2,45}$");

    private ClientIp() {
    }

    public static String resolve(HttpServletRequest request, Collection<String> trustedProxies) {
        String peer = request.getRemoteAddr();
        if (peer != null && trustedProxies.contains(peer)) {
            String real = request.getHeader("X-Real-IP");
            if (real != null && IP_LITERAL.matcher(real.trim()).matches()) {
                return real.trim();
            }
        }
        return peer;
    }
}
