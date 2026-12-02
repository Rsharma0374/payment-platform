package com.guardianservices.payments.common.testing;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.CompositeArchRule;
import java.util.List;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.RestController;

/**
 * Architecture rules shared by every module's ArchUnit test (ARCHITECTURE.md section 16).
 * Lives in {@code common} so the rules are defined once; each service executes them against itself.
 */
public final class ArchitectureRules {

    public static final String ROOT = "com.guardianservices.payments";
    public static final List<String> SERVICES = List.of("api", "orchestrator", "ledger", "fraud", "recon");

    private ArchitectureRules() {
    }

    /** No cross-service package imports. */
    public static ArchRule noOtherServicePackages(String ownService) {
        String[] others = SERVICES.stream().filter(s -> !s.equals(ownService))
                .map(s -> ROOT + "." + s + "..").toArray(String[]::new);
        return noClasses().that().resideInAPackage(ROOT + "." + ownService + "..")
                .should().dependOnClassesThat().resideInAnyPackage(others)
                .allowEmptyShould(true)
                .because("services communicate over Kafka only; no shared code except common");
    }

    /** {@code double}/{@code float} (primitive or boxed) are banned in money-handling packages. */
    public static ArchRule noFloatingPointInMoneyPackages() {
        String[] pkgs = {"..money..", "..journal..", "..account..", "..hold..", "..transfer..", "..saga.."};
        ArchRule primitiveFields = fields().that().areDeclaredInClassesThat().resideInAnyPackage(pkgs)
                .should().notHaveRawType(double.class).andShould().notHaveRawType(float.class)
                .andShould().notHaveRawType(Double.class).andShould().notHaveRawType(Float.class)
                .allowEmptyShould(true);
        ArchRule returnTypes = methods().that().areDeclaredInClassesThat().resideInAnyPackage(pkgs)
                .should().notHaveRawReturnType(double.class).andShould().notHaveRawReturnType(float.class)
                .andShould().notHaveRawReturnType(Double.class).andShould().notHaveRawReturnType(Float.class)
                .allowEmptyShould(true);
        return CompositeArchRule.of(primitiveFields).and(returnTypes)
                .as("money packages must not use double/float (money is long minor units + ISO 4217 currency)");
    }

    public static ArchRule noTransactionalOnControllers() {
        return noClasses().that().areAnnotatedWith(RestController.class)
                .should().beAnnotatedWith(Transactional.class)
                .allowEmptyShould(true);
    }

    public static ArchRule noTransactionalOnControllerMethods() {
        return methods().that().areDeclaredInClassesThat().areAnnotatedWith(RestController.class)
                .should().notBeAnnotatedWith(Transactional.class)
                .allowEmptyShould(true);
    }

    /** Controllers never touch repositories directly; services own data access. */
    public static ArchRule repositoriesOnlyCalledFromServices() {
        return noClasses().that().resideInAPackage("..controller..")
                .should().dependOnClassesThat().resideInAPackage("..repository..")
                .allowEmptyShould(true);
    }

    /** Entities are never returned from controllers. */
    public static ArchRule controllersDoNotUseEntities() {
        return noClasses().that().resideInAPackage("..controller..")
                .should().dependOnClassesThat().areAnnotatedWith("jakarta.persistence.Entity")
                .allowEmptyShould(true);
    }
}
