package com.guardianservices.payments.common.telemetry;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Log redaction (SECURITY.md A7): tokens, account numbers beyond the last 4 digits and
 * anything keyed secret/password/token/key.
 */
public final class Redactor {

    public static final String MASK = "***";

    private static final Pattern BEARER = Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern JWT = Pattern.compile("\\beyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]*");
    private static final Pattern SENSITIVE_KV = Pattern.compile(
            "(?i)([\"']?[A-Za-z0-9_.-]*(?:secret|password|passwd|token|key)[A-Za-z0-9_.-]*[\"']?\\s*[:=]\\s*)"
                    + "(\"[^\"]*\"|'[^']*'|[^\\s,;&}\\]\"']+)");
    private static final Pattern ACCOUNT = Pattern.compile("\\b(ACC-)(\\d{1,8})(\\d{4})\\b");
    private static final Pattern LONG_DIGITS = Pattern.compile("\\b(\\d{8,19})(\\d{4})\\b");

    private Redactor() {
    }

    public static String redact(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        String out = BEARER.matcher(input).replaceAll("Bearer " + MASK);
        out = JWT.matcher(out).replaceAll(MASK);
        out = replaceSensitive(out);
        out = ACCOUNT.matcher(out).replaceAll(m -> m.group(1) + "*".repeat(m.group(2).length()) + m.group(3));
        out = LONG_DIGITS.matcher(out).replaceAll(m -> "*".repeat(m.group(1).length()) + m.group(2));
        return out;
    }

    private static String replaceSensitive(String in) {
        Matcher m = SENSITIVE_KV.matcher(in);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String value = m.group(2);
            String quote = value.startsWith("\"") ? "\"" : value.startsWith("'") ? "'" : "";
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + quote + MASK + quote));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
