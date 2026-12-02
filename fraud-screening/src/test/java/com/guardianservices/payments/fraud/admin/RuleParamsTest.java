package com.guardianservices.payments.fraud.admin;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.errors.PaymentsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RuleParamsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static void validate(String type, String json) throws Exception {
        RuleParams.validate(type, JSON.readTree(json));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "VELOCITY_COUNT|{\"maxCount\":5}", "VELOCITY_COUNT|{\"maxCount\":10000}",
            "VELOCITY_AMOUNT|{\"maxAmountMinor\":50000000}", "SINGLE_AMOUNT|{\"thresholdMinor\":1}",
            "NEW_BENEFICIARY_HIGH_VALUE|{\"thresholdMinor\":10000000}", "SANCTIONS|{\"threshold\":0.92}",
            "SANCTIONS|{\"threshold\":0.5}", "SANCTIONS|{\"threshold\":1}"})
    void validParametersAreAccepted(String type, String json) {
        assertThatCode(() -> validate(type, json)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "VELOCITY_COUNT|{}", "VELOCITY_COUNT|{\"maxCount\":0}", "VELOCITY_COUNT|{\"maxCount\":10001}",
            "VELOCITY_COUNT|{\"maxCount\":5.5}", "VELOCITY_COUNT|{\"maxCount\":\"5\"}",
            "VELOCITY_COUNT|{\"maxCount\":5,\"extra\":1}", "VELOCITY_AMOUNT|{\"maxAmountMinor\":-1}",
            "VELOCITY_AMOUNT|{\"maxAmountMinor\":1.5}", "SINGLE_AMOUNT|{\"thresholdMinor\":0}",
            "SINGLE_AMOUNT|{\"threshold\":5}", "NEW_BENEFICIARY_HIGH_VALUE|{\"thresholdMinor\":null}",
            "SANCTIONS|{\"threshold\":0.49}", "SANCTIONS|{\"threshold\":1.01}", "SANCTIONS|{\"threshold\":\"high\"}",
            "SANCTIONS|[]", "SANCTIONS|5"})
    void invalidParametersAreRejected(String type, String json) {
        assertThatThrownBy(() -> validate(type, json)).isInstanceOf(PaymentsException.class);
    }

    @Test
    void unknownRuleTypesAndNullParamsAreRejected() {
        assertThatThrownBy(() -> validate("NOPE", "{}")).isInstanceOf(PaymentsException.class);
        assertThatThrownBy(() -> RuleParams.validate("SANCTIONS", null)).isInstanceOf(PaymentsException.class);
        org.assertj.core.api.Assertions.assertThat(RuleParams.isKnown("SANCTIONS")).isTrue();
        org.assertj.core.api.Assertions.assertThat(RuleParams.isKnown("NOPE")).isFalse();
    }
}
