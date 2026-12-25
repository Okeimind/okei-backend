package io.github.okeimind.api.contract;

import io.github.okeimind.api.contract.Changelog.Entry;
import io.github.okeimind.api.contract.Changelog.Item;
import io.github.okeimind.api.contract.ContractCompatibility.Break;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * O contrato e o changelog da árvore de trabalho contra os da versão de referência: o que quebra
 * sem registro, o que mudou sem entrada e o que foi mexido no histórico.
 */
final class ContractHistory {

  private final ContractBaseline baseline;
  private final Optional<ResolvedContract> before;
  private final ResolvedContract after;
  private final List<Entry> oldEntries;
  private final List<Entry> entries;

  private ContractHistory(ContractBaseline baseline, String contract, String changelog) {
    this.baseline = baseline;
    this.before = baseline.contract().map(OpenApiContract::parse).map(ResolvedContract::new);
    this.after = new ResolvedContract(OpenApiContract.parse(contract));
    this.oldEntries =
        baseline.changelog().map(text -> Changelog.parse(text).entries()).orElse(List.of());
    this.entries = Changelog.parse(changelog).entries();
  }

  /** Os arquivos como estão em {@code repository}, com ou sem commit, contra a referência. */
  static ContractHistory read(Path repository, String reference) {
    ContractBaseline baseline = ContractBaseline.read(repository, reference);
    try {
      return new ContractHistory(
          baseline,
          Files.readString(repository.resolve(OpenApiContract.LOCATION), StandardCharsets.UTF_8),
          Files.readString(repository.resolve(Changelog.LOCATION), StandardCharsets.UTF_8));
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }

  /** Com o que a comparação foi feita, para o log do build. */
  String description() {
    String commit = baseline.commit().substring(0, 12);
    return before.isPresent()
        ? "Contract: compared with " + commit + ", " + breaks().size() + " incompatible changes"
        : "Contract: no earlier version in " + commit;
  }

  List<Break> breaks() {
    return before.map(old -> ContractCompatibility.breaks(old, after)).orElse(List.of());
  }

  /**
   * As quebras que nenhuma linha nova {@code Incompatível} cobre. A linha cobre a quebra quando
   * nomeia a operação ou o componente dela e traz a data do aviso ao integrador.
   */
  List<Break> undeclaredBreaks() {
    Set<String> declared = new LinkedHashSet<>();
    newItems().stream()
        .filter(item -> item.type().equals(Changelog.INCOMPATIBLE) && item.noticed())
        .forEach(item -> declared.addAll(item.names()));
    return breaks().stream()
        .filter(change -> Collections.disjoint(change.names(), declared))
        .toList();
  }

  /** O histórico reescrito, a mudança sem entrada e o nome que falta na entrada. */
  List<String> changelogProblems() {
    List<String> problems = new ArrayList<>();
    if (!keepsTheHistory()) {
      problems.add(
          "an entry of the reference was changed, removed, reordered or preceded by an older one;"
              + " new entries go on top of all the others");
      return problems;
    }
    Set<String> changed =
        before.map(old -> ResolvedContract.changedNames(old, after)).orElse(Set.of());
    if (changed.isEmpty()) {
      return problems;
    }
    if (newItems().isEmpty()) {
      problems.add("the contract changed without a new entry in the changelog");
    }
    Set<String> named = new LinkedHashSet<>();
    newItems().forEach(item -> named.addAll(item.names()));
    changed.stream()
        .filter(name -> !named.contains(name))
        .forEach(name -> problems.add("no new entry names " + name + ", which changed"));
    return problems;
  }

  /** As entradas da referência são o fim do arquivo, com o mesmo texto e na mesma ordem. */
  private boolean keepsTheHistory() {
    int added = entries.size() - oldEntries.size();
    return added >= 0 && entries.subList(added, entries.size()).equals(oldEntries);
  }

  private List<Item> newItems() {
    int added = Math.max(0, entries.size() - oldEntries.size());
    return entries.subList(0, added).stream().flatMap(entry -> entry.items().stream()).toList();
  }
}
