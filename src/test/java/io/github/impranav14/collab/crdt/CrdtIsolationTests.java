package io.github.impranav14.collab.crdt;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

/**
 * The CRDT engine must work with no Spring, database, Redis or network (D-004, D-025). This test
 * enforces that on the compiled classes, so it sees real dependencies (field types, method calls,
 * annotations), not import lines. An unused import is not a dependency: javac drops it.
 */
class CrdtIsolationTests {

	private static final String CRDT = "io.github.impranav14.collab.crdt";

	@Test
	void crdtPackageDependsOnlyOnTheJdk() {
		JavaClasses production = new ClassFileImporter()
			.withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
			.importPackages(CRDT);

		// If no class matched (a renamed package, say), ArchUnit fails the rule instead of passing
		// it vacuously (its failOnEmptyShould default).
		classes().that().resideInAPackage(CRDT + "..")
			.should().onlyDependOnClassesThat().resideInAnyPackage(CRDT + "..", "java..")
			.check(production);
	}
}
