package io.github.okeimind;

import static io.github.okeimind.WorkflowFiles.job;
import static io.github.okeimind.WorkflowFiles.load;
import static io.github.okeimind.WorkflowFiles.map;
import static io.github.okeimind.WorkflowFiles.runs;
import static io.github.okeimind.WorkflowFiles.steps;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.CappedCommand.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Confere os workflows do GitHub Actions em .github/workflows. */
class CiWorkflowTest {

  private static final String TOKEN_ON_PUSH =
      "${{ github.event_name == 'push' && github.token || '' }}";

  private static final String CONTRACT_BASELINE =
      " '-Dokei.contract.baseline-ref=${{ needs.contract-baseline.outputs.commit }}'";

  /** O comando que a máquina local e o README usam, com todas as classes. */
  static final String LOCAL_COMMAND = "./mvnw -B -Plicense-check verify";

  /** As classes que falam com o Compose, na ordem dos comandos do workflow. */
  static final List<String> COMPOSE_CLASSES =
      List.of(
          "LocalEnvironmentIT",
          "TsaOutboundIT",
          "NotificationIT",
          "SinkEnvironmentIT",
          "EnvironmentStorageIT");

  /** A prova de que a URL pré-assinada do sandbox só grava no bucket do sandbox. */
  static final String ISOLATION_CASE =
      "sandboxPresignedPutWritesOnlyInTheSandboxBucketAndRefusesAnotherPathOrBucket";

  private static final List<String> OUTSIDE_THE_BUILD =
      Stream.concat(Stream.of("OutboxConcurrencyIT"), COMPOSE_CLASSES.stream()).toList();

  private static final String BUILD_COMMAND =
      LOCAL_COMMAND
          + OUTSIDE_THE_BUILD.stream()
              .map(name -> "**/" + name + ".java")
              .collect(Collectors.joining(",", " '-Dfailsafe.excludes=", "'"))
          + CONTRACT_BASELINE;

  /** Sem a última propriedade, a classe que não acha o Compose pula em vez de falhar. */
  private static final String COMPOSE_COMMAND =
      "./mvnw -B -pl okei-platform -am verify -DskipTests -DskipITs=false"
          + " -Dit.test="
          + String.join(",", COMPOSE_CLASSES)
          + " -Dokei.local.required=true";

  private static final String COMPOSE_DOWN =
      "docker compose --env-file .okei-local/ports.env down -v";

  /** A classe do estresse, com o volume cheio só no push da main. */
  private static final String STRESS_COMMAND =
      "./mvnw -B -pl okei-platform -am verify -DskipTests -DskipITs=false"
          + " -Dit.test=OutboxConcurrencyIT"
          + " ${{ github.event_name == 'push' && github.ref == 'refs/heads/main'"
          + " && '-Dokei.outbox.stress.committed=200000' || '' }}";

  /** O git log vem antes, com as mesmas opções, porque o gitleaks não reprova quando ele falha. */
  private static final String GITLEAKS_COMMAND =
      """
      log_opts="--full-history --all --diff-filter=uxdb --diff-merges=first-parent --text"
      # shellcheck disable=SC2086 # uma opção por palavra
      git log -p -U0 $log_opts > /dev/null
      gitleaks git --redact --no-banner --verbose --log-opts="$log_opts" .\
      """
          .strip();

  private static final String JDK21_COMMAND = "./scripts/check-jdk21-rejected.sh";
  private static final String MAVEN_ARGS = "MAVEN_ARGS";

  /** Valor exato: uma opção a mais aqui muda todos os comandos do Maven, sem aparecer neles. */
  private static final String RETRY_SETTINGS =
      "-Daether.connector.http.retryHandler.count=6"
          + " -Daether.connector.http.retryHandler.interval=10000";

  private static final List<String> RETRY_PROPERTIES =
      List.of(
          "-Daether.connector.http.retryHandler.count",
          "-Daether.connector.http.retryHandler.interval");

