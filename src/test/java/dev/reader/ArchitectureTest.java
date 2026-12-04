package dev.reader;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;
import org.junit.jupiter.api.Test;

class ArchitectureTest {
	@Test
	void validationAndHttpSecurityDoNotDependOnPersistence() {
		var classes = new ClassFileImporter().importPackages("dev.reader");
		ArchRuleDefinition.noClasses().that().haveSimpleName("NoteRequestValidation")
				.should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "jakarta.servlet..", "java.sql..", "javax.sql..")
				.check(classes);
		ArchRuleDefinition.classes().that().haveSimpleName("NoteRequestValidation")
				.should().onlyDependOnClassesThat().resideInAnyPackage("java..", "tools.jackson..")
				.check(classes);
		ArchRuleDefinition.noClasses().that().haveSimpleName("LocalSecurityConfiguration").or().haveSimpleName("ApiProblemAdvice")
				.should().dependOnClassesThat().resideInAnyPackage("org.springframework.jdbc..", "java.sql..", "javax.sql..")
				.check(classes);
	}
}
