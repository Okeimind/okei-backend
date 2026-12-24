package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** Confere os workflows do GitHub Actions em .github/workflows. */
class CiWorkflowTest {

  /**
   * A referência do contrato da API: a branch de destino no pull request e, no push, o commit
   * anterior, ou a {@code main} quando ele vem só com zeros.
   */
  private static final String CONTRACT_BASELINE =
      " '-Dokei.contract.baseline-ref=${{ github.event_name == 'pull_request'"
          + " && format('origin/{0}', github.base_ref)"
          + " || github.event.before != '0000000000000000000000000000000000000000'"
          + " && github.event.before || 'origin/main' }}'";

  /** O comando local, com a referência do contrato e, só no push da main, o volume cheio. */
  private static final String BUILD_COMMAND =
      "./mvnw -B -Plicense-check verify"
          + CONTRACT_BASELINE
          + " ${{ github.event_name == 'push' && github.ref == 'refs/heads/main'"
          + " && '-Dokei.outbox.stress.committed=200000' || '' }}";

  private static final String JDK21_COMMAND = "./scripts/check-jdk21-rejected.sh";
  private static final String MAVEN_ARGS = "MAVEN_ARGS";
  private static final List<String> RETRY_PROPERTIES =
      List.of(
          "-Daether.connector.http.retryHandler.count",
          "-Daether.connector.http.retryHandler.interval");

  private static Path workflows;

  @BeforeAll
  static void locateWorkflows() {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    workflows = module.toAbsolutePath().getParent().resolve(".github/workflows");
  }

