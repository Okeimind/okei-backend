package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.HookTestRepository.Result;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * O scripts/ci-main-green.sh com um {@code gh} falso na frente do PATH, que devolve respostas
 * gravadas no formato da API do GitHub. Nenhum caso acessa a rede.
 */
class CiMainGreenScriptTest {

  private static final String REPO = "Okeimind/okei-backend";
  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
  private static final String OTHER = "89abcdef0123456789abcdef0123456789abcdef";
  private static final String BASELINE = "Referência do contrato";
  private static final String BUILD = "Build, licenças e segredos";
  private static final String STRESS = "Estresse do outbox";
  private static final String JDK21 = "Build recusa o JDK 21";
  private static final String RESULT = "Resultado do CI";
  private static final String ATTRIBUTION = "Atribuição a IA no histórico";
  private static final String TERMS = "Varredura de termos proibidos";

  /** Texto gerado que o gh falso escreve na saída de erro quando falha, no lugar de um token. */
  private final String canary = "canario" + UUID.randomUUID().toString().replace("-", "");

  @TempDir private Path dir;

  private Map<String, String> extraEnv = Map.of();

  @BeforeEach
  void everythingGreen() throws IOException {
    Path gh = dir.resolve("gh");
    Files.writeString(
        gh,
        """
        #!/usr/bin/env bash
        echo "$2" >> "$FAKE_DIR/calls"
        echo "${*:3}" >> "$FAKE_DIR/options"
        case "$2" in
          */git/commits/*) file=commit ;;
          */workflows/ci.yml/runs*) file=ci-runs ;;
          */workflows/forbidden-terms.yml/runs*) file=terms-runs ;;
          */runs/11/jobs*) file=ci-jobs ;;
          */runs/12/jobs*) file=ci-jobs-12 ;;
          */runs/21/jobs*) file=terms-jobs ;;
          *) file=unknown ;;
        esac
        if ! cat "$FAKE_DIR/$file.json" 2>/dev/null; then
          echo "Authorization: token $FAKE_CANARY" >&2
          exit 1
        fi
        """);
    assertThat(gh.toFile().setExecutable(true)).isTrue();
    record("commit", "{\"sha\": \"" + SHA + "\"}");
    record("ci-runs", runs(mainRun(11, "completed", "success")));
    record("ci-jobs", greenCiJobs());
    record("terms-runs", runs(mainRun(21, "completed", "success")));
    record("terms-jobs", jobs(job(ATTRIBUTION, "success"), job(TERMS, "success")));
  }

  private void record(String name, String json) throws IOException {
    Files.writeString(dir.resolve(name + ".json"), json, StandardCharsets.UTF_8);
  }

  private static String greenCiJobs() {
    return jobs(
        job(BASELINE, "success"),
        job(BUILD, "success"),
        job(STRESS, "success"),
        job(JDK21, "success"),
        job(RESULT, "success"));
  }

  private static String quoted(String conclusion) {
    return conclusion == null ? "null" : "\"" + conclusion + "\"";
  }

  private static String run(int id, String event, String branch, String status, String conclusion) {
    return """
    {"id": %d, "run_number": %d, "event": "%s", "head_branch": "%s", "status": "%s",
     "conclusion": %s, "head_sha": "%s", "repository": {"full_name": "%s"}}\
    """
        .formatted(id, id, event, branch, status, quoted(conclusion), SHA, REPO);
  }

  private static String mainRun(int id, String status, String conclusion) {
    return run(id, "push", "main", status, conclusion);
  }

  private static String runs(String... runs) {
    return "{\"total_count\": %d, \"workflow_runs\": [%s]}"
        .formatted(runs.length, String.join(",", runs));
  }

  private static String job(String name, int attempt, String status, String conclusion) {
    return """
    {"id": %d, "run_attempt": %d, "name": "%s", "status": "%s", "conclusion": %s,
     "head_sha": "%s"}\
    """
        .formatted(100 + attempt, attempt, name, status, quoted(conclusion), SHA);
  }

