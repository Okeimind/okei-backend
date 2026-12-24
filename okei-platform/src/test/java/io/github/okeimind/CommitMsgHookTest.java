package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.HookTestRepository.Result;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Exercita scripts/commit-msg.sh, instalado por scripts/install-hooks.sh junto com o pre-commit,
 * num repositório git temporário. Precisa de git e bash no PATH. Os casos de commit passam pelo
 * pre-commit antes e precisam também do gitleaks: sem ele são pulados, e com CI=true reprovam, como
 * o {@link PreCommitHookTest}. Os que chamam só o hook ou o script de regras rodam sem ele.
 *
 * <p>Os casos de atribuição a IA usam commits-isca: cada um tenta gravar uma linha que uma regra de
 * scripts/check-ai-attribution.sh precisa recusar, e os controles positivos trazem mensagens
 * normais que precisam passar, inclusive com IA dentro de outra palavra.
 */
class CommitMsgHookTest {

  @TempDir Path repo;
  @TempDir Path outside;

  private HookTestRepository git;
  private String term;

  @BeforeEach
  void createRepositoryWithHooks() throws Exception {
    HookTestRepository.requireOnPath("git");
    git = HookTestRepository.create(repo, outside);
    term = git.term();
    Files.writeString(repo.resolve("nota.txt"), "conteúdo neutro\n");
    assertThat(git.run(List.of("git", "add", "nota.txt")).exitCode()).isZero();
  }

  @Test
  void installsTheHookNextToThePreCommit() throws Exception {
    Path hooks = repo.resolve(".git/hooks");

    assertThat(hooks.resolve("commit-msg")).isSymbolicLink();
    assertThat(Files.readSymbolicLink(hooks.resolve("commit-msg")))
        .isEqualTo(HookTestRepository.scripts().resolve("commit-msg.sh"));
    assertThat(hooks.resolve("pre-commit")).isSymbolicLink();
  }

  @Test
  void blocksMessageWithForbiddenTermAndShowsOnlyTheFieldAndTheCount() throws Exception {
    String subject = "feat: incluir " + term.toUpperCase() + " no assunto";

    Result commit = commit(subject, "corpo neutro", "outra linha com " + term);

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output())
        .contains("commit-msg: termo proibido na mensagem (2 linha(s) com ocorrência)")
        .contains("commit-msg: commit bloqueado.")
        .doesNotContainIgnoringCase(term)
        .doesNotContain("no assunto")
        .doesNotContain("outra linha");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @Test
  void allowsMessageWithoutForbiddenTerm() throws Exception {
    Result commit = commit("feat: incluir nota", "corpo neutro");

    assertThat(commit.exitCode()).as(commit.output()).isZero();
    assertThat(git.lastCommitSubject()).isEqualTo("feat: incluir nota");
  }

  @Test
  void ignoresTheDiffBelowTheScissorsLineOfVerboseCommits() throws Exception {
    Path message = outside.resolve("mensagem.txt");
    Files.writeString(
        message,
        "feat: incluir nota\n\n"
            + "# ------------------------ >8 ------------------------\n"
            + "+linha do diff com "
            + term
            + "\n",
        StandardCharsets.UTF_8);

    Result hook = runHook(message, Map.of());

    assertThat(hook.exitCode()).as(hook.output()).isZero();
  }

  @Test
  void refusesWithoutTheVariable() throws Exception {
    Result hook = runHook(neutralMessage(), Map.of("OKEI_FORBIDDEN_TERMS_FILE", ""));

    assertThat(hook.exitCode()).isNotZero();
    assertThat(hook.output()).contains("commit-msg: defina OKEI_FORBIDDEN_TERMS_FILE");
  }

  @Test
  void refusesWithoutTheList() throws Exception {
    Map<String, String> missing =
        Map.of("OKEI_FORBIDDEN_TERMS_FILE", outside.resolve("ausente.txt").toString());

    Result hook = runHook(neutralMessage(), missing);

    assertThat(hook.exitCode()).isNotZero();
    assertThat(hook.output()).contains("commit-msg: não foi possível ler a lista");
  }

  @Test
  void refusesWithAnEmptyList() throws Exception {
    Path empty = outside.resolve("vazia.txt");
    Files.writeString(empty, "# só comentário\n\n");

    Result hook = runHook(neutralMessage(), Map.of("OKEI_FORBIDDEN_TERMS_FILE", empty.toString()));

    assertThat(hook.exitCode()).isNotZero();
    assertThat(hook.output()).contains("commit-msg: a lista apontada por");
  }

