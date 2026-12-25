package io.github.okeimind.shared.pdf;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Números que a tabela de referências marca como livres. O PDFBox ignora essas entradas, e o objeto
 * que uma revisão liberou continuaria visível pela seção mais antiga.
 *
 * <p>As seções chegam da mais nova para a mais antiga. O arquivo híbrido tem duas tabelas na mesma
 * seção, e nele a tabela em texto lista como livre o que a outra define.
 */
final class FreeEntries {

  private final ValueBudget budget;

  /** Faixas das seções mais novas que a atual, sem sobreposição: o começo e o fim, exclusivo. */
  private final TreeMap<Long, Long> newer = new TreeMap<>();

  private final List<Range> current = new ArrayList<>();

  /** Da tabela em fluxo já lida, que ainda não se sabe se abre outra seção. */
  private final List<Range> announced = new ArrayList<>();

  FreeEntries(ValueBudget budget) {
    this.budget = budget;
  }

  void inTable(long number) {
    add(current, number);
  }

  void beforeStream() {
    current.addAll(announced);
    announced.clear();
  }

  void inStream(long number) {
    add(announced, number);
  }

  void section(boolean fromStream) {
    if (!fromStream) {
      beforeStream();
    }
    current.forEach(this::merge);
    current.clear();
    beforeStream();
  }

  /** Se uma revisão mais nova que a seção atual liberou o número. */
  boolean freedLater(long number) {
    Map.Entry<Long, Long> range = newer.floorEntry(number);
    return range != null && range.getValue() > number;
  }

  private void add(List<Range> ranges, long number) {
    if (!ranges.isEmpty() && ranges.getLast().end() == number) {
      ranges.set(ranges.size() - 1, new Range(ranges.getLast().start(), number + 1));
    } else {
      budget.freeRange();
      ranges.add(new Range(number, number + 1));
    }
  }

  private void merge(Range range) {
    long start = range.start();
    long end = range.end();
    Map.Entry<Long, Long> before = newer.floorEntry(start);
    if (before != null && before.getValue() >= start) {
      start = before.getKey();
      end = Math.max(end, before.getValue());
    }
    Map.Entry<Long, Long> next = newer.ceilingEntry(start);
    while (next != null && next.getKey() <= end) {
      end = Math.max(end, next.getValue());
      newer.remove(next.getKey());
      next = newer.ceilingEntry(start);
    }
    newer.put(start, end);
  }

  private record Range(long start, long end) {}
}
