package io.github.okeimind;

import static io.github.okeimind.WorkflowFiles.job;
import static io.github.okeimind.WorkflowFiles.load;
import static io.github.okeimind.WorkflowFiles.map;
import static io.github.okeimind.WorkflowFiles.steps;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.CappedCommand.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.expression.MapAccessor;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;

/**
 * O passo da varredura do forbidden-terms.yml, rodado de verdade num repositório git temporário,
 * com a lista de um termo gerado no teste. A expressão do workflow é avaliada com os dados de cada
 * evento do GitHub, então o teste vê a decisão inteira: o evento, o segredo e a saída do passo.
 */
class ForbiddenTermsWorkflowTest {

  private static final String ORIGINAL = "Okeimind/okei-backend";
  private static final String FORK = "outra-conta/okei-backend";
  private static final String SECRET = "OKEI_FORBIDDEN_TERMS";
  private static final String REQUIRED = "SECRET_REQUIRED";

  /** Um evento do GitHub: onde o workflow roda e, no pull request, de onde vem o ramo. */
  enum Event {
    PUSH(ORIGINAL, "push", null, true),
    PULL_REQUEST_OF_THE_REPOSITORY(ORIGINAL, "pull_request", ORIGINAL, true),
    PULL_REQUEST_FROM_A_FORK(ORIGINAL, "pull_request", FORK, false),
    PULL_REQUEST_FROM_A_DELETED_FORK(ORIGINAL, "pull_request", null, false),
    PUSH_IN_A_FORK(FORK, "push", null, false),
    PULL_REQUEST_INSIDE_A_FORK(FORK, "pull_request", FORK, false);

    private final String repository;
    private final String name;
    private final String head;
    private final boolean hasSecret;

    Event(String repository, String name, String head, boolean hasSecret) {
      this.repository = repository;
      this.name = name;
      this.head = head;
      this.hasSecret = hasSecret;
    }

    /** O contexto {@code github} do workflow; o que o evento não traz é nulo, como no GitHub. */
    private Map<String, Object> github() {
      Map<String, Object> pullRequest = new HashMap<>();
      if (name.equals("pull_request")) {
        Map<String, Object> source = new HashMap<>();
        source.put("repo", head == null ? null : Map.of("full_name", head));
        pullRequest.put("head", source);
      }
      Map<String, Object> event = new HashMap<>();
      event.put("pull_request", pullRequest.isEmpty() ? null : pullRequest);
      return Map.of("repository", repository, "event_name", name, "event", event);
    }
  }

  @TempDir private Path repo;
  @TempDir private Path outside;

  private HookTestRepository git;
  private Map<String, Object> step;

  @BeforeEach
  void readTheStep() throws Exception {
    git = HookTestRepository.create(repo, outside);
    Files.createSymbolicLink(repo.resolve("scripts"), HookTestRepository.scripts());
    step =
        steps(load("forbidden-terms.yml"), "scan").stream()
            .filter(candidate -> candidate.containsKey("run"))
            .reduce((first, second) -> {
              throw new AssertionError("mais de um comando no job da varredura");
            })
            .orElseThrow();
  }

  /**
   * O valor da expressão para o evento. A forma usada no workflow (igualdade, {@code &&}, {@code
   * ||} e caminhos do contexto) é a mesma do SpEL; o {@code ?.} faz o caminho que falta valer nulo,
   * como no GitHub.
   */
  private static String evaluate(String expression, Event event) {
    assertThat(expression).startsWith("${{").endsWith("}}");
    String body = expression.substring(3, expression.length() - 2).strip().replace(".", "?.");
    StandardEvaluationContext context =
        new StandardEvaluationContext(Map.of("github", event.github()));
    context.addPropertyAccessor(new MapAccessor());
    return String.valueOf(
        new SpelExpressionParser().parseExpression(body).getValue(context, Boolean.class));
  }

  private Result run(Event event, String secret) throws Exception {
    Map<String, Object> declared = map(step.get("env"));
    assertThat(declared).containsOnlyKeys(SECRET, REQUIRED);
    assertThat(declared).containsEntry(SECRET, "${{ secrets.OKEI_FORBIDDEN_TERMS }}");
    return git.run(
        List.of("bash", "-e", "-c", step.get("run").toString()),
        Map.of(
            SECRET,
            secret,
            REQUIRED,
            evaluate(declared.get(REQUIRED).toString(), event),
            "RUNNER_TEMP",
            outside.toString()));
  }

  private String list() {
    return "# lista de teste\n\n" + git.term() + "\n";
  }

  static Stream<String> secretsWithoutTerms() {
    return Stream.of("", " ", " \t \n\n  ", "\r\n", "# só um comentário", "  # um\n\n# outro\n");
  }

