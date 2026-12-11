package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.w3c.dom.Document;

/** Confere as versões e as regras de build declaradas no pom pai e no Maven Wrapper. */
class ParentPomTest {

  private static Path root;
  private static Document pom;
  private static XPath xpath;

  @BeforeAll
  static void readParentPom() throws Exception {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    root = module.toAbsolutePath().getParent();
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    pom = factory.newDocumentBuilder().parse(root.resolve("pom.xml").toFile());
    xpath = XPathFactory.newInstance().newXPath();
  }

  private static String text(String expression) throws Exception {
    return xpath.evaluate(expression, pom).strip();
  }

  private static String property(String name) throws Exception {
    return text(
        "/*[local-name()='project']/*[local-name()='properties']/*[local-name()='" + name + "']");
  }

  @ParameterizedTest(name = "{0} = {1}")
  @CsvSource({
    "java.version, 25",
    "maven.version, 3.9.16",
    "spring-boot.version, 4.2.0",
    "dss.version, 6.5.1",
    "pdfbox.version, 3.0.8",
    "flyway.version, 12.11.0",
    "testcontainers.version, 2.0.5",
    "archunit.version, 1.5.1",
    "jacoco.version, 0.8.16",
    "bouncycastle.version, 1.87",
    "bucket4j.version, 8.23.0",
    "spotless.version, 3.12.0",
    "google-java-format.version, 2.0.0",
    "license-maven-plugin.version, 2.10.1",
    "cyclonedx-maven-plugin.version, 2.9.3",
  })
  void declaresStackVersion(String name, String expected) throws Exception {
    assertThat(property(name)).isEqualTo(expected);
  }

  @Test
  void importsSpringBootAndDssBoms() throws Exception {
    String imports =
        "/*[local-name()='project']/*[local-name()='dependencyManagement']"
            + "/*[local-name()='dependencies']/*[local-name()='dependency']"
            + "[*[local-name()='scope']='import']";

    assertThat(
            text(
                imports
                    + "[*[local-name()='artifactId']='spring-boot-dependencies']"
                    + "/*[local-name()='version']"))
        .isEqualTo("${spring-boot.version}");
    assertThat(text(imports + "[*[local-name()='artifactId']='dss-bom']/*[local-name()='version']"))
        .isEqualTo("${dss.version}");
  }

  @Test
  void enforcerRequiresJdk25AndMaven3916() throws Exception {
    String rules =
        "//*[local-name()='plugins']/*[local-name()='plugin']"
            + "[*[local-name()='artifactId']='maven-enforcer-plugin']//*[local-name()='rules']";

    assertThat(property("java.version.range")).isEqualTo("[25,26)");
    assertThat(text(rules + "/*[local-name()='requireJavaVersion']/*[local-name()='version']"))
        .isEqualTo("${java.version.range}");
    assertThat(text(rules + "/*[local-name()='requireMavenVersion']/*[local-name()='version']"))
        .isEqualTo("[${maven.version}]");
  }

  @Test
  void testSelectionDoesNotFailInModulesWithoutTheTest() throws Exception {
    assertThat(property("surefire.failIfNoSpecifiedTests")).isEqualTo("false");
    assertThat(property("failsafe.failIfNoSpecifiedTests")).isEqualTo("false");
  }

  @Test
  void wrapperUsesMaven3916WithPlugin334() throws IOException {
    Properties wrapper = new Properties();
    try (InputStream in =
        Files.newInputStream(root.resolve(".mvn/wrapper/maven-wrapper.properties"))) {
      wrapper.load(in);
    }

    assertThat(wrapper.getProperty("wrapperVersion")).isEqualTo("3.3.4");
    assertThat(wrapper.getProperty("distributionUrl"))
        .endsWith("/org/apache/maven/apache-maven/3.9.16/apache-maven-3.9.16-bin.zip");
    assertThat(wrapper.getProperty("distributionSha256Sum")).hasSize(64);
  }
}
