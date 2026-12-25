package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.HookTestRepository.Result;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * O scripts/contract-baseline.sh num repositório git temporário, com um {@code gh} falso na frente
 * do PATH, que devolve respostas gravadas no formato da API do GitHub. Nenhum caso acessa a rede.
 *
 * <p>A main do teste tem, do mais antigo ao mais novo, um commit de antes da comparação, o commit
 * em que ela começou e três commits, o último deles o do push.
 */
class ContractBaselineScriptTest {

  private static final String REPO = "Okeimind/okei-backend";
  private static final String BUILD = "Build, licenças e segredos";
  private static final String BASELINE = "Referência do contrato";

  /** Texto gerado que o gh falso escreve na saída de erro quando falha, no lugar de um token. */
  private final String canary = "canario" + UUID.randomUUID().toString().replace("-", "");

  @TempDir private Path temporary;

  private Path dir;
  private Path answers;
  private String before;
  private String since;
  private String first;
  private String second;
  private String pushed;
  private int lastRun = 10;

  @BeforeEach
  void aMainWithThreeCommitsSinceTheComparisonStarted() throws Exception {
    dir = Files.createDirectory(temporary.resolve("repo"));
    answers = Files.createDirectory(temporary.resolve("answers"));
    Path gh = answers.resolve("gh");
    Files.writeString(
        gh,
        """
        #!/usr/bin/env bash
        echo "$2 ${*:3}" >> "$FAKE_DIR/calls"
        file="$(echo "$2" | sed -E 's#.*head_sha=([0-9a-f]+)&per_page=100$#runs-\\1#; s#.*/runs/([0-9]+)/jobs\\?.*#jobs-\\1#')"
        if [ -e "$FAKE_DIR/down" ] || ! cat "$FAKE_DIR/$file.json" 2>/dev/null; then
          echo "Authorization: token $FAKE_CANARY" >&2
          exit 1
        fi
        """);
    assertThat(gh.toFile().setExecutable(true)).isTrue();
    git("init", "-q", "-b", "main");
    before = commit("antes");
    since = commit("comparação");
    first = commit("primeiro");
    second = commit("segundo");
    pushed = commit("enviado");
  }

  // Preparo

  private String git(String... arguments) throws Exception {
    List<String> command = new ArrayList<>(List.of("git", "-c", "core.hooksPath="));
    command.addAll(List.of(arguments));
    Result result = run(command, Map.of());
    assertThat(result.exitCode()).as(result.output()).isZero();
    return result.output().strip();
  }

  /** Cria o commit na branch atual e grava que ele não teve execução. */
  private String commit(String message) throws Exception {
    git("commit", "-q", "--allow-empty", "-m", message);
    String sha = git("rev-parse", "HEAD");
    runs(sha);
    return sha;
  }

  private void record(String name, String json) throws IOException {
    Files.writeString(answers.resolve(name + ".json"), json, StandardCharsets.UTF_8);
  }

  private void runs(String sha, String... runs) throws IOException {
    record(
        "runs-" + sha,
        "{\"total_count\": %d, \"workflow_runs\": [%s]}"
            .formatted(runs.length, String.join(",", runs)));
  }

  private void jobs(int run, String... jobs) throws IOException {
    record(
        "jobs-" + run,
        "{\"total_count\": %d, \"jobs\": [%s]}".formatted(jobs.length, String.join(",", jobs)));
  }

  private static String quoted(String conclusion) {
    return conclusion == null ? "null" : "\"" + conclusion + "\"";
  }

  private static String run(
      int id, String sha, String event, String branch, String status, String conclusion) {
    return """
    {"id": %d, "run_number": %d, "event": "%s", "head_branch": "%s", "status": "%s",
     "conclusion": %s, "head_sha": "%s", "repository": {"full_name": "%s"}}\
    """
        .formatted(id, id, event, branch, status, quoted(conclusion), sha, REPO);
  }