  static Stream<Arguments> attributionBaits() {
    String trailer = "trailer de IA";
    String phrase = "frase de autoria de IA";
    return Stream.of(
        Arguments.of("Co-Authored-By: Claude Opus <noreply@anthropic.com>", trailer),
        Arguments.of("co-authored-by: Anthropic Bot <bot@example.com>", trailer),
        Arguments.of("Co-authored-by: ChatGPT <chat@example.com>", trailer),
        Arguments.of("Co-authored-by: GPT-4o <bot@example.com>", trailer),
        Arguments.of("Co-authored-by: AI <ai@example.com>", trailer),
        Arguments.of("Co-authored-by: AI Assistant <assistant@example.com>", trailer),
        Arguments.of("Co-authored-by: Assistente IA <assistente@example.com>", trailer),
        Arguments.of("Co-authored-by: Assistente de IA <bot@example.com>", trailer),
        Arguments.of("Co-authored-by: Claude Opus 4.5 <claude@example.com>", trailer),
        Arguments.of("Co-authored-by: Fulano <fulano@mail.anthropic.com>", trailer),
        Arguments.of("- Assisted-by: Claude", trailer),
        Arguments.of("* Co-authored-by: Claude", trailer),
        Arguments.of("> Co-authored-by: Claude", trailer),
        Arguments.of("**Co-authored-by:** Claude", trailer),
        Arguments.of("Co-authored-by: C1aude", trailer),
        Arguments.of("Co-authored-by: C0pilot", trailer),
        Arguments.of("Co-authored-by: Cl\u0430ude", trailer),
        Arguments.of("Co-authored-by: Cl\u03B1ude", trailer),
        Arguments.of("CO-AUTHORED-BY: GitHub Copilot <copilot@example.com>", trailer),
        Arguments.of("Co-authored-by: Gemini <gemini@example.com>", trailer),
        Arguments.of("Co-authored-by: OpenAI Codex <bot@example.com>", trailer),
        Arguments.of("Helped-by: Cursor AI <bot@example.com>", trailer),
        Arguments.of("Assisted-by: Cursor IDE", trailer),
        Arguments.of("Generated-by: cursor.sh", trailer),
        Arguments.of("Co-authored-by: Agente <agente@cursor.com>", trailer),
        Arguments.of("Co-authored-by: Devin AI <bot@example.com>", trailer),
        Arguments.of("Co-authored-by: Agente <agente@devin.ai>", trailer),
        Arguments.of("Signed-off-by: Claude", trailer),
        Arguments.of("Assisted-by: Claude", trailer),
        Arguments.of("Assisted-by: Claude Code:claude-opus", trailer),
        Arguments.of("Generated-by: Claude", trailer),
        Arguments.of("Co-developed-by: Claude", trailer),
        Arguments.of("Claude-Session: 0123456789abcdef", trailer),
        Arguments.of("Co-Authored By: Claude", trailer),
        Arguments.of("Có-authored-by: Claude", trailer),
        Arguments.of("Co-authored-by: Cláude", trailer),
        Arguments.of("Co-authored-by: \u0421laude", trailer),
        Arguments.of("Co-authored-by: \uFF23laude", trailer),
        Arguments.of("Co-authored-by: Cla\u200Bude", trailer),
        Arguments.of("Co-authored-\u200Bby: Claude", trailer),
        Arguments.of("Generated with Claude Code", phrase),
        Arguments.of("generated by ChatGPT", phrase),
        Arguments.of("Gerado com IA", phrase),
        Arguments.of("GERADO POR Copilot", phrase),
        Arguments.of("Gerado pelo Claude Code", phrase),
        Arguments.of("Mensagem gerada por Claude", phrase),
        Arguments.of("Written by Claude", phrase),
        Arguments.of("Escrito com OpenAI Codex", phrase),
        Arguments.of("Feito com a ajuda do Gemini", phrase),
        Arguments.of("Criada pela OpenAI", phrase),
        Arguments.of("Created with Cursor IDE", phrase),
        Arguments.of("Made by Devin AI", phrase),
        Arguments.of("Made with AI", phrase),
        Arguments.of("Assisted by Claude", phrase),
        Arguments.of("Generated using Claude", phrase),
        Arguments.of("Gerado via Claude", phrase),
        Arguments.of("Escrito usando o Claude", phrase),
        Arguments.of("Desenvolvido com Claude", phrase),
        Arguments.of("Desenvolvida por Claude", phrase),
        Arguments.of("Com ajuda do Claude", phrase),
        Arguments.of("Generated with ClaudeCode", phrase),
        Arguments.of("Feito com GitHubCopilot", phrase),
        Arguments.of("Feito com ........ ------ Claude", phrase),
        Arguments.of("Authored by Claude", phrase),
        Arguments.of("Implementado pelo Claude", phrase),
        Arguments.of("Implemented by Claude", phrase),
        Arguments.of("Pair-programmed with Claude", phrase),
        Arguments.of("Claude escreveu este commit", phrase),
        Arguments.of("ClaudeCode gerou a mensagem", phrase),
        Arguments.of("Escrito com auxílio do Claude", phrase),
        Arguments.of("Gerado por um modelo de IA", phrase),
        Arguments.of("Signed-off-by: " + "x".repeat(4200) + "Claude", trailer),
        Arguments.of("Assisted-by: " + "x ".repeat(2100) + "Claude", trailer),
        Arguments.of("Co-authored-by: " + "x ".repeat(2100) + "AI <ai@example.com>", trailer),
        Arguments.of(
            "Co-authored-by: "
                + "x".repeat(4200)
                + " <209825114+claude[bot]@users.noreply.github.com>",
            trailer),
        Arguments.of("Sessão em https://claude.ai/code/abc", "link de IA"),
        Arguments.of("Ferramenta https://claude.com/claude-code", "link de IA"),
        Arguments.of("Veja www.anthropic.com/news", "link de IA"),
        Arguments.of("\uD83E\uDD16 assinado pela ferramenta", "emoji de robô"));
  }