  @SuppressWarnings("unchecked")
  private static Map<Object, Object> load(String file) throws IOException {
    try (Reader reader = Files.newBufferedReader(workflows.resolve(file), StandardCharsets.UTF_8)) {
      return (Map<Object, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    return (Map<String, Object>) value;
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> steps(Map<Object, Object> workflow, String job) {
    return (List<Map<String, Object>>) map(map(workflow.get("jobs")).get(job)).get("steps");
  }

  private static Stream<Map<String, Object>> stepsUsing(
      Map<Object, Object> workflow, String job, String action) {
    return steps(workflow, job).stream()
        .filter(step -> String.valueOf(step.get("uses")).startsWith(action + "@"));
  }

  private static List<String> runs(Map<Object, Object> workflow, String job) {
    return steps(workflow, job).stream()
        .map(step -> step.get("run"))
        .filter(Objects::nonNull)
        .map(run -> run.toString().strip())
        .toList();
  }

  /** Em YAML 1.1 a chave "on" vira o booleano true. */
  private static Map<String, Object> triggers(Map<Object, Object> workflow) {
    Object on = workflow.containsKey("on") ? workflow.get("on") : workflow.get(Boolean.TRUE);
    return map(on);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ci.yml", "forbidden-terms.yml"})
  void runsOnPushAndPullRequestToMainWithReadOnlyToken(String file) throws IOException {
    Map<Object, Object> workflow = load(file);

    assertThat(map(triggers(workflow).get("push")).get("branches")).isEqualTo(List.of("main"));
    assertThat(map(triggers(workflow).get("pull_request")).get("branches"))
        .isEqualTo(List.of("main"));
    assertThat(map(workflow.get("permissions"))).isEqualTo(Map.of("contents", "read"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"ci.yml", "forbidden-terms.yml"})
  void pinsEveryActionToACommit(String file) throws IOException {
    Map<Object, Object> workflow = load(file);

    for (String job : map(workflow.get("jobs")).keySet()) {
      for (Map<String, Object> step : steps(workflow, job)) {
        if (step.containsKey("uses")) {
          assertThat(step.get("uses").toString())
              .matches("actions/[a-z-]+(/[a-z-]+)?@[0-9a-f]{40}");
        }
      }
    }
  }

  @Test
  void buildUsesTemurin25AndTheLocalCommand() throws IOException {
    Map<Object, Object> ci = load("ci.yml");

    assertThat(stepsUsing(ci, "build", "actions/setup-java"))
        .singleElement()
        .satisfies(step ->
            assertThat(map(step.get("with")))
                .containsEntry("distribution", "temurin")
                .containsEntry("java-version", "25"));
    assertThat(runs(ci, "build")).contains(BUILD_COMMAND);
  }

  /** A referência vem do histórico inteiro, e a forma da propriedade é a que o teste lê. */
  @Test
  void buildComparesTheContractWithTheTargetBranchOrTheCommitBeforeThePush() throws IOException {
    Map<Object, Object> ci = load("ci.yml");

    assertThat(runs(ci, "build")).filteredOn(run -> run.contains(CONTRACT_BASELINE)).hasSize(1);
    assertThat(stepsUsing(ci, "build", "actions/checkout"))
        .singleElement()
        .satisfies(step -> assertThat(map(step.get("with"))).containsEntry("fetch-depth", 0));
  }

  @Test
  void buildRunsGitleaksOverTheFullHistoryBeforeMaven() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    Map<String, Object> env = map(ci.get("env"));
    List<String> runs = runs(ci, "build");

    assertThat(stepsUsing(ci, "build", "actions/checkout"))
        .singleElement()
        .satisfies(step -> assertThat(map(step.get("with"))).containsEntry("fetch-depth", 0));
    assertThat(env.get("GITLEAKS_VERSION").toString()).matches("\\d+\\.\\d+\\.\\d+");
    assertThat(env.get("GITLEAKS_SHA256").toString()).matches("[0-9a-f]{64}");
    assertThat(runs).anyMatch(run -> run.contains("sha256sum -c"));
    int gitleaks = indexOf(runs, "gitleaks git");
    int maven = indexOf(runs, "./mvnw");
    assertThat(gitleaks).isNotNegative().isLessThan(maven);
  }

  @Test
  void buildPublishesSbomAndCoverageReport() throws IOException {
    List<String> paths =
        stepsUsing(load("ci.yml"), "build", "actions/upload-artifact")
            .map(step -> map(step.get("with")).get("path").toString())
            .toList();

    assertThat(String.join("\n", paths))
        .contains("target/bom.json")
        .contains("target/bom.xml")
        .contains("target/site/jacoco/");
  }

  @Test
  void separateJobChecksThatJdk21IsRejected() throws IOException {
    Map<Object, Object> ci = load("ci.yml");

    assertThat(stepsUsing(ci, "jdk21-rejected", "actions/setup-java"))
        .anySatisfy(step ->
            assertThat(map(step.get("with")))
                .containsEntry("java-version", "21")
                .containsEntry("set-default", false));
    assertThat(steps(ci, "jdk21-rejected"))
        .anySatisfy(step -> {
          assertThat(step.get("run")).isEqualTo("./scripts/check-jdk21-rejected.sh");
          assertThat(map(step.get("env")).get("JAVA21_HOME").toString()).contains("outputs.path");
        });
  }

  @Test
  void bothJobsRetryTheMavenRepositoryWithTheSameSettings() throws IOException {
    assertSameRetrySettings(load("ci.yml"));
  }

  @Test
  void retryCheckFailsWhenTheBuildLosesTheProperties() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    mavenStep(ci, "build", BUILD_COMMAND).put("env", Map.of(MAVEN_ARGS, "-ntp"));

    assertThatThrownBy(() -> assertSameRetrySettings(ci)).isInstanceOf(AssertionError.class);
  }

  @Test
  void retryCheckFailsWhenTheWorkflowDeclaresNoProperties() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    Map<String, Object> env = new HashMap<>(map(ci.get("env")));
    String shared = String.valueOf(env.remove(MAVEN_ARGS));
    ci.put("env", env);
    mavenStep(ci, "jdk21-rejected", JDK21_COMMAND).put("env", Map.of(MAVEN_ARGS, shared));

    assertThatThrownBy(() -> assertSameRetrySettings(ci)).isInstanceOf(AssertionError.class);
  }

  @Test
  void retryCheckFailsWhenTheJobsDiffer() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    String shared = map(ci.get("env")).get(MAVEN_ARGS).toString();
    Map<String, Object> step = mavenStep(ci, "jdk21-rejected", JDK21_COMMAND);
    Map<String, Object> env = new HashMap<>(map(step.get("env")));
    env.put(MAVEN_ARGS, shared.replace("count=", "count=1"));
    step.put("env", env);

    assertThatThrownBy(() -> assertSameRetrySettings(ci)).isInstanceOf(AssertionError.class);
  }

  @Test
  void mavenCacheFallsBackToTheLatestEntryAndOnlyTheBuildSavesIt() throws IOException {
    assertCacheFallsBackAndJdk21OnlyRestores(load("ci.yml"));
  }

  @Test
  void cacheCheckFailsWithoutTheFallbackKey() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    Map<String, Object> with = cacheWith(ci, "build", "actions/cache");
    with.remove("restore-keys");

    assertThatThrownBy(() -> assertCacheFallsBackAndJdk21OnlyRestores(ci))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  void cacheCheckFailsWhenTheJdk21JobUsesAnotherKey() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    Map<String, Object> with = cacheWith(ci, "jdk21-rejected", "actions/cache/restore");
    with.put("key", with.get("key") + "-jdk21");

    assertThatThrownBy(() -> assertCacheFallsBackAndJdk21OnlyRestores(ci))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  void cacheCheckFailsWhenTheJdk21JobCanSaveTheCache() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    stepsUsing(ci, "jdk21-rejected", "actions/cache/restore")
        .forEach(step -> step.put("uses", step.get("uses").toString().replace("/restore@", "@")));

    assertThatThrownBy(() -> assertCacheFallsBackAndJdk21OnlyRestores(ci))
        .isInstanceOf(AssertionError.class);
  }

