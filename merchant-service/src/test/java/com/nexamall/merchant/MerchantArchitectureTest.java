package com.nexamall.merchant;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

class MerchantArchitectureTest {
    @Test
    void independentDomainUsesOnlyPublicContracts() {
        var output = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.nexamall.merchant");
        noClasses().should().dependOnClassesThat().resideInAnyPackage(
                "com.nexamall.identity", "com.nexamall.trade..", "com.nexamall.inventory..",
                "com.nexamall.payment..", "com.nexamall.gateway..", "com.nexamall.channel..").check(output);
    }
}