  private static String job(String name, String conclusion) {
    return job(name, 1, "completed", conclusion);
  }

  private static String jobs(String... jobs) {
    return "{\"total_count\": %d, \"jobs\": [%s]}".formatted(jobs.length, String.join(",", jobs));
  }

  private Result check(String... arguments) throws Exception {
    List<String> command = new ArrayList<>();
    command.add("bash");
    command.add(HookTestRepository.scripts().resolve("ci-main-green.sh").toString());
    command.addAll(List.of(arguments));
    ProcessBuilder builder = new ProcessBuilder(command);
    builder.redirectErrorStream(true);
    builder.environment().put("FAKE_DIR", dir.toString());
    builder.environment().put("FAKE_CANARY", canary);
    builder.environment().putAll(extraEnv);
    builder
        .environment()
        .merge("PATH", dir.toString(), (path, fake) -> fake + File.pathSeparator + path);
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
    assertThat(output).doesNotContain(canary);
    return new Result(process.exitValue(), output);
  }

  private void assertExit(int exitCode, String... messages) throws Exception {
    Result result = check(SHA);
    assertThat(result.exitCode()).as(result.output()).isEqualTo(exitCode);
    assertThat(result.output()).contains(messages);
  }

  @Test
  void everyJobInSuccessIsGreen() throws Exception {
    assertExit(0, "VERDE: " + REPO + " " + SHA);
    String api = "repos/" + REPO + "/";
    assertThat(Files.readAllLines(dir.resolve("calls")))
        .containsExactly(
            api + "git/commits/" + SHA,
            api + "actions/workflows/ci.yml/runs?head_sha=" + SHA + "&per_page=100",
            api + "actions/runs/11/jobs?filter=all&per_page=100",
            api + "actions/workflows/forbidden-terms.yml/runs?head_sha=" + SHA + "&per_page=100",
            api + "actions/runs/21/jobs?filter=all&per_page=100");
  }

  /** O repositório e o servidor não vêm do ambiente: o gh leria GH_REPO e GH_HOST. */
  @Test
  void theRepositoryDoesNotComeFromTheEnvironment() throws Exception {
    extraEnv = Map.of("GH_REPO", "outra/copia", "GH_HOST", "git.example.com");

    assertExit(0, "VERDE: " + REPO + " " + SHA);
    assertThat(Files.readAllLines(dir.resolve("calls")))
        .allSatisfy(call -> assertThat(call).startsWith("repos/" + REPO + "/"));
    assertThat(Files.readAllLines(dir.resolve("options"))).containsOnly("--hostname github.com");
  }

  @Test
  void aCommitAnsweredWithAnotherShaIsAnError() throws Exception {
    record("commit", "{\"sha\": \"" + OTHER + "\"}");

    assertExit(3, "outro commit");
  }

  /** A resposta de cada consulta precisa ser do commit pedido, mesmo que só um item destoe. */
  @ParameterizedTest
  @ValueSource(strings = {"ci-runs", "ci-jobs", "terms-runs", "terms-jobs"})
  void anAnswerAboutAnotherCommitIsAnError(String file) throws Exception {
    String green = Files.readString(dir.resolve(file + ".json"));
    record(file, green.replaceFirst(SHA, OTHER));
    assertExit(3, "resposta inesperada");

    record(file, green.replace("\"head_sha\": \"" + SHA + "\"", "\"head_sha\": null"));
    assertExit(3, "resposta inesperada");
  }

  @Test
  void aRunOfAnotherRepositoryIsAnError() throws Exception {
    record("ci-runs", runs(mainRun(11, "completed", "success")).replace(REPO, "outra/copia"));

    assertExit(3, "resposta inesperada");
  }

  @ParameterizedTest
  @ValueSource(strings = {"failure", "cancelled", "skipped", "timed_out"})
  void aStressJobThatDidNotSucceedIsRed(String conclusion) throws Exception {
    record("ci-runs", runs(mainRun(11, "completed", "failure")));
    record(
        "ci-jobs",
        jobs(
            job(BASELINE, "success"),
            job(BUILD, "success"),
            job(STRESS, conclusion),
            job(JDK21, "success"),
            job(RESULT, "failure")));

    assertExit(1, STRESS + ": " + conclusion, "VERMELHO");
  }

