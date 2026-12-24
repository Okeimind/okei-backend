package io.github.okeimind.api.contract;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.contract.Changelog.Item;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** O formato do {@code docs/api/CHANGELOG.md}, no arquivo real e em iscas, uma por regra. */
class ChangelogFormatTest {

  private static final String HEAD = "# Mudanças\n\nO formato.\n\n";
  private static final String ITEM = "- Adicionado: `getEvent` existe.\n";

  @Test
  void theChangelogFollowsTheFormat() throws Exception {
    Changelog changelog = Changelog.parse(ContractRepository.realChangelog());

    assertThat(changelog.problems()).isEmpty();
    assertThat(changelog.entries()).isNotEmpty();
  }

  @Test
  void everyTypeAWrappedLineTwoEntriesOfTheSameDayAndTheNoticePass() {
    Changelog changelog =
        Changelog.parse(
            HEAD
                + "## 2026-12-24\n\n"
                + "- Alterado: a descrição de\n  `getEvent` mudou.\n"
                + "- Removido: `Old` saiu.\n"
                + "- Incompatível: `getUsage` e `Usage`\n  perdem um campo.\n"
                + "  Aviso ao integrador: 2026-12-23\n\n"
                + "## 2026-12-24\n\n"
                + ITEM
                + "\n## 2026-02-28\n"
                + ITEM);

    assertThat(changelog.problems()).isEmpty();
    assertThat(changelog.entries()).hasSize(3);
    assertThat(changelog.entries().getFirst().items())
        .extracting(Item::noticed)
        .containsExactly(false, false, true);
    assertThat(changelog.entries().getFirst().items().getLast().names())
        .containsExactly("getUsage", "Usage");
  }

  static Stream<Arguments> baits() {
    String title = "must be '## AAAA-MM-DD'";
    String type = "the type must be";
    return Stream.of(
        bait("data inexistente", "## 2026-02-30\n\n" + ITEM, "line 5: the title " + title),
        bait("título sem data", "## Versão nova\n\n" + ITEM, title),
        bait("texto depois da data", "## 2026-12-24 (rascunho)\n\n" + ITEM, title),
        bait("título de outro nível", "## 2026-12-24\n\n" + ITEM + "\n### Notas\n\n" + ITEM, title),
        bait(
            "data fora de ordem",
            "## 2026-12-23\n\n" + ITEM + "\n## 2026-12-24\n\n" + ITEM,
            "line 9: the entries must go from the newest to the oldest"),
        bait("tipo desconhecido", "## 2026-12-24\n\n- Corrigido: `getEvent`.\n", type),
        bait("linha sem tipo", "## 2026-12-24\n\n- `getEvent` mudou.\n", type),
        bait("linha sem texto", "## 2026-12-24\n\n- Alterado:  \n", "the line has no text"),
        bait(
            "linha sem nome", "## 2026-12-24\n\n- Alterado: ajustes.\n", "must name the operation"),
        bait(
            "linha em branco no meio",
            "## 2026-12-24\n\n" + ITEM + "\n" + ITEM,
            "blank line inside an entry"),
        bait("texto solto", "## 2026-12-24\n\n" + ITEM + "Mais texto.\n", "every line starts with"),
        bait(
            "entrada vazia",
            "## 2026-12-24\n\n## 2026-12-23\n\n" + ITEM,
            "the entry 2026-12-24 has no line"),
        bait(
            "última entrada vazia",
            "## 2026-12-24\n\n" + ITEM + "\n## 2026-12-23\n",
            "has no line"),
        bait(
            "aviso com data inexistente",
            "## 2026-12-24\n\n- Incompatível: `getEvent`.\n  Aviso ao integrador: 2026-13-01\n",
            "the notice to the integrator must have a date"),
        bait(
            "aviso em outro tipo",
            "## 2026-12-24\n\n" + ITEM + "  Aviso ao integrador: 2026-12-24\n",
            "takes the notice"),
        bait(
            "entrada escondida em comentário",
            "## 2026-12-24\n\n" + ITEM + "  <!-- nota\n",
            "comments and code blocks"),
        bait("sem entrada", "", "no entry"));
  }

  private static Arguments bait(String name, String entries, String problem) {
    return Arguments.of(name, HEAD + entries, problem);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("baits")
  void eachRuleRejectsItsBait(String name, String text, String problem) {
    assertThat(Changelog.parse(text).problems()).anyMatch(found -> found.contains(problem));
  }

  /** O bloco de YAML no começo é onde uma chave repetida caberia, e ele não é aceito. */
  @Test
  void aYamlHeaderAndAMissingDescriptionFail() {
    assertThat(
            Changelog.parse("---\na: 1\na: 2\n---\n" + HEAD + "## 2026-12-24\n\n" + ITEM)
                .problems())
        .contains("line 1: the file must start with the title");
    assertThat(Changelog.parse("# Mudanças\n\n## 2026-12-24\n\n" + ITEM).problems())
        .containsExactly("the paragraph that describes the format is missing");
  }
}
