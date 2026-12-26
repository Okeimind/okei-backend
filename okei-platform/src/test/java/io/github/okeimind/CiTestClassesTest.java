package io.github.okeimind;

import static io.github.okeimind.WorkflowFiles.ROOT;
import static io.github.okeimind.WorkflowFiles.load;
import static io.github.okeimind.WorkflowFiles.runs;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

/**
 * Toda classe de teste do repositório roda em exatamente um job do ci.yml. O job build roda tudo
 * menos o que a linha de comando dele exclui, e os jobs outbox-stress e local-environment dividem o
 * que foi excluído. A lista de classes vem dos fontes, e o padrão de cada plugin vem do pom.xml.
 */
class CiTestClassesTest {

  /** Classes que podem rodar em mais de um job, com o motivo de cada uma em comentário. */
  private static final Set<String> IN_MORE_THAN_ONE_JOB = Set.of();

  private static final Pattern TEST_ANNOTATION =
      Pattern.compile(
          "(?m)^\\s*@(?:[\\w.]+\\.)?(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate|ArchTest)\\b");

  private static final XPath XPATH = XPathFactory.newInstance().newXPath();

  /** Uma classe de teste: o módulo e o caminho dentro de src/test/java. */
  record TestClass(String module, Path file) {
    String name() {
      return file.getFileName().toString().replace(".java", "");
    }
  }

  /** Os padrões de inclusão e exclusão do Surefire e do Failsafe. */
  record Patterns(
      List<String> unit,
      List<String> notUnit,
      List<String> integration,
      List<String> notIntegration) {
    boolean isUnit(TestClass type) {
      return matches(unit, type) && !matches(notUnit, type);
    }

    boolean isIntegration(TestClass type) {
      return matches(integration, type) && !matches(notIntegration, type);
    }
  }

  private static List<TestClass> classes;
  private static Patterns patterns;
  private static String build;
  private static String stress;
  private static String compose;

  @BeforeAll
  static void readTheRepository() throws Exception {
    Document pom = parse(ROOT.resolve("pom.xml"));
    patterns =
        new Patterns(
            plugin(pom, "maven-surefire-plugin", "include"),
            plugin(pom, "maven-surefire-plugin", "exclude"),
            plugin(pom, "maven-failsafe-plugin", "include"),
            plugin(pom, "maven-failsafe-plugin", "exclude"));
    classes = new ArrayList<>();
    for (String module : modules(pom)) {
      classes.addAll(testClasses(module));
    }
    Map<Object, Object> ci = load("ci.yml");
    build = mavenCommand(ci, "build");
    stress = mavenCommand(ci, "outbox-stress");
    compose = mavenCommand(ci, "local-environment");
  }

