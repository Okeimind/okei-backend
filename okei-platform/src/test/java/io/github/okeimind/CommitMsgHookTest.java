package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.okeimind.HookTestRepository.Result;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
    String robot = "\uD83E\uDD16";
    return Stream.of(
        Arguments.of("Co-Authored-By: Claude Opus <noreply@anthropic.com>", "coautoria de IA"),
        Arguments.of("co-authored-by: Anthropic Bot <bot@example.com>", "coautoria de IA"),
        Arguments.of("Co-authored-by: ChatGPT <gpt@example.com>", "coautoria de IA"),
        Arguments.of("Co-authored-by: OpenAI Codex <codex@example.com>", "coautoria de IA"),
        Arguments.of("CO-AUTHORED-BY: GitHub Copilot <copilot@example.com>", "coautoria de IA"),
        Arguments.of("Co-authored-by: Gemini <gemini@example.com>", "coautoria de IA"),
        Arguments.of("Co-authored-by: AI <bot@example.com>", "coautoria de IA"),
        Arguments.of("Co-authored-by: Assistente de IA <bot@example.com>", "coautoria de IA"),
        Arguments.of("Claude-Session: 0123456789abcdef", "sessão de IA"),
        Arguments.of("Generated with Claude Code", "rodapé de geração"),
        Arguments.of("generated by ChatGPT", "rodapé de geração"),
        Arguments.of("Gerado com IA", "rodapé de geração"),
        Arguments.of("GERADO POR Copilot", "rodapé de geração"),
        Arguments.of("Sessão em https://claude.ai/code/abc", "link de IA"),
        Arguments.of("Ferramenta: https://claude.com/claude-code", "link de IA"),
        Arguments.of("Veja www.anthropic.com/news", "link de IA"),
        Arguments.of(robot + " assinado pela ferramenta", "emoji de robô"));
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
            "Generated with Claude Code",
            "",
            "Co-Authored-By: Claude <noreply@anthropic.com>");

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output())
        .contains("regra coautoria de IA (1 linha(s))")
        .contains("regra rodapé de geração (1 linha(s))")
        .contains("regra link de IA (1 linha(s))");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "feat: validar o IAM e a mídia via proxy",
        "fix: ajustar a sequência da auditoria e a média diária",
        "docs: relatório gerado com o script de build",
        "chore: arquivo gerado por mvn dependency:tree",
        "docs: registrar a política de IA do repositório",
        "Co-authored-by: Maria Silva <maria@example.com>",
        "Co-authored-by: Ian Lima <ian@example.com>",
        "docs: citar o claudette.example.com no guia"
      })
  void allowsNormalMessagesEvenWithIaInsideAWord(String line) throws Exception {
    Result commit = commit("feat: incluir nota", "corpo neutro", line);

    assertThat(commit.exitCode()).as(commit.output()).isZero();
    assertThat(git.lastCommitSubject()).isEqualTo("feat: incluir nota");
  }

  @Test
  void ignoresAttributionBelowTheScissorsLineOfVerboseCommits() throws Exception {
    Path message = outside.resolve("mensagem.txt");
    Files.writeString(
        message,
        "feat: incluir nota\n\n"
            + "# ------------------------ >8 ------------------------\n"
            + "+Co-Authored-By: Claude <noreply@anthropic.com>\n",
        StandardCharsets.UTF_8);

    Result hook = runHook(message, Map.of());

    assertThat(hook.exitCode()).as(hook.output()).isZero();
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