  private static String job(
      String sha, String name, int attempt, String status, String conclusion) {
    return """
    {"id": %d, "run_attempt": %d, "name": "%s", "status": "%s", "conclusion": %s,
     "head_sha": "%s"}\
    """
        .formatted(100 + attempt, attempt, name, status, quoted(conclusion), sha);
  }

  private static String done(String sha, String name, String conclusion) {
    return job(sha, name, 1, "completed", conclusion);
  }

  /** Uma execução do push do commit na main, com os dois jobs em success. Devolve o id. */
  private int runOfMain(String sha, String status, String conclusion) throws IOException {
    int id = ++lastRun;
    runs(sha, run(id, sha, "push", "main", status, conclusion));
    jobs(id, done(sha, BASELINE, "success"), done(sha, BUILD, "success"));
    return id;
  }

  private int green(String sha) throws IOException {
    return runOfMain(sha, "completed", "success");
  }

  private Result choose(Map<String, String> changes) throws Exception {
    Map<String, String> env = new HashMap<>();
    env.put("GITHUB_EVENT_NAME", "push");
    env.put("GITHUB_REF", "refs/heads/main");
    env.put("GITHUB_SHA", pushed);
    env.put("GITHUB_BASE_REF", "");
    env.put("CONTRACT_COMPARED_SINCE", since);
    env.putAll(changes);
    if (!env.containsKey("GITHUB_EVENT_PATH")) {
      Result parent = run(List.of("git", "rev-parse", env.get("GITHUB_SHA") + "^"), Map.of());
      env.put(
          "GITHUB_EVENT_PATH",
          event(parent.exitCode() == 0 ? parent.output().strip() : before, "false"));
    }
    Result result =
        run(
            List.of(
                "bash", HookTestRepository.scripts().resolve("contract-baseline.sh").toString()),
            env);
    assertThat(result.output()).doesNotContain(canary);
    return result;
  }

  /** Grava o evento do push, com o commit que a branch tinha antes, e devolve o arquivo. */
  private String event(String previous, String forced) throws IOException {
    return event("{\"before\": \"%s\", \"forced\": %s}".formatted(previous, forced));
  }

  private String event(String json) throws IOException {
    return Files.writeString(temporary.resolve("event.json"), json).toString();
  }

