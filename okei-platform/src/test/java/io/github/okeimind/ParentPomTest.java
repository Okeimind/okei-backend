package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

/** Confere as versões e as regras de build declaradas no pom pai e no Maven Wrapper. */
class ParentPomTest {

  private static Path root;
  private static Document pom;
  private static XPath xpath;

  @BeforeAll
  static void readParentPom() throws Exception {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    root = module.toAbsolutePath().getParent();
    pom = parse(root.resolve("pom.xml"));
    xpath = XPathFactory.newInstance().newXPath();
  }

  private static Document parse(Path file) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    return factory.newDocumentBuilder().parse(file.toFile());
  }

  private static List<String> texts(Document document, String expression) throws Exception {
    NodeList nodes = (NodeList) xpath.evaluate(expression, document, XPathConstants.NODESET);
    List<String> values = new ArrayList<>();
    for (int i = 0; i < nodes.getLength(); i++) {
      values.add(nodes.item(i).getTextContent().strip());
    }
    return values;
  }

  private static List<String> enforcerExcludes(String executionId) throws Exception {
    return texts(
        pom,
        "/*[local-name()='project']/*[local-name()='build']/*[local-name()='plugins']"
            + "/*[local-name()='plugin'][*[local-name()='artifactId']='maven-enforcer-plugin']"
            + "//*[local-name()='execution'][*[local-name()='id']='"
            + executionId
            + "']//*[local-name()='bannedDependencies']/*[local-name()='excludes']"
            + "/*[local-name()='exclude']");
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

  /**
   * A versão de Flyway e Testcontainers vem do BOM do Spring Boot, e a propriedade do pom pai só
   * registra a esperada. Este teste lê a versão do jar de onde a classe foi carregada no classpath
   * de teste, que é a versão que o build resolveu de fato.
   */
  @ParameterizedTest(name = "{1}:{2} resolvido na versão de {3}")
  @CsvSource({
    "org.flywaydb.core.Flyway, org.flywaydb, flyway-core, flyway.version",
    "org.flywaydb.database.postgresql.PostgreSQLDatabaseType, org.flywaydb,"
        + " flyway-database-postgresql, flyway.version",
    "org.testcontainers.DockerClientFactory, org.testcontainers, testcontainers,"
        + " testcontainers.version",
    "org.testcontainers.postgresql.PostgreSQLContainer, org.testcontainers,"
        + " testcontainers-postgresql, testcontainers.version",
  })
  void bomResolvesTheDeclaredVersion(
      String className, String groupId, String artifactId, String versionProperty)
      throws Exception {
    assertThat(resolvedVersion(Class.forName(className), groupId, artifactId))
        .isEqualTo(property(versionProperty));
  }

  /**
   * Versão do artefato pelo jar que carregou a classe: pom.properties do jar, depois o
   * Implementation-Version do manifesto, depois o nome do arquivo no repositório do Maven.
   */
  private static String resolvedVersion(Class<?> type, String groupId, String artifactId)
      throws Exception {
    Path jarPath = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    assertThat(jarPath.getFileName().toString()).startsWith(artifactId + "-").endsWith(".jar");
    try (JarFile jar = new JarFile(jarPath.toFile())) {
      ZipEntry pomProperties =
          jar.getEntry("META-INF/maven/" + groupId + "/" + artifactId + "/pom.properties");
      if (pomProperties != null) {
        Properties properties = new Properties();
        try (InputStream in = jar.getInputStream(pomProperties)) {
          properties.load(in);
        }
        return properties.getProperty("version");
      }
      String manifestVersion =
          jar.getManifest() == null
              ? null
              : jar.getManifest().getMainAttributes().getValue("Implementation-Version");
      if (manifestVersion != null) {
        return manifestVersion;
      }
    }
    String fileName = jarPath.getFileName().toString();
    return fileName.substring(artifactId.length() + 1, fileName.length() - ".jar".length());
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
  void enforcerBansADependencyDeclaredTwice() throws Exception {
    assertThat(
            texts(
                parse(root.resolve("pom.xml")),
                "/*[local-name()='project']/*[local-name()='build']/*[local-name()='plugins']"
                    + "/*[local-name()='plugin']"
                    + "[*[local-name()='artifactId']='maven-enforcer-plugin']"
                    + "//*[local-name()='banDuplicatePomDependencyVersions']"
                    + "/*[local-name()='message']"))
        .hasSize(1);
  }

  @Test
  void enforcerBansIncompatibleLicenseArtifacts() throws Exception {
    assertThat(enforcerExcludes("ban-incompatible-licenses"))
        .containsExactlyInAnyOrder(
            "com.itextpdf",
            "com.lowagie",
            "*itext*",
            "*:*itext*",
            "eu.europa.ec.joinup.sd-dss:dss-pades-openpdf");
  }

  @Test
  void enforcerBansDevtoolsInCompileAndRuntimeScopes() throws Exception {
    assertThat(enforcerExcludes("ban-devtools-at-runtime"))
        .containsExactlyInAnyOrder(
            "io.github.okeimind:okei-devtools:*:*:compile",
            "io.github.okeimind:okei-devtools:*:*:runtime");
    assertThat(property("okei.devtools-ban.skip")).isEqualTo("true");
  }

  /**
   * O corpo estrito vale só para o conversor JSON. Um jackson-dataformat-* em compile ou runtime
   * faria o Spring registrar outro leitor de corpo, sem as regras estritas.
   */
  @Test
  void enforcerBansLenientBodyReadersInCompileAndRuntimeScopes() throws Exception {
    assertThat(enforcerExcludes("ban-lenient-body-readers"))
        .containsExactlyInAnyOrder(
            "tools.jackson.dataformat:*:*:*:compile",
            "tools.jackson.dataformat:*:*:*:runtime",
            "com.fasterxml.jackson.dataformat:*:*:*:compile",
            "com.fasterxml.jackson.dataformat:*:*:*:runtime");
    assertThat(property("okei.body-readers-ban.skip")).isEqualTo("true");
    assertThat(
            texts(
                parse(root.resolve("okei-platform").resolve("pom.xml")),
                "/*[local-name()='project']/*[local-name()='properties']"
                    + "/*[local-name()='okei.body-readers-ban.skip']"))
        .containsExactly("false");
  }

  @ParameterizedTest
  @ValueSource(strings = {"okei-platform", "okei-seal-signer"})
  void productionModuleTurnsOnTheDevtoolsBan(String module) throws Exception {
    Document modulePom = parse(root.resolve(module).resolve("pom.xml"));

    assertThat(
            texts(
                modulePom,
                "/*[local-name()='project']/*[local-name()='properties']"
                    + "/*[local-name()='okei.devtools-ban.skip']"))
        .containsExactly("false");
  }

  @ParameterizedTest(name = "{0}:{1} na fase {2}")
  @CsvSource({
    "jacoco-maven-plugin, report, verify",
    "cyclonedx-maven-plugin, makeAggregateBom, package",
    "spotless-maven-plugin, check, verify",
  })
  void buildRunsQualityGoal(String plugin, String goal, String phase) throws Exception {
    String execution =
        "/*[local-name()='project']/*[local-name()='build']/*[local-name()='plugins']"
            + "/*[local-name()='plugin'][*[local-name()='artifactId']='"
            + plugin
            + "']/*[local-name()='executions']/*[local-name()='execution']"
            + "[*[local-name()='goals']/*[local-name()='goal']='"
            + goal
            + "']";

    assertThat(text(execution + "/*[local-name()='phase']")).isEqualTo(phase);
  }

  /**
   * O goal integration-test só roda os testes: quem falha o build é o verify. Os dois ficam na
   * mesma execução do pom pai, na fase padrão de cada um, e nenhum módulo a troca.
   */
  @Test
  void failsafeRunsAndThenVerifiesTheIntegrationTests() throws Exception {
    String failsafe =
        "//*[local-name()='plugin'][*[local-name()='artifactId']='maven-failsafe-plugin']";

    assertThat(texts(pom, failsafe + "//*[local-name()='goal']"))
        .containsExactly("integration-test", "verify");
    assertThat(texts(pom, failsafe + "//*[local-name()='phase']")).isEmpty();
    assertThat(
            texts(
                pom,
                "/*[local-name()='project']/*[local-name()='build']/*[local-name()='plugins']"
                    + "/*[local-name()='plugin']/*[local-name()='artifactId']"))
        .contains("maven-failsafe-plugin");
    for (String module : texts(pom, "//*[local-name()='module']")) {
      Document modulePom = parse(root.resolve(module).resolve("pom.xml"));
      assertThat(texts(modulePom, failsafe + "//*[local-name()='executions']"))
          .as(module)
          .isEmpty();
    }
  }

  /** Com qualquer uma das duas formas, um teste que falha deixa o build verde. */
  @Test
  void noPomIgnoresTestFailures() throws Exception {
    List<String> poms = new ArrayList<>(List.of("pom.xml"));
    texts(pom, "//*[local-name()='module']").forEach(module -> poms.add(module + "/pom.xml"));

    assertThat(poms).hasSizeGreaterThan(1);
    for (String file : poms) {
      assertThat(Files.readString(root.resolve(file)))
          .as(file)
          .doesNotContain("testFailureIgnore", "maven.test.failure.ignore");
    }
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