  private static Stream<Map<String, Object>> stepsUsing(
      Map<Object, Object> workflow, String job, String action) {
    return steps(workflow, job).stream()
        .filter(step -> String.valueOf(step.get("uses")).startsWith(action + "@"));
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

    Map<String, Object> onlyMain = Map.of("branches", List.of("main"));
    assertThat(triggers(workflow)).isEqualTo(Map.of("push", onlyMain, "pull_request", onlyMain));
    assertThat(map(workflow.get("permissions"))).isEqualTo(Map.of("contents", "read"));
    for (String name : map(workflow.get("jobs")).keySet()) {
      assertThat(job(workflow, name)).as(name).doesNotContainKey("secrets");
      if (name.equals("contract-baseline")) {
        assertThat(map(job(workflow, name).get("permissions")))
            .isEqualTo(Map.of("contents", "read", "actions", "read"));
      } else {
        assertThat(job(workflow, name)).as(name).doesNotContainKey("permissions");
      }
    }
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

  @ParameterizedTest
  @ValueSource(strings = {"ci.yml", "forbidden-terms.yml"})
  void noCheckoutKeepsTheCredential(String file) throws IOException {
    Map<Object, Object> workflow = load(file);

    for (String name : map(workflow.get("jobs")).keySet()) {
      assertThat(stepsUsing(workflow, name, "actions/checkout"))
          .as(name)
          .allSatisfy(step ->
              assertThat(step.get("with"))
                  .asInstanceOf(InstanceOfAssertFactories.MAP)
                  .containsEntry("persist-credentials", false));
    }
  }

  /**
   * O ci.yml roda código de pull request: nenhum segredo passa por ele, e o token, que só lê, vai a
   * um passo só e só no push.
   */
  @Test
  void ciUsesNoSecretAndTheTokenOnlyToChooseTheContractBaselineOnPush() throws IOException {
    String text = Files.readString(WorkflowFiles.ROOT.resolve(".github/workflows/ci.yml"));

    assertThat(text).doesNotContain("secrets", "GITHUB_TOKEN").containsOnlyOnce(TOKEN_ON_PUSH);
    assertThat(text.replace(TOKEN_ON_PUSH, "")).doesNotContain("github.token");
  }

  @Test
  void buildUsesTemurin25AndTheLocalCommandWithoutTheClassesOfTheOtherJobs() throws IOException {
    Map<Object, Object> ci = load("ci.yml");

    assertThat(stepsUsing(ci, "build", "actions/setup-java"))
        .singleElement()
        .satisfies(step ->
            assertThat(map(step.get("with")))
                .containsEntry("distribution", "temurin")
                .containsEntry("java-version", "25"));
    assertThat(runs(ci, "build"))
        .filteredOn(run -> run.contains("mvnw"))
        .containsExactly(BUILD_COMMAND);
  }

  /** A conferência vem logo depois do Maven, sem condição, com as mesmas classes da exclusão. */
  @Test
  void buildChecksTheIntegrationTestReportsRightAfterMaven() throws IOException {
    List<String> runs = runs(load("ci.yml"), "build");

    assertThat(runs.get(runs.indexOf(BUILD_COMMAND) + 1))
        .isEqualTo("./scripts/check-it-reports.sh --except " + String.join(",", OUTSIDE_THE_BUILD));
  }

  /**
   * Em paralelo ao build, sem condição. O ambiente sobe pelos mesmos scripts do guia, e a
   * conferência exige que a prova do isolamento tenha rodado, e não só a classe dela.
   */
  @Test
  void composeJobStartsTheEnvironmentRunsItsClassesAndRequiresTheIsolationCase()
      throws IOException {
    Map<Object, Object> ci = load("ci.yml");

    assertThat(job(ci, "local-environment")).doesNotContainKeys("needs", "if");
    assertThat(((Number) job(ci, "local-environment").get("timeout-minutes")).intValue())
        .isBetween(10, 40);
    assertThat(stepsUsing(ci, "local-environment", "actions/checkout")).hasSize(1);
    assertThat(stepsUsing(ci, "local-environment", "actions/setup-java"))
        .singleElement()
        .satisfies(step ->
            assertThat(map(step.get("with")))
                .containsEntry("distribution", "temurin")
                .containsEntry("java-version", "25"));
    assertThat(runs(ci, "local-environment"))
        .containsExactly(
            "./scripts/dev-credentials.sh\n./scripts/dev-ports.sh\n./scripts/dev-pki.sh",
            "docker compose --env-file .okei-local/ports.env up -d --wait",
            COMPOSE_COMMAND,
            "./scripts/check-it-reports.sh --only "
                + String.join(",", COMPOSE_CLASSES)
                + " --require-case EnvironmentStorageIT#"
                + ISOLATION_CASE,
            COMPOSE_DOWN);
  }

  /** O nome exigido no workflow existe no teste, como um caso e não só num comentário. */
  @Test
  void theIsolationCaseExistsInItsClass() throws IOException {
    assertThat(
            Files.readString(
                WorkflowFiles.ROOT.resolve(
                    "okei-platform/src/test/java/io/github/okeimind/tenancy/environment"
                        + "/EnvironmentStorageIT.java")))
        .containsPattern("@Test\\s+void " + ISOLATION_CASE + "\\(\\)");
  }

  @Test
  void outboxStressRunsOnlyItsClassInParallelWithTheFullVolumeOnPushToMain() throws IOException {
    Map<Object, Object> ci = load("ci.yml");

    assertThat(job(ci, "outbox-stress")).doesNotContainKeys("needs", "if");
    assertThat(((Number) job(ci, "outbox-stress").get("timeout-minutes")).intValue())
        .isBetween(15, 60);
    assertThat(stepsUsing(ci, "outbox-stress", "actions/checkout")).hasSize(1);
    assertThat(stepsUsing(ci, "outbox-stress", "actions/setup-java"))
        .singleElement()
        .satisfies(step ->
            assertThat(map(step.get("with")))
                .containsEntry("distribution", "temurin")
                .containsEntry("java-version", "25"));
    assertThat(runs(ci, "outbox-stress"))
        .containsExactly(
            STRESS_COMMAND, "./scripts/check-it-reports.sh --only OutboxConcurrencyIT");
  }

  @Test
  void resultJobNeedsEveryOtherJobAndAlwaysRuns() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    TreeSet<String> others = new TreeSet<>(map(ci.get("jobs")).keySet());
    others.remove("result");

    assertThat(others)
        .contains(
            "contract-baseline", "build", "outbox-stress", "local-environment", "jdk21-rejected");
    assertThat((List<?>) job(ci, "result").get("needs"))
        .map(String::valueOf)
        .hasSameElementsAs(others);
    assertThat(job(ci, "result")).containsEntry("if", "always()");
    assertThat(steps(ci, "result")).hasSize(1);
    List<String> expected =
        others.stream().map(name -> name + " ${{ needs." + name + ".result }}").toList();
    assertThat(results(ci).lines()).containsExactlyInAnyOrderElementsOf(expected);
  }

