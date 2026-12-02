package com.guardianservices.payments.common.telemetry;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RedactorTest {

    private static final String JWT =
            "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSIsInByb2R1Y3QiOiJwYXltZW50cyJ9.c2lnbmF0dXJlLXZhbHVl";

    @Test
    void masksBearerToken() {
        String out = Redactor.redact("Authorization: Bearer " + JWT);
        assertThat(out).doesNotContain(JWT).contains("Bearer ***");
    }

    @Test
    void masksBareJwtAnywhere() {
        assertThat(Redactor.redact("token was " + JWT + " ok")).doesNotContain(JWT);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "password=hunter2", "password: hunter2", "\"password\":\"hunter2\"", "client_secret=hunter2",
            "apiKey=hunter2", "api-key: hunter2", "access_token=hunter2", "SECRET_VALUE=hunter2",
            "'passwd': 'hunter2'", "db.password=hunter2&x=1"})
    void masksSensitiveKeyValues(String line) {
        assertThat(Redactor.redact(line)).doesNotContain("hunter2");
    }

    @Test
    void masksAccountNumbersBeyondLastFour() {
        assertThat(Redactor.redact("debit ACC-123456781001 now")).contains("ACC-********1001")
                .doesNotContain("12345678");
    }

    @Test
    void shortAccountIdsKeepOnlyLastFour() {
        assertThat(Redactor.redact("ACC-1001")).isEqualTo("ACC-1001");
        assertThat(Redactor.redact("ACC-991001")).isEqualTo("ACC-**1001");
    }

    @Test
    void masksLongDigitRuns() {
        assertThat(Redactor.redact("card 4111111111111111 used")).contains("************1111")
                .doesNotContain("4111111111111111");
    }

    @Test
    void leavesOrdinaryTextAlone() {
        String line = "Transfer 018f-aaaa accepted for correlation abc-123";
        assertThat(Redactor.redact(line)).isEqualTo(line);
    }

    @Test
    void nullAndEmptySafe() {
        assertThat(Redactor.redact(null)).isNull();
        assertThat(Redactor.redact("")).isEmpty();
    }

    @Test
    void multipleSecretsInOneLine() {
        String out = Redactor.redact("login password=abc123 token=zzz999 user=bob");
        assertThat(out).doesNotContain("abc123").doesNotContain("zzz999").contains("user=bob");
    }
}
