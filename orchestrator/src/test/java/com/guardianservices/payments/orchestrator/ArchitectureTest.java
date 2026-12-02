package com.guardianservices.payments.orchestrator;

import com.guardianservices.payments.common.testing.ArchitectureRules;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = ArchitectureRules.ROOT, importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule NO_CROSS_SERVICE_IMPORTS = ArchitectureRules.noOtherServicePackages("orchestrator");

    @ArchTest
    static final ArchRule NO_FLOATING_POINT_MONEY = ArchitectureRules.noFloatingPointInMoneyPackages();

    @ArchTest
    static final ArchRule NO_TRANSACTIONAL_ON_CONTROLLERS = ArchitectureRules.noTransactionalOnControllers();

    @ArchTest
    static final ArchRule NO_TRANSACTIONAL_ON_CONTROLLER_METHODS = ArchitectureRules.noTransactionalOnControllerMethods();

    @ArchTest
    static final ArchRule CONTROLLERS_DO_NOT_CALL_REPOSITORIES = ArchitectureRules.repositoriesOnlyCalledFromServices();

    @ArchTest
    static final ArchRule CONTROLLERS_DO_NOT_USE_ENTITIES = ArchitectureRules.controllersDoNotUseEntities();
}