  @ParameterizedTest
  @EnumSource(Event.class)
  void withoutTermsTheStepFailsWhereTheSecretExistsAndOnlyWarnsWhereItDoesNot(Event event)
      throws Exception {
    for (String secret : secretsWithoutTerms().toList()) {
      Result result = run(event, secret);

      assertThat(result.exitCode()).as(result.output()).isEqualTo(event.hasSecret ? 1 : 0);
      assertThat(result.output().lines())
          .singleElement()
          .asString()
          .startsWith(event.hasSecret ? "::error::" : "::warning::")
          .contains(SECRET)
          .doesNotContain("comentário", "# um");
    }
  }

  @ParameterizedTest
  @EnumSource(Event.class)
  void withTheListTheScanRunsInEveryEvent(Event event) throws Exception {
    Result clean = run(event, list());
    assertThat(clean.exitCode()).as(clean.output()).isZero();
    assertThat(clean.output()).contains("Nenhum termo proibido encontrado.");

    assertThat(git.run(List.of("git", "branch", "tema-" + git.term())).exitCode()).isZero();
    Result found = run(event, list());
    assertThat(found.exitCode()).as(found.output()).isEqualTo(1);
    assertThat(found.output()).contains("refs: nome de branch ou de tag");
    assertThat(found.output()).doesNotContainIgnoringCase(git.term());
  }

  /** O arquivo com a lista não sobra no runner, com a varredura limpa ou com achado. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theTemporaryListIsDeleted(boolean finding) throws Exception {
    if (finding) {
      assertThat(git.run(List.of("git", "tag", git.term())).exitCode()).isZero();
    }

    assertThat(run(Event.PUSH, list()).exitCode()).isEqualTo(finding ? 1 : 0);

    try (Stream<Path> files = Files.list(outside)) {
      assertThat(files.map(file -> file.getFileName().toString()))
          .filteredOn(name -> name.startsWith("termos."))
          .containsExactly("termos.txt");
    }
  }

  /** Valor inesperado conta como repositório original: na dúvida, o passo reprova. */
  @ParameterizedTest
  @ValueSource(strings = {"", "true", "False", "null"})
  void onlyAnExplicitFalseTurnsTheFailureIntoAWarning(String required) throws Exception {
    Result result =
        git.run(
            List.of("bash", "-e", "-c", step.get("run").toString()),
            Map.of(SECRET, "", REQUIRED, required, "RUNNER_TEMP", outside.toString()));

    assertThat(result.exitCode()).as(result.output()).isEqualTo(1);
  }

  /** Um job ou um passo pulado não prova nada; a decisão fica dentro do passo. */
  @Test
  void noConditionSkipsTheScan() throws IOException {
    Map<Object, Object> workflow = load("forbidden-terms.yml");

    assertThat(job(workflow, "scan")).doesNotContainKeys("if", "needs", "continue-on-error");
    for (Map<String, Object> each : steps(workflow, "scan")) {
      assertThat(each).doesNotContainKeys("if", "continue-on-error", "shell");
    }
  }

  /**
   * O segredo só é lido pelo teste da lista vazia e pela gravação no arquivo temporário. Nenhum
   * comando liga o rastro do shell nem mostra o arquivo.
   */
  @Test
  void noCommandCanPrintTheList() throws IOException {
    Map<Object, Object> workflow = load("forbidden-terms.yml");
    String text =
        Files.readString(WorkflowFiles.ROOT.resolve(".github/workflows/forbidden-terms.yml"));

    assertThat(text).containsOnlyOnce("secrets.");
    assertThat(workflow).doesNotContainKeys("env", "defaults");
    assertThat(job(workflow, "scan")).doesNotContainKeys("env", "defaults");
    String run = step.get("run").toString();
    assertThat(run.lines().map(String::strip).filter(line -> line.contains("$" + SECRET)))
        .containsExactly(
            "if ! grep -qvE '^[[:space:]]*(#|$)' <<< \"$OKEI_FORBIDDEN_TERMS\"; then",
            "printf '%s\\n' \"$OKEI_FORBIDDEN_TERMS\" > \"$list\"");
    assertThat(run).doesNotContain("${" + SECRET).doesNotContainPattern("printenv|\\benv\\b");
    assertThat(run.lines().map(String::strip).filter(line -> line.contains("$list")))
        .containsExactly(
            "trap 'rm -f \"$list\"' EXIT",
            "printf '%s\\n' \"$OKEI_FORBIDDEN_TERMS\" > \"$list\"",
            "./scripts/scan-forbidden-terms.sh \"$list\"");
    for (String name : map(workflow.get("jobs")).keySet()) {
      for (String command : WorkflowFiles.runs(workflow, name)) {
        assertThat(command)
            .doesNotContainPattern("set\\s+-[a-z]*[xv]")
            .doesNotContain("xtrace", "verbose", "bash -x");
      }
    }
  }
}