  private Result run(List<String> command, Map<String, String> extra) throws Exception {
    ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile());
    builder.redirectErrorStream(true);
    Map<String, String> env = builder.environment();
    env.keySet().removeIf(name -> name.startsWith("GIT_") || name.startsWith("GITHUB_"));
    env.put("GIT_CONFIG_GLOBAL", temporary.resolve("gitconfig-vazio").toString());
    env.put("GIT_CONFIG_NOSYSTEM", "1");
    for (String who : List.of("AUTHOR", "COMMITTER")) {
      env.put("GIT_" + who + "_NAME", "Teste");
      env.put("GIT_" + who + "_EMAIL", "teste@example.com");
    }
    env.put("FAKE_DIR", answers.toString());
    env.put("FAKE_CANARY", canary);
    env.merge("PATH", answers.toString(), (path, fake) -> fake + File.pathSeparator + path);
    env.putAll(extra);
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
    return new Result(process.exitValue(), output);
  }

  private void assertChosen(String sha) throws Exception {
    assertChosen(sha, Map.of());
  }

  private void assertChosen(String sha, Map<String, String> changes) throws Exception {
    Result result = choose(changes);
    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(result.output().lines().filter(line -> line.startsWith("commit=")))
        .containsExactly("commit=" + sha);
  }

  private void assertFails(String message) throws Exception {
    assertFails(message, Map.of());
  }

  /** Sem a linha do commit, o build não tem com o que comparar nem por engano. */
  private void assertFails(String message, Map<String, String> changes) throws Exception {
    Result result = choose(changes);
    assertThat(result.exitCode()).as(result.output()).isEqualTo(1);
    assertThat(result.output()).contains("ERRO: ", message).doesNotContain("commit=");
  }

  // Push na main

  @Test
  void theNearestGreenCommitIsChosenWithReadsOfOneRepository() throws Exception {
    green(first);
    int run = green(second);

    assertChosen(second);
    String api = "repos/" + REPO + "/actions/";
    assertThat(Files.readAllLines(answers.resolve("calls")))
        .containsExactly(
            api
                + "workflows/ci.yml/runs?head_sha="
                + second
                + "&per_page=100 --hostname github.com",
            api + "runs/" + run + "/jobs?filter=all&per_page=100 --hostname github.com");
  }

  /** O caso que motivou a regra: a quebra do push vermelho ainda aparece no seguinte. */
  @Test
  void aRedPushFollowedByAnotherIsNotTheReference() throws Exception {
    green(first);
    runOfMain(second, "completed", "failure");

    assertChosen(first);
  }

  @ParameterizedTest
  @ValueSource(strings = {"cancelled", "skipped", "timed_out", "neutral", "action_required"})
  void aRunThatDidNotSucceedDoesNotCount(String conclusion) throws Exception {
    green(first);
    runOfMain(second, "completed", conclusion);

    assertChosen(first);
  }

  /** O commit com [skip ci] não tem execução nenhuma. */
  @Test
  void aCommitWithoutRunsDoesNotCount() throws Exception {
    green(first);

    assertChosen(first);
  }

  @ParameterizedTest
  @ValueSource(strings = {"queued", "in_progress", "waiting"})
  void aRunInProgressDoesNotCount(String status) throws Exception {
    green(first);
    runOfMain(second, status, null);

    assertChosen(first);
  }

  /** O job que compara e o que escolhe a referência precisam ter terminado em success. */
  @ParameterizedTest
  @CsvSource({
    BUILD_CSV + ", skipped",
    BUILD_CSV + ", failure",
    BUILD_CSV + ", ",
    BASELINE + ", skipped",
    BASELINE + ", "
  })
  void aGreenRunWithoutTheComparisonDoesNotCount(String name, String conclusion) throws Exception {
    green(first);
    int run = green(second);
    String other = name.equals(BUILD) ? BASELINE : BUILD;
    Stream<String> jobs =
        conclusion == null
            ? Stream.of(done(second, other, "success"), done(second, "Outro", "success"))
            : Stream.of(done(second, other, "success"), done(second, name, conclusion));
    jobs(run, jobs.toArray(String[]::new));

    assertChosen(first);
  }

  private static final String BUILD_CSV = "'" + BUILD + "'";

  @ParameterizedTest
  @CsvSource({"failure, success, true", "success, failure, false"})
  void onlyTheLastAttemptOfTheComparisonCounts(String old, String last, boolean counts)
      throws Exception {
    green(first);
    int run = green(second);
    jobs(
        run,
        job(second, BUILD, 2, "completed", last),
        job(second, BUILD, 1, "completed", old),
        done(second, BASELINE, "success"));

    assertChosen(counts ? second : first);
  }

  /** A nova tentativa do job pode começar antes de a execução voltar a ficar em andamento. */
  @Test
  void aComparisonInProgressInACompletedRunDoesNotCount() throws Exception {
    green(first);
    int run = green(second);
    jobs(
        run,
        done(second, BUILD, "success"),
        job(second, BUILD, 2, "in_progress", null),
        done(second, BASELINE, "success"));

    assertChosen(first);
  }

  @ParameterizedTest
  @CsvSource({"pull_request, main", "workflow_dispatch, main", "push, outra"})
  void onlyAPushToMainCounts(String event, String branch) throws Exception {
    green(first);
    int run = green(second);
    runs(second, run(run, second, event, branch, "completed", "success"));

    assertChosen(first);
  }

  @Test
  void theLatestPushRunOfTheCommitCounts() throws Exception {
    green(first);
    green(second);
    runs(
        second,
        run(31, second, "push", "main", "completed", "failure"),
        run(30, second, "push", "main", "completed", "success"));
    jobs(30, done(second, BASELINE, "success"), done(second, BUILD, "success"));

    assertChosen(first);
  }

  /**
   * Rodar de novo uma execução antiga compara com o que veio antes dela, e não com a main de hoje.
   */
  @Test
  void aNewAttemptOfAnOldRunLooksOnlyAtItsOwnAncestors() throws Exception {
    green(first);
    green(second);
    green(pushed);

    assertChosen(first, Map.of("GITHUB_SHA", second));
  }

  /** O commit de uma branch juntada à main pode ter tido o próprio push, mas não era a main. */
  @Test
  void onlyTheFirstParentsAreLookedAt() throws Exception {
    green(second);
    git("checkout", "-q", "-b", "outra", first);
    String merged = commit("da branch");
    green(merged);
    git("checkout", "-q", "main");
    git("merge", "-q", "--no-ff", "-m", "merge", "outra");
    String merge = git("rev-parse", "HEAD");
    green(merge);
    String last = commit("depois do merge");
    runs(merge);
    runs(pushed);

    assertChosen(second, Map.of("GITHUB_SHA", last));
    assertThat(Files.readString(answers.resolve("calls"))).doesNotContain(merged);
  }

  /**
   * Num clone como o do CI, feito depois do push forçado: o commit que a main tinha antes, verde,
   * não veio, e o verde mais antigo não pode ficar no lugar dele em silêncio.
   */
  @Test
  void aForcedPushThatDroppedTheCommitBeforeItFails() throws Exception {
    green(first);
    green(second);
    green(pushed);
    Path origin = temporary.resolve("origin.git");
    git("init", "-q", "--bare", "-b", "main", origin.toString());
    git("push", "-q", origin.toUri().toString(), "main");
    git("reset", "-q", "--hard", first);
    String rewritten = commit("reescrito");
    git("push", "-q", "--force", origin.toUri().toString(), "main");
    Path clone = temporary.resolve("clone");
    git("clone", "-q", origin.toUri().toString(), clone.toString());
    dir = clone;
    assertThat(run(List.of("git", "cat-file", "-e", pushed), Map.of()).exitCode()).isNotZero();

    for (String forced : List.of("true", "false")) {
      assertFails(
          "push forçado na main: o commit anterior, " + pushed,
          Map.of("GITHUB_SHA", rewritten, "GITHUB_EVENT_PATH", event(pushed, forced)));
    }
    assertThat(
            choose(Map.of("GITHUB_SHA", rewritten, "GITHUB_EVENT_PATH", event(pushed, "true")))
                .output())
        .contains("git merge " + pushed);
    assertThat(answers.resolve("calls")).doesNotExist();
  }

  /** O commit anterior ainda está no clone, por outra branch, mas não na história do novo. */
  @Test
  void aCommitBeforeThePushOutsideTheHistoryOfTheNewOneFails() throws Exception {
    green(first);
    git("branch", "guardada", pushed);
    git("reset", "-q", "--hard", second);
    String rewritten = commit("reescrito");

    assertFails(
        "push forçado na main",
        Map.of("GITHUB_SHA", rewritten, "GITHUB_EVENT_PATH", event(pushed, "false")));
  }

  @Test
  void anEventMarkedAsForcedFailsEvenWhenTheCommitBeforeItIsAnAncestor() throws Exception {
    green(second);

    assertFails("push forçado na main", Map.of("GITHUB_EVENT_PATH", event(second, "true")));
  }

  /** Depois do merge que a mensagem pede, o push normal volta a ter referência. */
  @Test
  void bringingTheDroppedCommitBackWithAMergeAllowsTheNextPush() throws Exception {
    green(first);
    git("reset", "-q", "--hard", first);
    String rewritten = commit("reescrito");
    git("merge", "-q", "--no-ff", "-m", "volta", pushed);
    String merge = git("rev-parse", "HEAD");

    assertChosen(
        first, Map.of("GITHUB_SHA", merge, "GITHUB_EVENT_PATH", event(rewritten, "false")));
  }

  /** A main de hoje já andou, até por um push forçado; o evento da execução antiga é o dela. */
  @Test
  void aNewAttemptOfAnOldRunIsNotTakenForAForcedPush() throws Exception {
    green(first);
    git("update-ref", "refs/remotes/origin/main", pushed);

    assertChosen(first, Map.of("GITHUB_SHA", second, "GITHUB_EVENT_PATH", event(first, "false")));
  }

  @Test
  void aPushEventThatDoesNotSayWhatCameBeforeFails() throws Exception {
    green(second);

    for (String json :
        List.of(
            "",
            "{}",
            "not json",
            "{\"before\": \"" + second + "\"}",
            "{\"before\": \"" + second + "\", \"forced\": null}",
            "{\"forced\": false}")) {
      assertFails("o evento do push não diz", Map.of("GITHUB_EVENT_PATH", event(json)));
    }
    assertFails("o evento do push não diz", Map.of("GITHUB_EVENT_PATH", ""));
    assertFails("não é um SHA", Map.of("GITHUB_EVENT_PATH", event("--all", "false")));
    assertFails(
        "push forçado na main", Map.of("GITHUB_EVENT_PATH", event("0".repeat(40), "false")));
  }

  @Test
  void withoutAnyGreenTheReferenceIsTheCommitWhereTheComparisonStarted() throws Exception {
    runOfMain(second, "completed", "failure");

    assertChosen(since);
  }

  /** O verde mais antigo nunca foi comparado, mesmo com jobs do mesmo nome. */
  @Test
  void theSearchNeverGoesPastTheCommitWhereTheComparisonStarted() throws Exception {
    green(before);
    runOfMain(since, "completed", "failure");

    assertChosen(since);
    assertThat(Files.readString(answers.resolve("calls"))).doesNotContain(before, since);
  }

  @Test
  void aHistoryWithoutTheCommitWhereTheComparisonStartedFails() throws Exception {
    green(second);

    assertFails("não está entre os primeiros pais", Map.of("GITHUB_SHA", since));
    assertFails(
        "não está entre os primeiros pais", Map.of("CONTRACT_COMPARED_SINCE", "0".repeat(40)));
    assertFails("não existe no clone", Map.of("GITHUB_SHA", "1".repeat(40)));
    for (String invalid : List.of("", "main", since.substring(1), since + "0")) {
      assertFails("40 dígitos", Map.of("CONTRACT_COMPARED_SINCE", invalid));
    }
  }

  @Test
  void theApiOutOfReachFailsAndShowsNothingFromGh() throws Exception {
    int run = green(second);
    Files.delete(answers.resolve("jobs-" + run + ".json"));
    assertFails("não foi possível consultar os jobs");

    Files.createFile(answers.resolve("down"));
    assertFails("não foi possível consultar as execuções");
  }

  /** Nem com um verde mais antigo à mão: a resposta que não dá para ler não vira "sem verde". */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "{}",
        "[]",
        "not json",
        "{\"message\": \"rate limit\"}",
        "{\"workflow_runs\": [], \"jobs\": []}",
        "{\"total_count\": 2, \"workflow_runs\": [], \"jobs\": []}"
      })
  void anUnexpectedOrIncompleteAnswerFails(String body) throws Exception {
    green(first);
    int run = green(second);
    record("jobs-" + run, body);
    assertFails("jobs da execução " + run);

    record("runs-" + second, body);
    assertFails("execuções do commit " + second);
  }

  @Test
  void anAnswerAboutAnotherCommitOrWithoutAConclusionFails() throws Exception {
    green(first);
    int run = green(second);
    jobs(run, done(second, BASELINE, "success"), done(first, BUILD, "success"));
    assertFails("resposta inesperada nos jobs");
    jobs(run, done(second, BASELINE, "success"), done(second, BUILD, null));
    assertFails("resposta inesperada nos jobs");

    runs(second, run(run, first, "push", "main", "completed", "success"));
    assertFails("resposta inesperada nas execuções");
    runs(second, run(run, second, "push", "main", "completed", null));
    assertFails("resposta inesperada nas execuções");
    runs(
        second,
        run(run, second, "push", "main", "completed", "success").replace(REPO, "outra/copia"));
    assertFails("resposta inesperada nas execuções");
  }

  // Outros eventos

  @Test
  void aPullRequestUsesTheTargetBranchWithoutAnyQuery() throws Exception {
    git("update-ref", "refs/remotes/origin/main", second);
    Map<String, String> pullRequest =
        Map.of(
            "GITHUB_EVENT_NAME", "pull_request",
            "GITHUB_REF", "refs/pull/1/merge",
            "GITHUB_BASE_REF", "main");

    assertChosen(second, pullRequest);
    assertThat(answers.resolve("calls")).doesNotExist();

    git("update-ref", "-d", "refs/remotes/origin/main");
    assertFails("origin/main não existe", pullRequest);
  }

  @Test
  void aPushToAnotherBranchUsesTheCommitBeforeItOrTheMainWhenItIsNew() throws Exception {
    git("update-ref", "refs/remotes/origin/main", first);
    Path event = temporary.resolve("event.json");
    Map<String, String> push =
        Map.of("GITHUB_REF", "refs/heads/outra", "GITHUB_EVENT_PATH", event.toString());

    Files.writeString(event, "{\"before\": \"" + second + "\"}");
    assertChosen(second, push);
    Files.writeString(event, "{\"before\": \"" + "0".repeat(40) + "\"}");
    assertChosen(first, push);
    Files.writeString(event, "{\"before\": \"" + "1".repeat(40) + "\"}");
    assertFails("não existe no clone", push);
    Files.writeString(event, "{}");
    assertFails("não diz o commit anterior", push);
  }

  @Test
  void anotherEventFails() throws Exception {
    assertFails("evento sem referência", Map.of("GITHUB_EVENT_NAME", "schedule"));
    assertFails("evento sem referência", Map.of("GITHUB_REF", "refs/tags/v1"));
  }

  // O repositório de verdade

  /** O commit fixado no ci.yml é da história deste repositório e já tinha o contrato. */
  @Test
  void theCommitFixedInTheWorkflowIsInTheHistoryAndHasTheContract() throws Exception {
    String fixed =
        WorkflowFiles.map(
                WorkflowFiles.steps(WorkflowFiles.load("ci.yml"), "contract-baseline")
                    .getLast()
                    .get("env"))
            .get("CONTRACT_COMPARED_SINCE")
            .toString();
    String root = WorkflowFiles.ROOT.toString();

    assertThat(
            run(List.of("git", "-C", root, "merge-base", "--is-ancestor", fixed, "HEAD"), Map.of())
                .exitCode())
        .isZero();
    assertThat(
            run(
                    List.of("git", "-C", root, "cat-file", "-e", fixed + ":docs/api/openapi.yaml"),
                    Map.of())
                .exitCode())
        .isZero();
  }

  /** Um job renomeado no workflow precisa mudar no script. */
  @Test
  void theScriptNamesTheTwoJobsOfTheWorkflow() throws Exception {
    Map<Object, Object> ci = WorkflowFiles.load("ci.yml");
    assertThat(Files.readString(HookTestRepository.scripts().resolve("contract-baseline.sh")))
        .contains(
            "\nJOBS=\""
                + WorkflowFiles.job(ci, "build").get("name")
                + "\n"
                + WorkflowFiles.job(ci, "contract-baseline").get("name")
                + "\"\n");
  }
}
