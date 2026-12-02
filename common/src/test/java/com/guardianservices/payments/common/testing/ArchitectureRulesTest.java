package com.guardianservices.payments.common.testing;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

/** Proves the shared rules actually fail on violations (PROMPT.md rule 1 and Money rule). */
class ArchitectureRulesTest {

    private static final JavaClasses FIXTURES = new ClassFileImporter().importPackages(
            "com.guardianservices.payments.api.fixture",
            "com.guardianservices.payments.ledger");

    @Test
    void crossServiceImportIsRejected() {
        assertThatThrownBy(() -> ArchitectureRules.noOtherServicePackages("ledger").check(FIXTURES))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("CrossImport");
    }

    @Test
    void ownServiceImportsAreAccepted() {
        assertThatCode(() -> ArchitectureRules.noOtherServicePackages("api").check(FIXTURES))
                .doesNotThrowAnyException();
    }

    @Test
    void floatingPointInMoneyPackageIsRejected() {
        assertThatThrownBy(() -> ArchitectureRules.noFloatingPointInMoneyPackages().check(FIXTURES))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("FloatMoney");
    }
}
