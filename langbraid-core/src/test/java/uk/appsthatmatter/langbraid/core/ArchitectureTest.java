// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Keeps the packages easy to navigate and the public API free of implementation details. */
class ArchitectureTest {

    private static final String CORE = "uk.appsthatmatter.langbraid.core";
    private static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(CORE);

    @Test
    void packagesHaveNoCycles() {
        slices().matching(CORE + ".(**)").should().beFreeOfCycles().check(CLASSES);
    }

    @Test
    void publicSignaturesDoNotExposeJsonLibraryOrInternalTypes() {
        List<String> exposed = new ArrayList<>();
        for (JavaClass type : CLASSES) {
            if (!isPublicApi(type)) {
                continue;
            }
            for (JavaCodeUnit member : type.getCodeUnits()) {
                if (!member.getModifiers().contains(JavaModifier.PUBLIC)) {
                    continue;
                }
                List<JavaClass> signature = new ArrayList<>(member.getRawParameterTypes());
                signature.add(member.getRawReturnType());
                signature.stream().filter(ArchitectureTest::isHidden)
                        .forEach(hidden -> exposed.add(member.getFullName() + " uses " + hidden));
            }
        }
        assertEquals(List.of(), exposed);
    }

    @Test
    void onlyTheEngineAndAgentsKnowHowRunsWork() {
        noClasses().that().resideOutsideOfPackages(CORE + ".agent", CORE + ".internal.engine")
                .should().dependOnClassesThat().resideInAPackage(CORE + ".internal.engine")
                .check(CLASSES);
    }

    private static boolean isPublicApi(JavaClass type) {
        return type.getModifiers().contains(JavaModifier.PUBLIC)
                && !type.getPackageName().contains(".internal");
    }

    private static boolean isHidden(JavaClass type) {
        return type.getPackageName().startsWith("com.fasterxml")
                || type.getPackageName().startsWith(CORE + ".internal");
    }
}
