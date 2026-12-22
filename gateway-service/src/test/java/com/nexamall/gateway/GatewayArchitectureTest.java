package com.nexamall.gateway;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

class GatewayArchitectureTest {
    @Test
    void gatewayHasNoPersistenceOrServiceImplementationDependencies() {
        var output=new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.nexamall.gateway");
        noClasses().should().dependOnClassesThat().resideInAnyPackage(
                "java.sql..","javax.sql..","org.springframework.jdbc..","org.postgresql..","io.r2dbc..",
                "com.nexamall.identity..","com.nexamall.trade..","com.nexamall.inventory..",
                "com.nexamall.merchant..","com.nexamall.payment..","com.nexamall.channel..").check(output);
    }
}
