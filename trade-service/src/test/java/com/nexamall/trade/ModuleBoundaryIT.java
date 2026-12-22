package com.nexamall.trade;

import java.nio.file.Path;
import java.util.Set;

import com.nexamall.inventory.TestOnlyImplementation;
import com.nexamall.inventory.v1.ReservationKey;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModuleBoundaryIT {
    private static final String PREFIX = "com.nexamall.";
    private static final String STOCK = PREFIX + "inventory.v1";
    private static final String PAYMENT = PREFIX + "payment.v1";

    private static ArchRule boundary(String own, String... contracts) {
        var allowed = Set.of(contracts);
        return classes().should().resideInAPackage(own)
                .andShould().onlyDependOnClassesThat(DescribedPredicate.describe(
                        "external dependencies, " + own + " or " + allowed, (JavaClass type) -> {
                            String name = type.getPackageName();
                            return !name.startsWith(PREFIX) || name.equals(own) || allowed.contains(name);
                        }));
    }

    @Test
    void inspectAllSixProductionOutputsBeforeBootRepackagingLayout() {
        var root = Path.of(System.getProperty("trade.jar")).toAbsolutePath().getParent().getParent().getParent();
        String telemetry = PREFIX + "telemetry";
        check(root, "telemetry", telemetry);
        check(root, "inventory-service", PREFIX + "inventory", STOCK, telemetry);
        check(root, "trade-service", PREFIX + "trade", STOCK, PAYMENT, telemetry, PREFIX + "identity.v1", PREFIX + "access");
        check(root, "access-contract", PREFIX + "access");
        check(root, "identity-contract", PREFIX + "identity.v1");
        check(root, "payment-service", PREFIX + "payment", PAYMENT, telemetry);
        check(root, "channel-service", PREFIX + "channel", PAYMENT, telemetry);
        check(root, "inventory-contract", STOCK);
        check(root, "payment-contract", PAYMENT);
    }

    private static void check(Path root, String module, String own, String... contracts) {
        var output = new ClassFileImporter().importPath(root.resolve(module).resolve("target/classes"));
        assertThat(output).as(module).isNotEmpty();
        boundary(own, contracts).check(output);
    }

    static class Legal {
        ReservationKey contract;
    }

    static class Illegal {
        TestOnlyImplementation implementation;
    }

    @Test
    void tradeMayUseInventoryContractButNotImplementation() {
        var rule = boundary(PREFIX + "trade", STOCK, PAYMENT);
        rule.check(new ClassFileImporter().importClasses(Legal.class));
        var invalid = new ClassFileImporter().importClasses(Illegal.class);
        assertThatThrownBy(() -> rule.check(invalid)).isInstanceOf(AssertionError.class)
                .hasMessageContaining(TestOnlyImplementation.class.getName());
    }
}