  @ParameterizedTest
  @MethodSource("attributionBaits")
  void blocksAttributionToAiAndNamesOnlyTheRule(String bait, String rule) throws Exception {
    Result commit = commit("feat: incluir nota", "corpo neutro", "", bait);

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output())
        .contains("commit-msg: atribuição a IA na mensagem, regra " + rule + " (1 linha(s))")
        .contains("commit-msg: commit bloqueado.")
        .doesNotContain(bait)
        .doesNotContain("corpo neutro");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @Test
  void namesEveryRuleThatMatches() throws Exception {
    Result commit =
        commit(
            "feat: incluir nota",
            "\uD83E\uDD16 Generated with Claude Code",
            "",
            "Co-Authored-By: Claude <noreply@anthropic.com>");

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output())
        .contains("regra trailer de IA (1 linha(s))")
        .contains("regra frase de autoria de IA (1 linha(s))")
        .contains("regra link de IA (1 linha(s))")
        .contains("regra emoji de robô (1 linha(s))");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @Test
  void treatsALoneCarriageReturnAsALineBreak() throws Exception {
    Path message = outside.resolve("mensagem.txt");
    Files.writeString(
        message,
        "feat: incluir nota\r\rCo-authored-by: Claude <bot@example.com>\r",
        StandardCharsets.UTF_8);

    Result commit = git.run(List.of("git", "commit", "-F", message.toString()));

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("regra trailer de IA (1 linha(s))");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @ParameterizedTest
  @ValueSource(strings = {"-m", "-F", "--cleanup=whitespace"})
  void checksAttributionBelowTheScissorsLineBecauseGitMayKeepIt(String mode) throws Exception {
    String text =
        "feat: incluir nota\n\n"
            + "# ------------------------ >8 ------------------------\n"
            + "Co-authored-by: Claude <bot@example.com>\n";
    Path message = outside.resolve("mensagem.txt");
    Files.writeString(message, text, StandardCharsets.UTF_8);
    List<String> command =
        switch (mode) {
          case "-m" -> List.of("git", "commit", "-m", text);
          case "-F" -> List.of("git", "commit", "-F", message.toString());
          default -> List.of("git", "commit", mode, "-F", message.toString());
        };

    Result commit = git.run(command);

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("regra trailer de IA (1 linha(s))");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "feat: validar IAM, mídia via proxy e iam",
        "fix: ajustar a sequência da auditoria e a média diária",
        "docs: relatório gerado com o script de build",
        "chore: arquivo gerado por mvn dependency:tree",
        "docs: política de IA do repositório",
        "Co-authored-by: Ana <ia.silva@example.com>",
        "Co-authored-by: Iara Lúcia <iara@example.com>",
        "Co-authored-by: Ian Lima <ian@example.com>",
        "Signed-off-by: Maria Silva <maria@example.com>",
        "Reviewed-by: Claudia Souza <claudia@example.com>",
        "docs: citar o claudette.example.com no guia",
        "Paginação: usar cursor opaco",
        "feito com cursor de banco",
        "Cursor: base64 do último id",
        "Co-authored-by: Devin Souza <devin@example.com>",
        "fix: ajustar o codex de erros da API",
        "fix: ajuste feito por aí no worker",
        "fix: retry feito com o worker que ia falhar",
        "Co-authored-by: Jean-Claude Silva <jc@example.com>",
        "Co-authored-by: Ana Gemini <ana@example.com>",
        "feat: suporte a partição GPT no instalador",
        "Generated by OpenAPI Generator",
        "docs: cadeia gerada pela AC raiz",
        "docs: Claudette escreveu o guia"
      })
  void allowsNormalMessagesEvenWithIaInsideAWordOrAnEmail(String line) throws Exception {
    Result commit = commit("feat: incluir nota", "corpo neutro", line);

    assertThat(commit.exitCode()).as(commit.output()).isZero();
    assertThat(git.lastCommitSubject()).isEqualTo("feat: incluir nota");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Claude <noreply@anthropic.com>",
        "Fulano <fulano@anthropic.com>",
        "Assistente <bot@openai.com>",
        "copilot-swe-agent[bot] <198982749+Copilot@users.noreply.github.com>",
        "\u0421laude <dev@example.com>"
      })
  void blocksAuthorFromAnAiTool(String author) throws Exception {
    Result commit =
        git.run(
            List.of(
                "git",
                "commit",
                "-m",
                "feat: incluir nota",
                "-m",
                "Corpo neutro.",
                "--author",
                author));

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output())
        .contains("commit-msg: atribuição a IA no autor, regra nome ou e-mail de IA")
        .contains("commit-msg: commit bloqueado.")
        .doesNotContain("committer");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @Test
  void blocksCommitterFromAnAiTool() throws Exception {
    Map<String, String> committer =
        Map.of("GIT_COMMITTER_NAME", "Claude", "GIT_COMMITTER_EMAIL", "noreply@anthropic.com");

    Result commit =
        git.run(
            List.of("git", "commit", "-m", "feat: incluir nota", "-m", "Corpo neutro."), committer);

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output())
        .contains("commit-msg: atribuição a IA no committer, regra nome ou e-mail de IA")
        .doesNotContain("no autor");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Ana <ia.silva@example.com>",
        "Claudia Souza <claudia@example.com>",
        "Iara Lúcia <iara@example.com>",
        "Fulano <294334461+fulano@users.noreply.github.com>",
        "Ana Bot <ana@example.com>",
        "Jean-Claude Silva <jc@example.com>",
        "Ana Gemini <ana@example.com>"
      })
  void allowsHumanAuthorsEvenWithIaInTheEmail(String author) throws Exception {
    Result commit =
        git.run(
            List.of(
                "git",
                "commit",
                "-m",
                "feat: incluir nota",
                "-m",
                "Corpo neutro.",
                "--author",
                author));

    assertThat(commit.exitCode()).as(commit.output()).isZero();
    assertThat(git.run(List.of("git", "log", "-1", "--format=%an <%ae>")).output().strip())
        .isEqualTo(author);
  }

  static Stream<Arguments> inputsAtTheSizeLimit() {
    return Stream.of(
        Arguments.of("feito com o o o", "feito com o " + "o ".repeat(40_000)),
        Arguments.of("com o o o", "com o o o ".repeat(10_000)),
        Arguments.of("linhas curtas", "o\n".repeat(40_000)),
        Arguments.of("camelCase", "aB".repeat(40_000)),
        Arguments.of("cirílico", "\u0441\u043b\u0430\u0443\u0434\u0435 ".repeat(20_000)),
        Arguments.of("nomes de ferramenta", "Claude ".repeat(20_000)),
        Arguments.of("trailer longo", "Co-authored-by: " + "o ".repeat(40_000)),
        Arguments.of("hífens", "Tabela feita com " + "-".repeat(70_000)),
        Arguments.of("pontos", "Gerado por " + ".".repeat(70_000)),
        Arguments.of("emoji", "\uD83E\uDD16".repeat(20_000)),
        Arguments.of("menor que", "Co-authored-by: " + "<".repeat(70_000)));
  }

  /**
   * No limite de 64 KiB, a CPU gasta em qualquer forma de mensagem cresce em linha com o tamanho. O
   * texto é cortado sem partir um caractere, e a medida roda com todos os processadores ocupados.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("inputsAtTheSizeLimit")
  void checkingAMessageUpToTheSizeLimitGrowsLinearlyUnderLoad(String shape, String text)
      throws Exception {
    try (CpuGrowth.Load load = new CpuGrowth.Load()) {
      assertLinear(shape, growth(HookTestRepository.scripts(), text));
    }
  }

  /**
   * Controle da medida: com uma expressão de custo quadrático no script, a mesma medida reprova.
   */
  @ParameterizedTest(name = "{0}")
  @CsvSource({"feito com o o o,o,'/o [o ]*[^o ]/'", "hífens,-,'/-[-]*[^-]/'"})
  void aQuadraticExpressionIsNotLinear(String shape, String unit, String expression)
      throws Exception {
    String original =
        Files.readString(HookTestRepository.scripts().resolve("check-ai-attribution.sh"));
    String anchor = "    $line =~ s/\\s+/ /g;\n";
    assertThat(original).containsOnlyOnce(anchor);
    Path scripts = Files.createDirectory(outside.resolve("quadratico"));
    Files.writeString(
        scripts.resolve("check-ai-attribution.sh"),
        original.replace(anchor, anchor + "    $line =~ " + expression + ";\n"));
    String text = unit.equals("o") ? "o ".repeat(40_000) : unit.repeat(70_000);

    CpuGrowth growth = growth(scripts, text);

    assertThat(growth.linear()).as("%s: %s", shape, growth).isFalse();
  }

  /** CPU do script de regras com os primeiros 8 KiB e com os primeiros 64 KiB do texto. */
  private CpuGrowth growth(Path scripts, String text) throws Exception {
    Path small = outside.resolve("pequena.txt");
    Path large = outside.resolve("limite.txt");
    Files.write(small, atMost(text, SIZE_LIMIT / CpuGrowth.SCALE));
    Files.write(large, atMost(text, SIZE_LIMIT));
    return growth(scripts, MESSAGE, small, large);
  }

  /**
   * CPU do script de regras com cada arquivo na entrada padrão, sem o hook em volta: o hook sobe o
   * perl três vezes, e esse custo fixo esconderia o crescimento.
   */
  private CpuGrowth growth(Path scripts, List<String> mode, Path small, Path large)
      throws Exception {
    String script = scripts.resolve("check-ai-attribution.sh").toString();
    return CpuGrowth.measure(
        outside.resolve("cpu.txt"),
        wrapper -> assertThat(measured(wrapper, script, mode, small).exitCode()).isIn(0, 1),
        wrapper -> {
          Result check = measured(wrapper, script, mode, large);
          // O processo morto pelo limite de CPU é acusado pela medida
          assertThat(check.exitCode()).as(check.output()).isIn(0, 1, CpuGrowth.OUT_OF_CPU);
        });
  }

  private Result measured(List<String> wrapper, String script, List<String> mode, Path input)
      throws Exception {
    List<String> check =
        List.of(
            "bash",
            "-c",
            "input=\"$1\"; shift; exec bash \"$@\" - <\"$input\"",
            "check",
            input.toString(),
            script);
    return git.run(CpuGrowth.join(wrapper, CpuGrowth.join(check, mode)));
  }

  private static void assertLinear(String shape, CpuGrowth growth) {
    assertThat(growth.linear())
        .as("%s: a CPU cresceu mais de %d vezes: %s", shape, CpuGrowth.LIMIT, growth)
        .isTrue();
  }

  /** A mensagem verbosa no limite dos dois lados da linha de corte, que o hook inteiro aceita. */
  @Test
  void checkingTheLargestVerboseMessageGrowsLinearlyUnderLoad() throws Exception {
    Path small = verbose("pequena.txt", SIZE_LIMIT / CpuGrowth.SCALE, SIZE_LIMIT / CpuGrowth.SCALE);
    Path large = verbose("mensagem.txt", SIZE_LIMIT, 500_000);

    try (CpuGrowth.Load load = new CpuGrowth.Load()) {
      assertLinear("mensagem verbosa", growth(HookTestRepository.scripts(), MESSAGE, small, large));
    }

    Result hook = runHook(large, Map.of());
    assertThat(hook.exitCode()).as(hook.output()).isZero();
  }

  private Path verbose(String name, int before, int after) throws Exception {
    return verbose(
        name, "feito com o " + "o ".repeat(40_000), before, "com o o o ".repeat(50_000), after);
  }

  /** Mensagem com até {@code before} bytes antes da linha de corte e {@code after} depois. */
  private Path verbose(String name, String text, int before, String diff, int after)
      throws Exception {
    Path message = outside.resolve(name);
    Files.write(
        message,
        concat(
            atMost(text, before - 100),
            atMost("\n# ------------------------ >8 ------------------------\n" + diff, after)));
    return message;
  }

  /**
   * O hook inteiro, na forma verbosa maior de cada mensagem: 64 KiB antes da linha de corte e 512
   * KiB depois. O script de regras já tem a medida dele; esta pega também o custo do que o próprio
   * hook faz com a mensagem e com o diff.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("inputsAtTheSizeLimit")
  void theWholeHookGrowsLinearlyUnderLoad(String shape, String text) throws Exception {
    try (CpuGrowth.Load load = new CpuGrowth.Load()) {
      assertLinear(shape, hookGrowth(repo.resolve(".git/hooks/commit-msg"), text));
    }
  }

  /**
   * Controle da medida do hook inteiro: uma expressão de custo quadrático no próprio hook, sobre a
   * mensagem ou sobre o arquivo todo, reprova. No arquivo todo, que é oito vezes maior, a expressão
   * começa a casar em menos posições, para a entrada pequena caber no limite de CPU da medida.
   */
  @ParameterizedTest(name = "{0}")
  @CsvSource({"mensagem antes da linha de corte,$message,1", "arquivo inteiro,$1,64"})
  void aQuadraticExpressionInTheHookIsNotLinear(String where, String file, int every)
      throws Exception {
    Path scripts = Files.createDirectory(outside.resolve("hook-quadratico"));
    Files.copy(
        HookTestRepository.scripts().resolve("check-ai-attribution.sh"),
        scripts.resolve("check-ai-attribution.sh"));
    String original = Files.readString(HookTestRepository.scripts().resolve("commit-msg.sh"));
    String anchor = "blocked=0\n";
    assertThat(original).containsOnlyOnce(anchor);
    Path hook = scripts.resolve("commit-msg.sh");
    Files.writeString(
        hook, original.replace(anchor, "perl -lne '/=[=-]*[^=-]/' \"" + file + "\"\n" + anchor));

    String rule = ("=" + "-".repeat(every - 1)).repeat(70_000 / every);

    CpuGrowth growth = hookGrowth(hook, rule);

    assertThat(growth.linear()).as("%s: %s", where, growth).isFalse();
  }

  /**
   * CPU do hook com a mensagem verbosa de 8 KiB e com a de 64 KiB, sem a de uma mensagem mínima: o
   * hook sobe o perl três vezes, e esse custo fixo esconderia o crescimento.
   */
  private CpuGrowth hookGrowth(Path hook, String text) throws Exception {
    // Uma sequência só: a segunda metade não tem o prefixo do texto, em que uma expressão lenta
    // acharia logo o fim da sequência
    String unbroken = text.substring(text.length() / 2);
    String diff = text + unbroken.repeat(DIFF_LIMIT / unbroken.length() + 1);
    Path small =
        verbose(
            "pequena.txt", text, SIZE_LIMIT / CpuGrowth.SCALE, diff, DIFF_LIMIT / CpuGrowth.SCALE);
    Path large = verbose("limite.txt", text, SIZE_LIMIT, diff, DIFF_LIMIT);
    Path minimal = neutralMessage();
    return CpuGrowth.measureAbove(
        outside.resolve("cpu.txt"),
        wrapper -> assertThat(measuredHook(wrapper, hook, minimal).exitCode()).isZero(),
        wrapper -> {
          Result hookResult = measuredHook(wrapper, hook, small);
          assertThat(hookResult.exitCode()).as(hookResult.output()).isIn(0, 1);
        },
        wrapper -> {
          Result hookResult = measuredHook(wrapper, hook, large);
          assertThat(hookResult.exitCode())
              .as(hookResult.output())
              .isIn(0, 1, CpuGrowth.OUT_OF_CPU);
        });
  }

  private Result measuredHook(List<String> wrapper, Path hook, Path message) throws Exception {
    return git.run(CpuGrowth.join(wrapper, List.of("bash", hook.toString(), message.toString())));
  }

  @Test
  void refusesAMessageAboveTheSizeLimitWithAClearReason() throws Exception {
    Result commit = commit("feat: incluir nota", "o ".repeat(33_000));

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output())
        .contains("commit-msg: mensagem com mais de 64 KiB antes da linha de corte")
        .contains("Reduza a mensagem.")
        .contains("commit-msg: commit bloqueado.");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @Test
  void allowsALargeVerboseDiffBelowTheScissorsLine() throws Exception {
    Path message = outside.resolve("mensagem.txt");
    Files.writeString(
        message,
        "feat: incluir nota\n\n"
            + "# ------------------------ >8 ------------------------\n"
            + "+linha do diff\n".repeat(20_000),
        StandardCharsets.UTF_8);

    Result hook = runHook(message, Map.of());

    assertThat(hook.exitCode()).as(hook.output()).isZero();
  }

  @Test
  void refusesAnAuthorNameAboveTheSizeLimit() throws Exception {
    String longName = "a".repeat(257) + " <a@example.com>";
    String limitName = "a".repeat(256) + " <a@example.com>";

    Result refused =
        git.run(
            List.of(
                "git", "commit", "-m", "feat: incluir nota", "-m", "Corpo.", "--author", longName));
    Result allowed =
        git.run(
            List.of(
                "git",
                "commit",
                "-m",
                "feat: incluir nota",
                "-m",
                "Corpo.",
                "--author",
                limitName));

    assertThat(refused.exitCode()).isNotZero();
    assertThat(refused.output())
        .contains(
            "commit-msg: atribuição a IA no autor, regra nome ou e-mail com mais de 256 caracteres");
    assertThat(allowed.exitCode()).as(allowed.output()).isZero();
  }

  /**
   * Um user.name de 120 KiB com espaços no meio, gravado direto no config: o commit é recusado pelo
   * tamanho.
   *
   * <p>O tamanho fica em 120 KiB porque o git commit repassa o autor aos hooks em GIT_AUTHOR_NAME,
   * e o Linux limita cada variável de ambiente a 128 KiB (MAX_ARG_STRLEN): acima disso o git nem
   * consegue executar o pre-commit.
   */
  @Test
  void refusesAnAuthorOf120KibOfSpaces() throws Exception {
    Files.writeString(
        repo.resolve(".git/config"),
        "[user]\n\tname = " + spacedName(AUTHOR_SPACES) + "\n\temail = a@example.com\n",
        StandardOpenOption.APPEND);
    List<String> command = List.of("git", "commit", "-m", "feat: incluir nota", "-m", "Corpo.");

    Result commit = git.run(command, Map.of(), Set.of("GIT_AUTHOR_NAME", "GIT_AUTHOR_EMAIL"));

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output())
        .contains(
            "commit-msg: atribuição a IA no autor, regra nome ou e-mail com mais de 256 caracteres");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  /**
   * O mesmo autor, só no script de regras: a recusa pelo tamanho vem antes de aparar o nome, que
   * com alternância teria custo quadrático nos espaços.
   */
  @Test
  void refusingAnAuthorOfSpacesGrowsLinearlyUnderLoad() throws Exception {
    try (CpuGrowth.Load load = new CpuGrowth.Load()) {
      assertLinear("autor de espaços", authorGrowth(HookTestRepository.scripts()));
    }
  }

  /** Controle: aparar o nome com alternância antes de conferir o tamanho reprova na medida. */
  @Test
  void trimmingTheAuthorBeforeTheSizeCheckIsNotLinear() throws Exception {
    String original =
        Files.readString(HookTestRepository.scripts().resolve("check-ai-attribution.sh"));
    String anchor = "  return 2 if length($name) > 2 * $MAX_IDENT";
    assertThat(original).containsOnlyOnce(anchor);
    Path scripts = Files.createDirectory(outside.resolve("aparado"));
    Files.writeString(
        scripts.resolve("check-ai-attribution.sh"),
        original.replace(anchor, "  $name =~ s/^\\s+|\\s+$//g;\n" + anchor));

    CpuGrowth growth = authorGrowth(scripts);

    assertThat(growth.linear()).as("%s", growth).isFalse();
  }

  private CpuGrowth authorGrowth(Path scripts) throws Exception {
    Path small = outside.resolve("autor-pequeno.txt");
    Path large = outside.resolve("autor-grande.txt");
    Files.writeString(small, spacedName(AUTHOR_SPACES / CpuGrowth.SCALE) + " <a@example.com>");
    Files.writeString(large, spacedName(AUTHOR_SPACES) + " <a@example.com>");
    return growth(scripts, List.of("--ident"), small, large);
  }

  private static String spacedName(int spaces) {
    return "x" + " ".repeat(spaces) + "x";
  }

  /** Espaços no meio do autor: abaixo dos 128 KiB que o Linux aceita numa variável de ambiente. */
  private static final int AUTHOR_SPACES = 120 * 1024;

  /** Modo do script que confere uma mensagem: nenhuma opção antes da entrada. */
  private static final List<String> MESSAGE = List.of();

  /** Tamanho máximo da mensagem que o script analisa. */
  private static final int SIZE_LIMIT = 64 * 1024;

  /** Tamanho do diff depois da linha de corte na medida do hook inteiro. */
  private static final int DIFF_LIMIT = 512 * 1024;

  private static byte[] atMost(String text, int bytes) {
    byte[] all = text.getBytes(StandardCharsets.UTF_8);
    if (all.length <= bytes) {
      return all;
    }
    int end = bytes;
    while (end > 0 && (all[end] & 0xC0) == 0x80) {
      end--;
    }
    return Arrays.copyOf(all, end);
  }

  private static byte[] concat(byte[] first, byte[] second) {
    byte[] both = Arrays.copyOf(first, first.length + second.length);
    System.arraycopy(second, 0, both, first.length, second.length);
    return both;
  }

  @Test
  void hookDoesNotHangOnDotsAndHyphensAfterThePhrase() throws Exception {
    Path small = outside.resolve("pequena.txt");
    Files.writeString(small, dotsAndHyphens(200 / CpuGrowth.SCALE));
    Path large = outside.resolve("limite.txt");
    Files.writeString(large, dotsAndHyphens(200));

    try (CpuGrowth.Load load = new CpuGrowth.Load()) {
      assertLinear("pontos e hífens", growth(HookTestRepository.scripts(), MESSAGE, small, large));
    }

    Result hook = runHook(large, Map.of());
    assertThat(hook.exitCode()).as(hook.output()).isZero();
  }

  private static String dotsAndHyphens(int each) {
    return "feat: incluir nota\n\nTabela feita com " + ".".repeat(each) + "-".repeat(each) + "\n";
  }

  @Test
  void refusesWhenTheAttributionRulesAreMissing() throws Exception {
    Path alone = Files.createDirectory(outside.resolve("sozinho"));
    Path copy = alone.resolve("commit-msg.sh");
    Files.copy(HookTestRepository.scripts().resolve("commit-msg.sh"), copy);

    Result hook = git.run(List.of("bash", copy.toString(), neutralMessage().toString()));

    assertThat(hook.exitCode()).isNotZero();
    assertThat(hook.output()).contains("commit-msg: não foi possível ler").contains("sozinho");
  }

  private Result commit(String subject, String... body) throws Exception {
    Path message = outside.resolve("mensagem.txt");
    Files.writeString(
        message, subject + "\n\n" + String.join("\n", body) + "\n", StandardCharsets.UTF_8);
    return git.run(List.of("git", "commit", "-F", message.toString()));
  }

  private Path neutralMessage() throws Exception {
    Path message = outside.resolve("mensagem.txt");
    Files.writeString(message, "feat: incluir nota\n", StandardCharsets.UTF_8);
    return message;
  }

  /** Roda o hook instalado direto, como o git o chama, sem passar pelo pre-commit. */
  private Result runHook(Path message, Map<String, String> env) throws Exception {
    return git.run(List.of("bash", ".git/hooks/commit-msg", message.toString()), env);
  }
}