  /** O GitHub dá success à execução com job pulado: a conclusão do job decide. */
  @Test
  void aSkippedJobIsRedEvenWhenTheRunSucceeded() throws Exception {
    record("ci-jobs", greenCiJobs().replace(job(STRESS, "success"), job(STRESS, "skipped")));

    assertExit(1, STRESS + ": skipped");
  }

  @ParameterizedTest
  @ValueSource(strings = {BASELINE, BUILD, STRESS, JDK21, RESULT})
  void aJobThatDidNotAppearIsNotGreen(String missing) throws Exception {
    List<String> present =
        new ArrayList<>(List.of(BASELINE, BUILD, STRESS, JDK21, RESULT))
            .stream()
                .filter(name -> !name.equals(missing))
                .map(name -> job(name, "success"))
                .toList();
    record("ci-jobs", jobs(present.toArray(String[]::new)));

    assertExit(2, missing + ": ausente", "SEM RESULTADO");
  }

  @Test
  void aJobOutsideTheListIsCheckedToo() throws Exception {
    record(
        "ci-jobs",
        greenCiJobs().replace("]}", "," + job("Outro", "skipped") + "]}").replace("5,", "6,"));

    assertExit(1, "Outro: skipped");
  }

  @ParameterizedTest
  @ValueSource(strings = {"queued", "in_progress", "waiting"})
  void aRunInProgressHasNoResult(String status) throws Exception {
    record("ci-runs", runs(mainRun(11, status, null)));

    assertExit(2, "em andamento (" + status + ")");
  }

  @Test
  void aRunCancelledBeforeItsJobsStartedIsRed() throws Exception {
    record("ci-runs", runs(mainRun(11, "completed", "cancelled")));

    assertExit(1, "execução 11: cancelled");
  }

  @ParameterizedTest
  @CsvSource({"failure, success, 0", "success, failure, 1", "success, cancelled, 1"})
  void onlyTheLastAttemptOfAJobCounts(String first, String last, int exitCode) throws Exception {
    record(
        "ci-jobs",
        jobs(
            job(STRESS, 2, "completed", last),
            job(BASELINE, "success"),
            job(BUILD, "success"),
            job(STRESS, 1, "completed", first),
            job(JDK21, "success"),
            job(RESULT, 1, "completed", first),
            job(RESULT, 2, "completed", last)));

    assertExit(exitCode, STRESS + ": " + last);
  }

  @Test
  void aCommitWithoutRunsHasNoResult() throws Exception {
    record("ci-runs", runs());
    record("terms-runs", runs());

    assertExit(2, "ci.yml: nenhuma execução", "forbidden-terms.yml: nenhuma execução");
  }

  @Test
  void theForbiddenTermsWorkflowCountsToo() throws Exception {
    record("terms-runs", runs(mainRun(21, "completed", "failure")));
    record("terms-jobs", jobs(job(ATTRIBUTION, "failure"), job(TERMS, "success")));

    assertExit(1, ATTRIBUTION + ": failure");
  }

  @Test
  void theForbiddenTermsWorkflowCannotBeMissing() throws Exception {
    record("terms-runs", runs());

    assertExit(2, "forbidden-terms.yml: nenhuma execução");
  }

  /** O pull request roda o estresse com o volume comum: ele mostra vermelho, e verde não basta. */
  @Test
  void aPullRequestRunShowsRedButIsNeverEnoughForGreen() throws Exception {
    record("ci-runs", runs(run(11, "pull_request", "outra", "completed", "success")));
    assertExit(2, "sem execução do push na main");

    record("ci-runs", runs(run(11, "pull_request", "outra", "completed", "failure")));
    record("ci-jobs", greenCiJobs().replace(job(STRESS, "success"), job(STRESS, "failure")));
    assertExit(1, STRESS + ": failure");
  }