  private static Document parse(Path file) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    return factory.newDocumentBuilder().parse(file.toFile());
  }

  private static List<String> texts(Document pom, String expression) throws Exception {
    NodeList nodes = (NodeList) XPATH.evaluate(expression, pom, XPathConstants.NODESET);
    List<String> values = new ArrayList<>();
    for (int i = 0; i < nodes.getLength(); i++) {
      values.add(nodes.item(i).getTextContent().strip());
    }
    return values;
  }

  private static List<String> modules(Document pom) throws Exception {
    return texts(pom, "//*[local-name()='modules']/*[local-name()='module']");
  }

  private static List<String> plugin(Document pom, String plugin, String element) throws Exception {
    return texts(
        pom,
        "//*[local-name()='plugin'][*[local-name()='artifactId']='"
            + plugin
            + "']//*[local-name()='"
            + element
            + "']");
  }

  /** Todo fonte com anotação de teste, sem olhar o nome: um nome fora do padrão aparece aqui. */
  private static List<TestClass> testClasses(String module) throws IOException {
    Path sources = ROOT.resolve(module).resolve("src/test/java");
    if (!Files.isDirectory(sources)) {
      return List.of();
    }
    List<TestClass> found = new ArrayList<>();
    try (Stream<Path> files = Files.walk(sources)) {
      for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
        if (TEST_ANNOTATION.matcher(Files.readString(file)).find()) {
          found.add(new TestClass(module, sources.relativize(file)));
        }
      }
    }
    return found;
  }

  private static String mavenCommand(Map<Object, Object> ci, String job) {
    List<String> commands =
        runs(ci, job).stream().filter(command -> command.contains("mvnw")).toList();
    assertThat(commands).as(job).hasSize(1);
    return commands.getFirst();
  }

  private static boolean matches(List<String> globs, TestClass type) {
    return globs.stream()
        .anyMatch(
            glob -> FileSystems.getDefault().getPathMatcher("glob:" + glob).matches(type.file()));
  }

  /** Os valores de uma opção do comando, sem as aspas e sem as expressões do GitHub. */
  private static List<String> option(String command, String name) {
    return Stream.of(command.replaceAll("\\$\\{\\{.*?}}", "").replace("'", "").split("\\s+"))
        .filter(argument -> argument.startsWith(name + "="))
        .flatMap(argument -> Arrays.stream(argument.substring(name.length() + 1).split(",")))
        .toList();
  }

  /** O que está errado na divisão das classes entre os três comandos; vazio quando fecha. */
  private static List<String> problems(
      List<TestClass> classes, String build, String stress, String compose) {
    List<String> excludes = option(build, "-Dfailsafe.excludes");
    List<String> problems = new ArrayList<>();
    for (String exclude : excludes) {
      long count = classes.stream().filter(type -> matches(List.of(exclude), type)).count();
      if (count != 1) {
        problems.add("exclusion " + exclude + " matches " + count + " classes");
      }
    }
    List<Predicate<TestClass>> jobs = new ArrayList<>();
    jobs.add(type ->
        patterns.isUnit(type) || (patterns.isIntegration(type) && !matches(excludes, type)));
    for (String command : List.of(stress, compose)) {
      List<String> selected = option(command, "-Dit.test");
      jobs.add(type -> patterns.isIntegration(type) && selected.contains(type.name()));
      for (String name : selected) {
        long count = classes.stream().filter(type -> type.name().equals(name)).count();
        if (count != 1) {
          problems.add("selection " + name + " matches " + count + " classes");
        }
      }
    }
    for (TestClass type : classes) {
      long count = jobs.stream().filter(job -> job.test(type)).count();
      if (count == 0) {
        problems.add(type.name() + " runs in no job");
      } else if (count > 1 && !IN_MORE_THAN_ONE_JOB.contains(type.name())) {
        problems.add(type.name() + " runs in " + count + " jobs");
      }
    }
    if (option(stress, "-Dit.test").size() != 1) {
      problems.add("the stress job does not run exactly one class");
    }
    return problems;
  }

  @Test
  void everyTestClassRunsInExactlyOneJob() {
    assertThat(classes).hasSizeGreaterThan(200);
    assertThat(problems(classes, build, stress, compose)).isEmpty();
  }

  @Test
  void theSmallerJobsRunOnlyIntegrationTestsOfTheirModule() {
    for (String command : List.of(stress, compose)) {
      assertThat(command).contains(" -DskipTests ", " -DskipITs=false ");
      assertThat(classes)
          .filteredOn(type -> option(command, "-Dit.test").contains(type.name()))
          .hasSameSizeAs(option(command, "-Dit.test"))
          .allSatisfy(type -> assertThat(command).contains(" -pl " + type.module() + " -am "));
    }
    assertThat(build).doesNotContain("-DskipTests", "-DskipITs", "-Dtest=", "-Dit.test=", "-pl ");
  }

  /**
   * As classes do Compose são as que pedem o ambiente local, direto ou pela caixa de teste. Uma
   * classe nova que o peça e fique no build seria pulada lá.
   */
  @Test
  void theComposeJobRunsEveryClassThatNeedsTheLocalEnvironment() throws IOException {
    Pattern needsCompose =
        Pattern.compile(
            "LocalProjectOwnership\\s*\\.requireComposeEnvironment\\(|Mailbox\\.required\\(");
    List<String> found = new ArrayList<>();
    for (TestClass type : classes) {
      Path source = ROOT.resolve(type.module()).resolve("src/test/java").resolve(type.file());
      if (patterns.isIntegration(type) && needsCompose.matcher(Files.readString(source)).find()) {
        found.add(type.name());
      }
    }

    assertThat(found).containsExactlyInAnyOrderElementsOf(CiWorkflowTest.COMPOSE_CLASSES);
    assertThat(option(compose, "-Dit.test")).containsExactlyInAnyOrderElementsOf(found);
  }

  /**
   * A lista inteira, escrita aqui também: caso novo nela muda este teste, com o motivo e a
   * aprovação que o README pede. Nenhuma das que falam com o Compose pode entrar.
   */
  @Test
  void theListOfAllowedSkipsHasOnlyTheKnownCases() throws IOException {
    List<String> lines =
        Files.readAllLines(ROOT.resolve("scripts/ci-allowed-skips.txt")).stream()
            .filter(line -> !line.isBlank() && !line.startsWith("#"))
            .toList();

    assertThat(lines)
        .satisfiesExactlyInAnyOrder(
            line ->
                assertThat(line)
                    .startsWith(
                        "io.github.okeimind.shared.adapters.worm.ObjectLockProbeIT"
                            + "#theConfiguredProvider ")
                    .contains("okei.probe.s3.*"),
            line ->
                assertThat(line)
                    .startsWith(
                        "io.github.okeimind.shared.pdf.gate.DifferentialCorpusIT"
                            + "#theAdmissionAndTheLaterUseAgreeAndEveryRefusalHasADecision ")
                    .contains("okei.pdf.corpus"));
    assertThat(lines)
        .noneMatch(line -> CiWorkflowTest.COMPOSE_CLASSES.stream().anyMatch(line::contains));
  }

  /** O verify local roda todas as classes: a exclusão existe só na linha de comando do workflow. */
  @Test
  void noPomNarrowsTheClasses() throws Exception {
    assertThat(patterns)
        .isEqualTo(
            new Patterns(
                List.of("**/*Test.java"),
                List.of("**/*IT.java"),
                List.of("**/*IT.java"),
                List.of()));
    List<String> modules = modules(parse(ROOT.resolve("pom.xml")));
    for (String module : modules) {
      Document pom = parse(ROOT.resolve(module).resolve("pom.xml"));
      for (String plugin : List.of("maven-surefire-plugin", "maven-failsafe-plugin")) {
        assertThat(plugin(pom, plugin, "include")).as(module).isEmpty();
        assertThat(plugin(pom, plugin, "exclude")).as(module).isEmpty();
      }
    }
    List<String> poms = new ArrayList<>(List.of("pom.xml"));
    modules.forEach(module -> poms.add(module + "/pom.xml"));
    for (String file : poms) {
      Document pom = parse(ROOT.resolve(file));
      for (String plugin : List.of("maven-surefire-plugin", "maven-failsafe-plugin")) {
        for (String filter : List.of("excludesFile", "includesFile", "groups", "excludedGroups")) {
          assertThat(plugin(pom, plugin, filter)).as(file + " " + filter).isEmpty();
        }
      }
      assertThat(Files.readString(ROOT.resolve(file)))
          .as(file)
          .doesNotContain("failsafe.excludes", "surefire.excludes")
          .doesNotContain("failsafe.includes", "surefire.includes");
    }
  }

  /** Com a reexecução ligada, o caso que falhou e depois passou sai do Maven como aprovado. */
  @Test
  void noFileOfTheBuildRerunsAFailedTest() throws Exception {
    List<Path> files = new ArrayList<>(List.of(ROOT.resolve("pom.xml")));
    modules(parse(ROOT.resolve("pom.xml")))
        .forEach(module -> files.add(ROOT.resolve(module).resolve("pom.xml")));
    for (String directory : List.of(".github/workflows", ".mvn")) {
      try (Stream<Path> found = Files.walk(ROOT.resolve(directory))) {
        found.filter(Files::isRegularFile).forEach(files::add);
      }
    }

    assertThat(files)
        .contains(ROOT.resolve("okei-platform/pom.xml"), ROOT.resolve(".github/workflows/ci.yml"));
    for (Path file : files) {
      assertThat(Files.readString(file)).as(file.toString()).doesNotContain("rerunFailingTests");
    }
  }

  /**
   * A execução simulada do JUnit pula todos os casos com o build verde. Ligada neste módulo, ela
   * pula também este teste; nesse caso quem acusa é o scripts/check-it-reports.sh.
   */
  @Test
  void noModuleTurnsOnTheDryRunOfJunit() throws Exception {
    List<Path> files = new ArrayList<>(List.of(ROOT.resolve("pom.xml")));
    for (String module : modules(parse(ROOT.resolve("pom.xml")))) {
      files.add(ROOT.resolve(module).resolve("pom.xml"));
      Path sources = ROOT.resolve(module).resolve("src");
      if (Files.isDirectory(sources)) {
        try (Stream<Path> found = Files.walk(sources)) {
          found.filter(path -> path.endsWith("junit-platform.properties")).forEach(files::add);
        }
      }
    }

    for (Path file : files) {
      assertThat(Files.readString(file)).as(file.toString()).doesNotContainIgnoringCase("dryRun");
    }
    assertThat(build + stress + compose).doesNotContainIgnoringCase("dryRun");
  }

  @Test
  void aNewClassEntersTheBuildWithoutChangingTheWorkflow() {
    assertThat(problems(with("SomethingNewIT", "SomethingNewTest"), build, stress, compose))
        .isEmpty();
  }

  /** O nome fora do padrão só é achado pela anotação, curta ou com o pacote por extenso. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "@Test",
        "  @Test void burst() {}",
        "  @org.junit.jupiter.api.Test",
        "  @org.junit.jupiter.params.ParameterizedTest(name = \"{0}\")"
      })
  void theAnnotationIsFoundInBothForms(String line) {
    assertThat(TEST_ANNOTATION.matcher("class Burst {\n" + line + "\n}\n").find()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"  @TestConfiguration", "  // @Test", "import org.junit.jupiter.api.Test;"})
  void otherLinesAreNotTestAnnotations(String line) {
    assertThat(TEST_ANNOTATION.matcher("class Burst {\n" + line + "\n}\n").find()).isFalse();
  }

  @Test
  void aClassOutsideTheNamePatternsIsReported() {
    assertThat(problems(with("SomethingNewTests"), build, stress, compose))
        .containsExactly("SomethingNewTests runs in no job");
  }

  @Test
  void anExclusionWithTheWrongNameIsReported() {
    assertThat(
            problems(
                classes,
                build.replace("OutboxConcurrencyIT", "OutboxConcurrentIT"),
                stress,
                compose))
        .contains("exclusion **/OutboxConcurrentIT.java matches 0 classes");
  }

  @Test
  void anExclusionThatNoJobRunsIsReported() {
    assertThat(
            problems(
                classes,
                build,
                stress.replace("OutboxConcurrencyIT", "OutboxConcurrentIT"),
                compose))
        .contains("OutboxConcurrencyIT runs in no job");
  }

  @Test
  void aStressJobWithTwoClassesIsReported() {
    assertThat(
            problems(
                classes,
                build,
                stress.replace("OutboxConcurrencyIT", "OutboxConcurrencyIT,OutboxWriteIT"),
                compose))
        .contains("OutboxWriteIT runs in 2 jobs");
  }

  @Test
  void aBuildWithoutTheExclusionIsReported() {
    List<String> twice = new ArrayList<>(List.of("OutboxConcurrencyIT runs in 2 jobs"));
    CiWorkflowTest.COMPOSE_CLASSES.forEach(name -> twice.add(name + " runs in 2 jobs"));

    assertThat(problems(classes, CiWorkflowTest.LOCAL_COMMAND, stress, compose))
        .containsExactlyInAnyOrderElementsOf(twice);
  }

  @Test
  void theIsolationClassInTwoJobsIsReported() {
    assertThat(
            problems(classes, build.replace(",**/EnvironmentStorageIT.java", ""), stress, compose))
        .containsExactly("EnvironmentStorageIT runs in 2 jobs");
  }

  @Test
  void aComposeJobWithoutOneOfItsClassesIsReported() {
    for (String name : CiWorkflowTest.COMPOSE_CLASSES) {
      List<String> others = new ArrayList<>(CiWorkflowTest.COMPOSE_CLASSES);
      others.remove(name);
      String all = String.join(",", CiWorkflowTest.COMPOSE_CLASSES);

      assertThat(problems(classes, build, stress, compose.replace(all, String.join(",", others))))
          .containsExactly(name + " runs in no job");
      assertThat(problems(classes, build, stress, compose.replace(name, "Renamed" + name)))
          .contains("selection Renamed" + name + " matches 0 classes", name + " runs in no job");
    }
  }

  private static List<TestClass> with(String... names) {
    List<TestClass> all = new ArrayList<>(classes);
    for (String name : names) {
      all.add(new TestClass("okei-platform", Path.of("io/github/okeimind", name + ".java")));
    }
    return all;
  }
}
