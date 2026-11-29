package io.github.luc1ferxx.foodbank;


import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.github.luc1ferxx.foodbank.repository.OrderRepository;
import io.github.luc1ferxx.foodbank.service.OrderService;
import org.junit.jupiter.api.Test;
import org.springframework.data.relational.core.mapping.Table;
import org.springframework.data.repository.Repository;
import org.springframework.stereotype.Component;


import static com.tngtech.archunit.base.DescribedPredicate.alwaysTrue;
import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackage;
import static com.tngtech.archunit.core.domain.properties.CanBeAnnotated.Predicates.annotatedWith;
import static com.tngtech.archunit.core.domain.properties.CanBeAnnotated.Predicates.metaAnnotatedWith;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;


/**
 * The module boundaries AGENTS.md states, checked on the compiled main classes (the test classes are not imported).
 * Each rule quotes the sentence it enforces. ArchUnit reads bytecode: an unused import is no dependency, and neither
 * is a compile-time constant, which javac copies into the class that reads it.
 */
class ArchitectureTests {

    private static final String BASE = "io.github.luc1ferxx.foodbank";

    private static final JavaClasses MAIN_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(BASE);

    private static final DescribedPredicate<JavaClass> REPOSITORIES =
            assignableTo(Repository.class).as("are Spring Data repositories");

    /**
     * How code reaches a table here: its Spring Data repository and its mapped entity.
     */
    private static final DescribedPredicate<JavaClass> TABLES =
            REPOSITORIES.or(annotatedWith(Table.class)).as("are repositories or entities (@Table)");

    private static final DescribedPredicate<JavaClass> IO = REPOSITORIES
            .or(resideInAnyPackage(
                    "java.sql..", "javax.sql..", "org.springframework.jdbc..", "org.springframework.transaction.."
            ))
            .or(metaAnnotatedWith(Component.class))
            .as("are repositories, JDBC, transactions or Spring beans (@Component, @Service, ...)");


    /**
     * AGENTS.md: "Package `service` (and `model`) must not import `aftersales`. The order module owns the interfaces
     * and `aftersales` implements them".
     */
    @Test
    void serviceAndModel_shouldNotDependOnAfterSales() {
        noClasses().that().resideInAnyPackage(BASE + ".service..", BASE + ".model..")
                .should().dependOnClassesThat().resideInAPackage(BASE + ".aftersales..")
                .check(MAIN_CLASSES);
    }


    /**
     * AGENTS.md: "The merchant module reads cases only from its projection `merchant_after_sales_cases` and answers
     * only through `decideAfterSalesCase`."
     */
    @Test
    void merchantModule_shouldNotDependOnAfterSales() {
        noClasses().that().resideInAPackage(BASE + ".fulfilment.merchant..")
                .should().dependOnClassesThat().resideInAPackage(BASE + ".aftersales..")
                .check(MAIN_CLASSES);
    }


    /**
     * AGENTS.md: "The timeout module must not read merchant tables."
     */
    @Test
    void timeoutModule_shouldNotDependOnTheMerchantModule() {
        noClasses().that().resideInAPackage(BASE + ".fulfilment.timeout..")
                .should().dependOnClassesThat().resideInAPackage(BASE + ".fulfilment.merchant..")
                .check(MAIN_CLASSES);
    }


    /**
     * AGENTS.md: "Modules talk through events, plus one synchronous seam, `OrderLifecycleCommands` (implemented by
     * `OrderService`); never read or write another module's tables." Only another module's repositories and entities
     * count here; the seam is the next rule's.
     */
    @Test
    void fulfilmentModules_shouldNotUseEachOthersRepositoriesOrEntities() {
        slices().matching(BASE + ".fulfilment.(*)..")
                .should().notDependOnEachOther()
                .ignoreDependency(alwaysTrue(), not(TABLES))
                .check(MAIN_CLASSES);
    }


    /**
     * AGENTS.md: "Modules talk through events, plus one synchronous seam, `OrderLifecycleCommands` (implemented by
     * `OrderService`)": the fulfilment modules call the interface, never its implementation or the orders table.
     */
    @Test
    void fulfilmentModules_shouldChangeOrdersOnlyThroughOrderLifecycleCommands() {
        noClasses().that().resideInAPackage(BASE + ".fulfilment..")
                .should().dependOnClassesThat().belongToAnyOf(OrderService.class, OrderRepository.class)
                .check(MAIN_CLASSES);
    }


    /**
     * AGENTS.md: "The push package reads no order-domain or module table; recipients come from the writers, and the
     * stream resolves its own at connect through `MerchantAccountService`/`RiderService`."
     */
    @Test
    void push_shouldUseNoRepositoryOutsidePush() {
        noClasses().that().resideInAPackage(BASE + ".push..")
                .should().dependOnClassesThat(REPOSITORIES.and(resideOutsideOfPackage(BASE + ".push..")))
                .check(MAIN_CLASSES);
    }


    /**
     * AGENTS.md: "`decide(current, trigger, actor, context)` is pure (no IO; order: actor, alreadyDoneWhen,
     * from-state, guards)." The guards are declared with each machine, so the declarations (the classes named
     * {@code *StateMachine}) are held to it too.
     */
    @Test
    void stateMachines_shouldDoNoIo() {
        noClasses().that().resideInAPackage(BASE + ".statemachine..").or().haveSimpleNameEndingWith("StateMachine")
                .should().dependOnClassesThat(IO)
                .check(MAIN_CLASSES);
    }
}
