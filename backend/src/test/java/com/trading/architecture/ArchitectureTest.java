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

    /** 2A.2 단일 외부 경계: 브로커 주문 전송은 Execution Gateway만 할 수 있다. */
    @Test
    void onlyGatewaySubmitsOrders() {
        noClasses().that().doNotHaveFullyQualifiedName("com.trading.executiongateway.ExecutionGateway")
                .should().callMethod(com.trading.executiongateway.BrokerClient.class, "submit",
                        com.trading.executiongateway.BrokerClient.SubmitRequest.class)
                .check(CLASSES);
        noClasses().that().resideOutsideOfPackage("com.trading.executiongateway..")
                .should().dependOnClassesThat().areAssignableTo(com.trading.executiongateway.PaperBroker.class)
                .check(CLASSES);
    }

    /** ADR 0001 #2: DB 접근은 MyBatis 매퍼로 통일한다 (SQL은 매퍼에만 있다). */
    @Test
    void databaseAccessGoesThroughMyBatisMappers() {
        noClasses().should().dependOnClassesThat().resideInAnyPackage("org.springframework.jdbc.core..")
                .check(CLASSES);
    }

    /**
     * ADR 0001 #26: JPA는 단순 CRUD 영역에만 쓴다. 시점 데이터·백테스트·주문 집행 테이블은 MyBatis만 쓴다
     * (같은 행을 두 방식이 함께 쓰면 영속성 컨텍스트가 잠금 뒤 옛 값을 보여 줄 수 있다).
     */
    @Test
    void coreTradingTablesStayOnMyBatis() {
        noClasses().that().resideInAnyPackage("com.trading.marketdata..", "com.trading.backtest..",
                        "com.trading.execution..", "com.trading.executiongateway..", "com.trading.operations..",
                        "com.trading.strategy..",
                        "com.trading.risk..", "com.trading.analysis..")
                .should().dependOnClassesThat().resideInAnyPackage("jakarta.persistence..", "org.springframework.data.jpa..",
                        "org.hibernate..")
                .check(CLASSES);
    }
}
