package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.okeimind.HookTestRepository.Result;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Exercita scripts/commit-msg.sh, instalado por scripts/install-hooks.sh junto com o pre-commit,
 * num repositório git temporário. Os casos de commit passam pelo pre-commit antes, então o teste
 * precisa de git, bash e gitleaks no PATH; sem o gitleaks ele é pulado, como o {@link
 * PreCommitHookTest}.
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
    assumeTrue(HookTestRepository.onPath("git"), "git não está no PATH");
    assumeTrue(HookTestRepository.onPath("gitleaks"), "gitleaks não está no PATH");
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
        "docs: cadeia gerada pela AC raiz"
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

  /**
   * Linhas de 10 mil caracteres que travavam a regra de frase antiga por retrocesso exponencial,
   * como pontos ou hífens depois do verbo e da preposição. A checagem precisa terminar em menos de
   * 1 s, contando a subida do bash e do perl.
   */
  @ParameterizedTest
  @ValueSource(strings = {"Gerado por ", "Tabela feita com ", "Co-authored-by: ", "feito com o "})
  void checksALineOfTenThousandCharactersInLessThanOneSecond(String prefix) throws Exception {
    for (String filler : List.of(".", "-", ".-", "a-", "x ", "claude ")) {
      String line = (prefix + filler.repeat(10_000)).substring(0, 10_000);
      Path message = outside.resolve("longa.txt");
      Files.writeString(message, line + "\n", StandardCharsets.UTF_8);
      List<String> command =
          List.of(
              "bash",
              HookTestRepository.scripts().resolve("check-ai-attribution.sh").toString(),
              message.toString());

      Result check = assertTimeoutPreemptively(Duration.ofSeconds(1), () -> git.run(command));

      assertThat(check.exitCode()).as(prefix + filler).isIn(0, 1);
    }
  }

  @Test
  void hookDoesNotHangOnDotsAndHyphensAfterThePhrase() throws Exception {
    String bait = "Tabela feita com " + ".".repeat(200) + "-".repeat(200);

    Result commit =
        assertTimeoutPreemptively(
            Duration.ofSeconds(5), () -> commit("feat: incluir nota", "corpo neutro", bait));

    assertThat(commit.exitCode()).as(commit.output()).isZero();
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