  @Test
  void noJobCanBeSkippedByAConditionOrHaveItsFailureIgnored() throws IOException {
    Map<Object, Object> ci = load("ci.yml");

    for (String name : map(ci.get("jobs")).keySet()) {
      assertThat(job(ci, name)).as(name).doesNotContainKeys("continue-on-error", "strategy");
      if (!name.equals("result")) {
        assertThat(job(ci, name)).as(name).doesNotContainKey("if");
      }
      for (Map<String, Object> step : steps(ci, name)) {
        assertThat(step).as(name).doesNotContainKey("continue-on-error");
        // Só a limpeza do Compose roda também depois de uma falha, e ela é o último passo do job
        if (COMPOSE_DOWN.equals(step.get("run"))) {
          assertThat(step).as(name).containsEntry("if", "always()");
          assertThat(step).as(name).isSameAs(steps(ci, name).getLast());
          continue;
        }
        assertThat(step.getOrDefault("if", "failure()")).as(name).isEqualTo("failure()");
        if (step.containsKey("run")) {
          assertThat(step).as(name + ": " + step.get("name")).doesNotContainKey("if");
        }
      }
    }
  }

  /** Roda o passo de verdade, com as conclusões no lugar das expressões do GitHub. */
  @ParameterizedTest
  @CsvSource(
      value = {
        "success, success, success, success, success, 0",
        "success, failure, success, success, success, 1",
        "success, success, failure, success, success, 1",
        "success, success, cancelled, success, success, 1",
        "success, success, skipped, success, success, 1",
        "success, success, success, failure, success, 1",
        "success, success, success, skipped, success, 1",
        "success, success, success, '', success, 1",
        "success, success, success, success, skipped, 1",
        "success, success, '', success, success, 1",
        "success, success, success, success, '', 1",
        "success, success, neutral, success, success, 1",
        "failure, success, success, success, success, 1",
        "skipped, success, success, success, success, 1"
      })
  void resultStepAcceptsOnlySuccess(
      String baseline, String build, String stress, String compose, String jdk21, int exitCode)
      throws Exception {
    Map<Object, Object> ci = load("ci.yml");
    String results =
        results(ci)
            .replace("${{ needs.contract-baseline.result }}", baseline)
            .replace("${{ needs.build.result }}", build)
            .replace("${{ needs.outbox-stress.result }}", stress)
            .replace("${{ needs.local-environment.result }}", compose)
            .replace("${{ needs.jdk21-rejected.result }}", jdk21);
    assertThat(results).doesNotContain("${{");
    ProcessBuilder builder = new ProcessBuilder("bash", "-e", "-c", runs(ci, "result").getFirst());
    builder.environment().put("RESULTS", results);

    Result result = CappedCommand.run(builder);

    assertThat(result.exitCode()).as(result.output()).isEqualTo(exitCode);
  }

