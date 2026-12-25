package io.github.okeimind.api.contract;

import static io.github.okeimind.api.contract.OpenApiConformanceTest.node;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Toda mudança do contrato tem uma entrada nova com o nome do que mudou, e as entradas que a versão
 * de referência já tem não mudam.
 */
class ChangelogRuleTest {

  private static final Consumer<OpenApiContract> DESCRIBE_EVENT =
      contract -> node(contract, "/paths/~1events~1{id}/get").put("description", "Outro texto.");

  private static final String REWRITTEN = "an entry of the reference was changed, removed";

  @TempDir private Path temporary;
  private ContractRepository repository;

  @BeforeEach
  void commitTwoEntries() throws Exception {
    repository = ContractRepository.create(Files.createDirectory(temporary.resolve("repo")));
    repository.addEntry(
        "- Incompatível: `getUsage` perde um campo.", "  Aviso ao integrador: 2026-12-24");
    repository.addEntry("- Alterado: `Event` tem outra descrição.");
    repository.commit();
  }

  private List<String> problems() {
    return repository.against("main").changelogProblems();
  }

  private void rewrite(UnaryOperator<String> change) throws Exception {
    Path file = repository.dir().resolve(Changelog.LOCATION);
    String text = Files.readString(file);
    String changed = change.apply(text);
    assertThat(changed).isNotEqualTo(text);
    Files.writeString(file, changed);
  }

  @Test
  void theContractOfTheWorkingTreeHasItsEntries() {
    ContractHistory history =
        ContractHistory.read(
            OpenApiContract.repositoryRoot(), ContractBaseline.reference(System.getProperties()));

    assertThat(history.changelogProblems())
        .as("docs/dev/api.md says how to write an entry")
        .isEmpty();
  }

  @Test
  void nothingChangedPassesAndSoDoesANewEntryAlone() throws Exception {
    assertThat(problems()).isEmpty();

    repository.addEntry("- Alterado: o texto sobre `getUsage` estava errado.");

    assertThat(problems()).isEmpty();
  }

  @Test
  void aChangeOfTextWithoutAnEntryFails() throws Exception {
    repository.change(DESCRIBE_EVENT);

    assertThat(problems())
        .containsExactly(
            "the contract changed without a new entry in the changelog",
            "no new entry names getEvent, which changed");
  }

  /** O {@code Event} já está numa entrada antiga, que não vale para a mudança de agora. */
  @Test
  void everyChangedNameMustBeInANewEntry() throws Exception {
    repository.change(
        DESCRIBE_EVENT.andThen(contract -> {
          node(contract, "/components/schemas/Event").put("description", "Um evento.");
          node(contract, "/info").put("version", "0.2.0");
        }));
    repository.addEntry("- Alterado: ajustes no contrato, em `getEvent` e no resto.");

    assertThat(problems())
        .containsExactlyInAnyOrder(
            "no new entry names Event, which changed", "no new entry names info, which changed");

    repository.addEntry("- Alterado: `Event` e `info` têm outro texto.");

    assertThat(problems()).isEmpty();
  }

  /** O nome vale inteiro: {@code Event} não cobre {@code getEvent}, nem o texto fora das crases. */
  @Test
  void aNameInsideAnotherOrOutsideTheBackticksDoesNotCount() throws Exception {
    repository.change(DESCRIBE_EVENT);
    repository.addEntry("- Alterado: `getEvents`, `Event` e getEvent têm outro texto.");

    assertThat(problems()).containsExactly("no new entry names getEvent, which changed");
  }

  /** Quem só usa o componente alterado não precisa ser nomeado; o que entra ou sai precisa. */
  @Test
  void whatEntersLeavesOrChangesNameIsNamedAndTheUsersOfAComponentAreNot() throws Exception {
    repository.change(contract -> {
      node(contract, "/components/schemas/Timestamp").put("description", "Instante.");
      node(contract, "/components/schemas").putObject("Extra").put("type", "string");
      node(contract, "/paths/~1usage/get").put("operationId", "readUsage");
      node(contract, "/paths/~1accounts~1{id}").remove("patch");
    });
    repository.addEntry("- Alterado: `Other`.");

    assertThat(problems())
        .containsExactlyInAnyOrder(
            "no new entry names Timestamp, which changed",
            "no new entry names Extra, which changed",
            "no new entry names getUsage, which changed",
            "no new entry names readUsage, which changed",
            "no new entry names updateAccount, which changed");
  }

  @Test
  void removingTheEntryOfAnOldBreakFails() throws Exception {
    rewrite(text -> {
      int start = text.indexOf("- Incompatível: `getUsage`");
      int title = text.lastIndexOf("## ", start);
      return text.substring(0, title) + text.substring(text.indexOf("## ", start));
    });

    assertThat(problems()).singleElement().asString().startsWith(REWRITTEN);
  }

  @Test
  void rewritingAnOldEntryFails() throws Exception {
    rewrite(text -> text.replace("`getUsage` perde um campo", "`getUsage` ganha um campo"));

    assertThat(problems()).singleElement().asString().startsWith(REWRITTEN);
  }

  @Test
  void movingTheDateOrTheOrderOfAnOldEntryFails() throws Exception {
    String date = "## " + ContractRepository.latestDate();
    String text = Files.readString(repository.dir().resolve(Changelog.LOCATION));
    int first = text.indexOf("## ");
    int second = text.indexOf("## ", first + 3);
    int third = text.indexOf("## ", second + 3);

    rewrite(old -> old.replaceFirst(date, "## 2099-01-01"));
    assertThat(problems()).singleElement().asString().startsWith(REWRITTEN);

    rewrite(old ->
        text.substring(0, first)
            + text.substring(second, third)
            + text.substring(first, second)
            + text.substring(third));
    assertThat(problems()).singleElement().asString().startsWith(REWRITTEN);
  }

  /** A linha acrescentada numa entrada antiga, ou embaixo dela, passaria sem ninguém ver. */
  @Test
  void aNewLineInsideAnOldEntryOrBelowItFails() throws Exception {
    repository.change(DESCRIBE_EVENT);
    String old = "- Alterado: `Event` tem outra descrição.\n";

    rewrite(text -> text.replace(old, old + "- Alterado: `getEvent` tem outro texto.\n"));
    assertThat(problems()).singleElement().asString().startsWith(REWRITTEN);

    rewrite(text ->
        text.replace(
            "- Alterado: `getEvent` tem outro texto.\n",
            "\n## 2026-12-24\n\n- Alterado: `getEvent` tem outro texto.\n"));
    assertThat(problems()).singleElement().asString().startsWith(REWRITTEN);
  }

  /** Só o parágrafo do formato pode mudar: ele não é histórico. */
  @Test
  void theDescriptionOfTheFormatMayChange() throws Exception {
    rewrite(text -> text.replaceFirst("\n## ", "\nMais uma frase.\n\n## "));

    assertThat(problems()).isEmpty();
  }
}