  /**
   * O valor efetivo de {@code MAVEN_ARGS} no passo do Maven de cada job (o do passo, senão o do
   * job, senão o do workflow) é o mesmo nos dois jobs e traz as duas propriedades de repetição. O
   * valor fica declarado no workflow, uma vez.
   */
  private static void assertSameRetrySettings(Map<Object, Object> ci) {
    String declared = String.valueOf(map(ci.get("env")).get(MAVEN_ARGS));
    String build = effectiveEnv(ci, "build", mavenStep(ci, "build", BUILD_COMMAND), MAVEN_ARGS);
    String jdk21 =
        effectiveEnv(
            ci, "jdk21-rejected", mavenStep(ci, "jdk21-rejected", JDK21_COMMAND), MAVEN_ARGS);

    for (String property : RETRY_PROPERTIES) {
      assertThat(declared).as("workflow env").containsPattern(property + "=\\d+");
      assertThat(build).as("build step").containsPattern(property + "=\\d+");
    }
    assertThat(build).as("build step").isEqualTo(declared);
    assertThat(jdk21).as("jdk21 step").isEqualTo(build);
  }

  /**
   * O build restaura e salva o cache do Maven com uma chave de reserva por prefixo. O job do JDK 21
   * roda depois do build, só restaura (nunca salva um cache parcial) e usa o mesmo caminho, a mesma
   * chave e a mesma reserva. Nenhum dos dois liga o cache do setup-java, que não tem reserva.
   */
  private static void assertCacheFallsBackAndJdk21OnlyRestores(Map<Object, Object> ci) {
    Map<String, Object> build = cacheWith(ci, "build", "actions/cache");
    Map<String, Object> jdk21 = cacheWith(ci, "jdk21-rejected", "actions/cache/restore");

    String key = String.valueOf(build.get("key"));
    String fallback = String.valueOf(build.get("restore-keys")).strip();
    assertThat(String.valueOf(build.get("path"))).contains("~/.m2/repository");
    assertThat(key).contains("hashFiles(").contains("pom.xml");
    assertThat(fallback).isNotBlank().doesNotContain("hashFiles(");
    assertThat(key).startsWith(fallback);
    assertThat(jdk21)
        .containsEntry("path", build.get("path"))
        .containsEntry("key", build.get("key"))
        .containsEntry("restore-keys", build.get("restore-keys"));
    assertThat(stepsUsing(ci, "jdk21-rejected", "actions/cache")).isEmpty();
    assertThat(map(map(ci.get("jobs")).get("jdk21-rejected")).get("needs")).isEqualTo("build");
    for (String job : List.of("build", "jdk21-rejected")) {
      assertThat(stepsUsing(ci, job, "actions/setup-java"))
          .allSatisfy(step -> assertThat(map(step.get("with"))).doesNotContainKey("cache"));
    }
    int restore = indexOfUses(ci, "build", "actions/cache");
    assertThat(restore).isNotNegative();
    assertThat(stepIndexOfRun(ci, "build", BUILD_COMMAND)).isGreaterThan(restore);
  }