  /** A branch de um fork também pode se chamar main, e push em outra branch não é a main. */
  @ParameterizedTest
  @CsvSource({"pull_request, main", "workflow_dispatch, main", "push, outra"})
  void onlyAPushToMainIsEnoughForGreen(String event, String branch) throws Exception {
    record("ci-runs", runs(run(11, event, branch, "completed", "success")));

    assertExit(2, "sem execução do push na main");
  }

  /** Uma nova tentativa de um job pode começar antes de a execução voltar a ficar em andamento. */
  @Test
  void aJobInProgressInACompletedRunHasNoResult() throws Exception {
    record(
        "ci-jobs",
        jobs(
            job(BASELINE, "success"),
            job(BUILD, "success"),
            job(STRESS, "success"),
            job(STRESS, 2, "in_progress", null),
            job(JDK21, "success"),
            job(RESULT, "success")));

    assertExit(2, STRESS + " em andamento (in_progress)");
  }

  @Test
  void theRunOfThePushToMainWinsOverTheOthers() throws Exception {
    record(
        "ci-runs",
        runs(
            run(12, "pull_request", "outra", "completed", "failure"),
            mainRun(11, "completed", "success")));

    assertExit(0, "VERDE");
  }

  @Test
  void theLatestPushRunOfTheCommitCounts() throws Exception {
    record(
        "ci-runs", runs(mainRun(12, "completed", "failure"), mainRun(11, "completed", "success")));
    record("ci-jobs-12", greenCiJobs().replace(job(BUILD, "success"), job(BUILD, "failure")));

    assertExit(1, BUILD + ": failure");
  }

  @Test
  void aFailedQueryIsAnErrorAndShowsNothingFromGh() throws Exception {
    for (String file : List.of("ci-jobs", "terms-runs", "ci-runs", "commit")) {
      Files.delete(dir.resolve(file + ".json"));
      assertExit(3, "ERRO:");
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"{}", "not json", "", "{\"total_count\": 2, \"workflow_runs\": [], \"jobs\": []}"})
  void anUnexpectedOrIncompleteAnswerIsAnError(String body) throws Exception {
    record("ci-runs", body);
    assertExit(3, "ERRO:");

    everythingGreen();
    record("ci-jobs", body);
    assertExit(3, "ERRO:");
  }

  @Test
  void anArgumentThatIsNotACommitIsAnErrorWithoutAnyQuery() throws Exception {
    for (String[] arguments :
        new String[][] {
          {},
          {"main"},
          {"../x"},
          {"abcdef1"},
          {SHA.substring(1)},
          {SHA + "0"},
          {SHA.toUpperCase(Locale.ROOT)},
          {SHA, SHA},
          {""}
        }) {
      assertThat(check(arguments).exitCode()).isEqualTo(3);
    }
    assertThat(dir.resolve("calls")).doesNotExist();
  }

  /** Um job renomeado ou novo no workflow precisa entrar na lista do script. */
  @Test
  void theScriptListsEveryJobOfBothWorkflows() throws Exception {
    String script = Files.readString(HookTestRepository.scripts().resolve("ci-main-green.sh"));
    assertThat(names(script, "CI_JOBS")).containsExactlyInAnyOrderElementsOf(jobNames("ci.yml"));
    assertThat(names(script, "TERMS_JOBS"))
        .containsExactlyInAnyOrderElementsOf(jobNames("forbidden-terms.yml"));
  }

  private static List<String> names(String script, String variable) {
    int start = script.indexOf("\n" + variable + "=\"") + variable.length() + 3;
    return script.substring(start, script.indexOf('"', start)).lines().toList();
  }

  private static List<String> jobNames(String workflow) throws IOException {
    return WorkflowFiles.map(WorkflowFiles.load(workflow).get("jobs")).values().stream()
        .map(job -> WorkflowFiles.map(job).get("name").toString())
        .toList();
  }
}
