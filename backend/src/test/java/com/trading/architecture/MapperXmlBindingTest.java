package com.trading.architecture;

import com.trading.backtest.persistence.BacktestMapper;
import com.trading.execution.persistence.ExecutionMapper;
import com.trading.marketdata.persistence.MarketDataMapper;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/** SQL은 XML 매퍼에만 둔다: 인터페이스 메서드와 XML statement id가 1:1로 맞아야 한다. */
class MapperXmlBindingTest {

    @Test
    void everyMapperMethodHasXmlStatementAndViceVersa() throws Exception {
        check(MarketDataMapper.class, "mapper/marketdata/MarketDataMapper.xml");
        check(BacktestMapper.class, "mapper/backtest/BacktestMapper.xml");
        check(ExecutionMapper.class, "mapper/execution/ExecutionMapper.xml");
        check(com.trading.operations.persistence.OpsMapper.class, "mapper/operations/OpsMapper.xml");
        check(com.trading.security.persistence.AuditMapper.class, "mapper/security/AuditMapper.xml");
        check(com.trading.support.TestQueryMapper.class, "mapper/test/TestQueryMapper.xml");
    }

    @Test
    void noAnnotationSql() {
        noClasses().should().dependOnClassesThat().haveFullyQualifiedName("org.apache.ibatis.annotations.Select")
                .orShould().dependOnClassesThat().haveFullyQualifiedName("org.apache.ibatis.annotations.Insert")
                .orShould().dependOnClassesThat().haveFullyQualifiedName("org.apache.ibatis.annotations.Update")
                .orShould().dependOnClassesThat().haveFullyQualifiedName("org.apache.ibatis.annotations.Delete")
                .check(ArchitectureTest.CLASSES);
    }

    /** 시험 코드도 SQL을 문자열로 직접 실행하지 않는다 (Spring JDBC 금지). */
    @Test
    void testsDoNotUseSpringJdbc() {
        noClasses().should().dependOnClassesThat().resideInAnyPackage("org.springframework.jdbc.core..")
                .check(new com.tngtech.archunit.core.importer.ClassFileImporter()
                        .withImportOption(com.tngtech.archunit.core.importer.ImportOption.Predefined.ONLY_INCLUDE_TESTS)
                        .importPackages("com.trading"));
    }

    private static void check(Class<?> mapper, String resource) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setValidating(false);
        f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        Element root;
        try (InputStream in = mapper.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as(resource).isNotNull();
            root = f.newDocumentBuilder().parse(in).getDocumentElement();
        }
        assertThat(root.getAttribute("namespace")).isEqualTo(mapper.getName());
        Set<String> ids = new TreeSet<>();
        for (String tag : new String[]{"select", "insert", "update", "delete"}) {
            NodeList nodes = root.getElementsByTagName(tag);
            for (int i = 0; i < nodes.getLength(); i++) {
                assertThat(ids.add(((Element) nodes.item(i)).getAttribute("id"))).as("duplicate id").isTrue();
            }
        }
        Set<String> methods = new TreeSet<>();
        Arrays.stream(mapper.getDeclaredMethods()).filter(m -> !m.isDefault() && !m.isSynthetic())
                .map(Method::getName).forEach(methods::add);
        assertThat(ids).as(resource).isEqualTo(new HashSet<>(methods));
    }
}
