package com.pointregister;

import com.pointregister.factory.CrudService;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Module boundaries (carry-over item 12), as CLAUDE.md states them: business modules split into {@code api},
 * {@code application} and {@code domain}; modules call each other through application services only, never writing
 * another module's entities directly; the shared foundations stand on their own. No Spring context: plain bytecode.
 * <p>
 * Known gaps, which bytecode rules cannot see: writes by reflection ({@code JavaUtils.copyNonNull} into a foreign
 * entity), {@code CrudService.save} of another module's entity, and native SQL on another module's table. Cycles
 * between whole modules are not checked: identity and access call each other's services by design (sign-up creates
 * the Owner; accepting an invitation signs in).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ModuleBoundaryTest {
    static final String ROOT = "com.pointregister";
    /** The business modules; each owns the entities in its {@code domain} package. */
    static final List<String> MODULES = List.of("identity", "organisation", "access", "reference", "catalogue", "location", "asset", "media", "label", "view", "approval", "movement", "stocktake", "transfer", "maintenance", "finance", "search", "inventory", "report", "audit", "notification", "sync", "geo", "inspection", "booking", "site", "biological", "fleet", "realestate", "healthcare", "manufacturing", "mining", "banking", "publicsector", "land", "religious", "agriculture", "telecom", "hospitality", "energy", "retail", "rental", "ngo", "education", "business", "construction", "billing", "apikey", "privacy");
    /** Shared foundations carried over from Bluekios: they know nothing of the business modules. */
    static final String[] FOUNDATIONS = {ROOT + ".exception..", ROOT + ".factory..", ROOT + ".records..", ROOT + ".entities..",
            ROOT + ".utils.."};

    JavaClasses classes;

    @BeforeAll
    void importClasses() {
        classes = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages(ROOT);
    }

    @Test
    void domainIsTheInnermostLayer() {
        noClasses().that().resideInAPackage("..domain..")
                .should().dependOnClassesThat().resideInAnyPackage("..application..", "..api..")
                .because("entities must not know the services or the HTTP layer")
                .check(classes);
    }

    @Test
    void onlyTheHttpLayerKnowsControllers() {
        noClasses().that().resideOutsideOfPackage("..api..")
                .should().dependOnClassesThat().areAnnotatedWith(RestController.class)
                .because("services are called by controllers, never the other way round")
                .check(classes);
    }

    @Test
    void controllersGoThroughServices() {
        noClasses().that().areAnnotatedWith(RestController.class)
                .should().dependOnClassesThat().areAssignableTo(EntityManager.class)
                .orShould().dependOnClassesThat().areAssignableTo(CrudService.class)
                .because("data access (and its transaction, which sets the tenant) belongs to the application services")
                .check(classes);
    }

    @Test
    void foundationsDoNotDependOnBusinessModules() {
        noClasses().that().resideInAnyPackage(FOUNDATIONS)
                .should().dependOnClassesThat().resideInAnyPackage(modulePackages(null))
                .because("the shared foundations are reused across projects")
                .check(classes);
    }

    @Test
    void noModuleWritesAnotherModulesEntities() {
        // every module's violations in one report; any code outside the module counts (platform, storage, config...)
        List<String> violations = new java.util.ArrayList<>();
        for (String module : MODULES) {
            String domain = ROOT + "." + module + ".domain";
            String because = "modules call each other through application services, never another module's entities directly for writes";
            for (ArchRule rule : List.of(
                    noClasses().that().resideOutsideOfPackage(ROOT + "." + module + "..").should().callMethodWhere(setterOn(domain)),
                    noClasses().that().resideOutsideOfPackage(ROOT + "." + module + "..").should().callConstructorWhere(
                            DescribedPredicate.describe("a constructor of an entity in " + domain,
                                    call -> inPackage(call.getTargetOwner().getPackageName(), domain))),
                    noClasses().that().resideOutsideOfPackage(ROOT + "." + module + "..").should().setFieldWhere(
                            DescribedPredicate.describe("a field of an entity in " + domain,
                                    access -> inPackage(access.getTargetOwner().getPackageName(), domain))))) {
                violations.addAll(rule.because(because).allowEmptyShould(true).evaluate(classes).getFailureReport().getDetails());
            }
        }
        org.assertj.core.api.Assertions.assertThat(violations)
                .as("writes to another module's entities (call that module's application service instead)")
                .isEmpty();
    }

    @Test
    void domainsDoNotDependOnEachOther() {
        com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices()
                .matching(ROOT + ".(*).domain..")
                .should().notDependOnEachOther()
                .because("each module's entities stand alone; modules meet in their application services")
                .check(classes);
    }

    @Test
    void theWriteRuleSeesSetterCalls() {
        // a canary: if the setter predicate stopped matching (a rename), the rule above would pass silently
        long ownWrites = classes.stream()
                .filter(c -> c.getPackageName().startsWith(ROOT + ".identity"))
                .flatMap(c -> c.getMethodCallsFromSelf().stream())
                .filter(setterOn(ROOT + ".identity.domain"))
                .count();
        org.assertj.core.api.Assertions.assertThat(ownWrites).isPositive();
    }

    // ---- helpers

    /** A setter call (set...) on an entity in {@code domainPackage} or below. */
    private static DescribedPredicate<JavaMethodCall> setterOn(String domainPackage) {
        return DescribedPredicate.describe("a setter of an entity in " + domainPackage, call ->
                inPackage(call.getTargetOwner().getPackageName(), domainPackage) && call.getName().startsWith("set"));
    }

    private static boolean inPackage(String pkg, String root) {
        return pkg.equals(root) || pkg.startsWith(root + ".");
    }

    /** {@code root.<module>..} (or {@code root.<module>.<layer>..}) for every business module. */
    private static String[] modulePackages(String layer) {
        return MODULES.stream().map(m -> ROOT + "." + m + (layer == null ? "" : "." + layer) + "..").toArray(String[]::new);
    }

}