  private static String results(Map<Object, Object> ci) {
    return map(steps(ci, "result").getFirst().get("env")).get("RESULTS").toString();
  }

  @Test
  void aPushKeepsItsOwnRunAndOnlyPullRequestsCancelTheOlderOne() throws IOException {
    assertThat(map(load("ci.yml").get("concurrency")))
        .containsEntry(
            "group", "ci-${{ github.event_name == 'pull_request' && github.ref || github.sha }}")
        .containsEntry("cancel-in-progress", "${{ github.event_name == 'pull_request' }}");
  }

  /** O build só compara; quem escolhe o commit é o job do script, com o histórico inteiro. */
  @Test
  void buildComparesTheContractWithTheCommitTheBaselineJobChose() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    Map<String, Object> baseline = job(ci, "contract-baseline");

    assertThat(job(ci, "build")).containsEntry("needs", "contract-baseline");
    assertThat(map(baseline.get("outputs")))
        .isEqualTo(Map.of("commit", "${{ steps.baseline.outputs.commit }}"));
    assertThat(baseline).doesNotContainKey("needs");
    for (String job : List.of("contract-baseline", "build")) {
      assertThat(stepsUsing(ci, job, "actions/checkout"))
          .singleElement()
          .satisfies(step -> assertThat(map(step.get("with"))).containsEntry("fetch-depth", 0));
    }
    assertThat(steps(ci, "contract-baseline")).hasSize(2);
    Map<String, Object> script = steps(ci, "contract-baseline").getLast();
    assertThat(script)
        .containsEntry("id", "baseline")
        .containsEntry("run", "./scripts/contract-baseline.sh >> \"$GITHUB_OUTPUT\"");
    assertThat(map(script.get("env")))
        .isEqualTo(
            Map.of(
                "GH_TOKEN",
                TOKEN_ON_PUSH,
                "CONTRACT_COMPARED_SINCE",
                "4979c976037fd69647efeeb52d1faeee95d50128"));
  }

  /** O commit anterior ao push pode ter reprovado, ou nem ter sido comparado. */
  @Test
  void theCommitBeforeThePushIsNeverTheReference() throws IOException {
    assertThat(Files.readString(WorkflowFiles.ROOT.resolve(".github/workflows/ci.yml")))
        .doesNotContain("event.before");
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
    int gitleaks = runs.indexOf(GITLEAKS_COMMAND);
    int maven = indexOf(runs, "./mvnw");
    assertThat(gitleaks).isNotNegative().isLessThan(maven);
    assertThat(mavenStep(ci, "build", GITLEAKS_COMMAND)).containsOnlyKeys("name", "run");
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
  void everyMavenJobRetriesTheRepositoryWithTheSameSettings() throws IOException {
    assertSameRetrySettings(load("ci.yml"));
  }

  /** Um -DskipITs fora da linha de comando desligaria os testes de integração sem falhar nada. */
  @Test
  void noMavenOptionComesFromOutsideTheCommands() throws IOException {
    Map<Object, Object> ci = load("ci.yml");

    assertThat(ci).doesNotContainKey("defaults");
    assertThat(map(ci.get("env")))
        .containsOnlyKeys("GITLEAKS_VERSION", "GITLEAKS_SHA256", MAVEN_ARGS)
        .containsEntry(MAVEN_ARGS, RETRY_SETTINGS);
    for (String name : map(ci.get("jobs")).keySet()) {
      assertThat(job(ci, name)).as(name).doesNotContainKeys("env", "defaults", "container");
      assertThat(runs(ci, name)).as(name).noneMatch(run -> run.contains("GITHUB_ENV"));
    }
    assertThat(mavenStep(ci, "build", BUILD_COMMAND)).containsOnlyKeys("name", "run");
    assertThat(mavenStep(ci, "outbox-stress", STRESS_COMMAND)).containsOnlyKeys("name", "run");
    for (String run : runs(ci, "local-environment")) {
      if (!run.equals(COMPOSE_DOWN)) {
        assertThat(mavenStep(ci, "local-environment", run)).containsOnlyKeys("name", "run");
      }
    }
    assertThat(map(mavenStep(ci, "jdk21-rejected", JDK21_COMMAND).get("env")))
        .containsOnlyKeys("JAVA21_HOME");
    for (String file : List.of("maven.config", "jvm.config", "extensions.xml")) {
      assertThat(WorkflowFiles.ROOT.resolve(".mvn").resolve(file)).doesNotExist();
    }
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
    assertCacheFallsBackAndOnlyTheBuildSavesIt(load("ci.yml"));
  }

  @Test
  void cacheCheckFailsWithoutTheFallbackKey() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    Map<String, Object> with = cacheWith(ci, "build", "actions/cache");
    with.remove("restore-keys");

    assertThatThrownBy(() -> assertCacheFallsBackAndOnlyTheBuildSavesIt(ci))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  void cacheCheckFailsWhenTheJdk21JobUsesAnotherKey() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    Map<String, Object> with = cacheWith(ci, "jdk21-rejected", "actions/cache/restore");
    with.put("key", with.get("key") + "-jdk21");

    assertThatThrownBy(() -> assertCacheFallsBackAndOnlyTheBuildSavesIt(ci))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  void cacheCheckFailsWhenTheJdk21JobCanSaveTheCache() throws IOException {
    Map<Object, Object> ci = load("ci.yml");
    stepsUsing(ci, "jdk21-rejected", "actions/cache/restore")
        .forEach(step -> step.put("uses", step.get("uses").toString().replace("/restore@", "@")));

    assertThatThrownBy(() -> assertCacheFallsBackAndOnlyTheBuildSavesIt(ci))
        .isInstanceOf(AssertionError.class);
  }

  /**
   * O valor efetivo de {@code MAVEN_ARGS} no passo do Maven de cada job (o do passo, senão o do
   * job, senão o do workflow) é o mesmo nos quatro jobs e traz as duas propriedades de repetição. O
   * valor fica declarado no workflow, uma vez.
   */
  private static void assertSameRetrySettings(Map<Object, Object> ci) {
    String declared = String.valueOf(map(ci.get("env")).get(MAVEN_ARGS));
    String build = effectiveEnv(ci, "build", mavenStep(ci, "build", BUILD_COMMAND), MAVEN_ARGS);
    String stress =
        effectiveEnv(
            ci, "outbox-stress", mavenStep(ci, "outbox-stress", STRESS_COMMAND), MAVEN_ARGS);
    String compose =
        effectiveEnv(
            ci,
            "local-environment",
            mavenStep(ci, "local-environment", COMPOSE_COMMAND),
            MAVEN_ARGS);
    String jdk21 =
        effectiveEnv(
            ci, "jdk21-rejected", mavenStep(ci, "jdk21-rejected", JDK21_COMMAND), MAVEN_ARGS);

    for (String property : RETRY_PROPERTIES) {
      assertThat(declared).as("workflow env").containsPattern(property + "=\\d+");
      assertThat(build).as("build step").containsPattern(property + "=\\d+");
    }
    assertThat(build).as("build step").isEqualTo(declared);
    assertThat(stress).as("stress step").isEqualTo(build);
    assertThat(compose).as("compose step").isEqualTo(build);
    assertThat(jdk21).as("jdk21 step").isEqualTo(build);
  }

  /**
   * O build restaura e salva o cache do Maven com uma chave de reserva por prefixo. Os outros jobs
   * do Maven só restauram (nunca salvam um cache parcial) e usam o mesmo caminho, a mesma chave e a
   * mesma reserva; o do JDK 21 roda depois do build. Nenhum liga o cache do setup-java, que não tem
   * reserva.
   */
  private static void assertCacheFallsBackAndOnlyTheBuildSavesIt(Map<Object, Object> ci) {
    Map<String, Object> build = cacheWith(ci, "build", "actions/cache");

    String key = String.valueOf(build.get("key"));
    String fallback = String.valueOf(build.get("restore-keys")).strip();
    assertThat(String.valueOf(build.get("path"))).contains("~/.m2/repository");
    assertThat(key).contains("hashFiles(").contains("pom.xml");
    assertThat(fallback).isNotBlank().doesNotContain("hashFiles(");
    assertThat(key).startsWith(fallback);
    for (String job : List.of("outbox-stress", "local-environment", "jdk21-rejected")) {
      assertThat(cacheWith(ci, job, "actions/cache/restore"))
          .containsEntry("path", build.get("path"))
          .containsEntry("key", build.get("key"))
          .containsEntry("restore-keys", build.get("restore-keys"));
      assertThat(stepsUsing(ci, job, "actions/cache")).isEmpty();
    }
    assertThat(map(map(ci.get("jobs")).get("jdk21-rejected")).get("needs")).isEqualTo("build");
    for (String job : List.of("build", "outbox-stress", "local-environment", "jdk21-rejected")) {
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
          assertThat(step.get("run").toString())
              .contains("./scripts/scan-forbidden-terms.sh \"$list\"");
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
