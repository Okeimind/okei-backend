package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
          assertThat(step.get("uses").toString()).matches("actions/[a-z-]+@[0-9a-f]{40}");
        }
      }
    }
  }

  @Test
  void buildUsesTemurin25WithMavenCacheAndTheLocalCommand() throws IOException {
    Map<Object, Object> ci = load("ci.yml");

    assertThat(stepsUsing(ci, "build", "actions/setup-java"))
        .singleElement()
        .satisfies(step ->
            assertThat(map(step.get("with")))
                .containsEntry("distribution", "temurin")
                .containsEntry("java-version", "25")
                .containsEntry("cache", "maven"));
    assertThat(runs(ci, "build")).contains("./mvnw -B -Plicense-check verify");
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
  void jdk21JobReusesTheMavenCacheOfTheBuildAndRetriesTheRepository() throws IOException {
    Map<Object, Object> ci = load("ci.yml");

    assertThat(map(map(ci.get("jobs")).get("jdk21-rejected")).get("needs")).isEqualTo("build");
    assertThat(stepsUsing(ci, "jdk21-rejected", "actions/setup-java"))
        .anySatisfy(step ->
            assertThat(map(step.get("with")))
                .containsEntry("java-version", "25")
                .containsEntry("cache", "maven"));
    assertThat(steps(ci, "jdk21-rejected"))
        .filteredOn(step -> "./scripts/check-jdk21-rejected.sh".equals(step.get("run")))
        .singleElement()
        .satisfies(step ->
            assertThat(map(step.get("env")).get("MAVEN_ARGS").toString())
                .contains("-Daether.connector.http.retryHandler.count=")
                .contains("-Daether.connector.http.retryHandler.interval="));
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