  private static Map<String, Object> cacheWith(Map<Object, Object> ci, String job, String action) {
    List<Map<String, Object>> found = stepsUsing(ci, job, action).toList();
    assertThat(found).as(action + " in " + job).hasSize(1);
    Map<String, Object> with = new HashMap<>(map(found.getFirst().get("with")));
    found.getFirst().put("with", with);
    return with;
  }

  private static Map<String, Object> mavenStep(Map<Object, Object> ci, String job, String run) {
    List<Map<String, Object>> found =
        steps(ci, job).stream()
            .filter(
                step -> step.get("run") != null && run.equals(step.get("run").toString().strip()))
            .toList();
    assertThat(found).as(run + " in " + job).hasSize(1);
    return found.getFirst();
  }

  private static String effectiveEnv(
      Map<Object, Object> ci, String job, Map<String, Object> step, String name) {
    List<Object> scopes =
        Arrays.asList(step.get("env"), map(map(ci.get("jobs")).get(job)).get("env"), ci.get("env"));
    for (Object scope : scopes) {
      if (scope != null && map(scope).containsKey(name)) {
        return String.valueOf(map(scope).get(name)).strip();
      }
    }
    return "";
  }

  private static int indexOfUses(Map<Object, Object> ci, String job, String action) {
    List<Map<String, Object>> all = steps(ci, job);
    for (int i = 0; i < all.size(); i++) {
      if (String.valueOf(all.get(i).get("uses")).startsWith(action + "@")) {
        return i;
      }
    }
    return -1;
  }

  private static int stepIndexOfRun(Map<Object, Object> ci, String job, String run) {
    List<Map<String, Object>> all = steps(ci, job);
    for (int i = 0; i < all.size(); i++) {
      Object each = all.get(i).get("run");
      if (each != null && run.equals(each.toString().strip())) {
        return i;
      }
    }
    return -1;
  }

  @Test
  void forbiddenTermsScanReadsTheListFromASecretOverTheFullHistory() throws IOException {
    Map<Object, Object> workflow = load("forbidden-terms.yml");

    assertThat(stepsUsing(workflow, "scan", "actions/checkout"))
        .singleElement()
        .satisfies(step -> assertThat(map(step.get("with"))).containsEntry("fetch-depth", 0));
    assertThat(steps(workflow, "scan"))
        .anySatisfy(step -> {
          assertThat(map(step.get("env")))
              .containsEntry("OKEI_FORBIDDEN_TERMS", "${{ secrets.OKEI_FORBIDDEN_TERMS }}");
          String run = step.get("run").toString();
          assertThat(run).contains("./scripts/scan-forbidden-terms.sh \"$list\"");
          assertThat(run).contains("::warning::").doesNotContain("set -x");
          assertThat(run.lines().filter(line -> line.contains("echo")))
              .noneMatch(line -> line.contains("OKEI_FORBIDDEN_TERMS}\""));
        });
  }

  @Test
  void separateJobChecksAiAttributionOverTheFullHistoryWithoutTheSecretAndAShortTimeout()
      throws IOException {
    Map<Object, Object> workflow = load("forbidden-terms.yml");
    Map<String, Object> job = map(map(workflow.get("jobs")).get("ai-attribution"));

    assertThat(((Number) job.get("timeout-minutes")).intValue()).isBetween(1, 5);
    assertThat(stepsUsing(workflow, "ai-attribution", "actions/checkout"))
        .singleElement()
        .satisfies(step ->
            assertThat(map(step.get("with")))
                .containsEntry("fetch-depth", 0)
                .containsEntry("persist-credentials", false));
    assertThat(steps(workflow, "ai-attribution"))
        .filteredOn(step -> "./scripts/check-ai-attribution.sh --history".equals(step.get("run")))
        .singleElement()
        .satisfies(step -> assertThat(step).doesNotContainKey("env").doesNotContainKey("if"));
    assertThat(job).doesNotContainKey("needs").doesNotContainKey("if");
  }

  private static int indexOf(List<String> runs, String prefix) {
    for (int i = 0; i < runs.size(); i++) {
      if (runs.get(i).startsWith(prefix)) {
        return i;
      }
    }
    return -1;
  }
}
