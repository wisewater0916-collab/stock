package com.trading.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/** 설계서 1.2·15장 경계: 결정 로직은 순수 코드이며 현재 시각·DB·웹에 의존하지 않는다. */
class ArchitectureTest {
    static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("com.trading");

    static final String[] DECISION_PACKAGES = {
            "com.trading.strategy..", "com.trading.risk..", "com.trading.analysis.."};

    @Test
    void decisionLogicIsFrameworkFree() {
        noClasses().that().resideInAnyPackage(DECISION_PACKAGES)
                .should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "org.apache.ibatis..",
                        "java.sql..", "com.trading.api..", "..persistence..")
                .check(CLASSES);
    }

    @Test
    void backtestEngineDoesNotTouchPersistence() {
        noClasses().that().resideInAPackage("com.trading.backtest")
                .should().dependOnClassesThat().resideInAnyPackage("..persistence..", "org.springframework..")
                .check(CLASSES);
    }

    @Test
    void decisionLogicDoesNotReadWallClock() {
        noClasses().that().resideInAnyPackage("com.trading.strategy..", "com.trading.risk..", "com.trading.analysis..",
                        "com.trading.backtest", "com.trading.marketdata")
                .should().callMethod(java.time.Instant.class, "now")
                .orShould().callMethod(System.class, "currentTimeMillis")
                .orShould().callMethod(java.time.LocalDate.class, "now")
                .check(CLASSES);
    }
}
