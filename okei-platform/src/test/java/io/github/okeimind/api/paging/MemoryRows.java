package io.github.okeimind.api.paging;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fonte em memória de uma listagem, com a semântica da consulta do banco: filtro por igualdade,
 * posição pela comparação de linha {@code (created_at, id)} e ordem do PostgreSQL para {@code uuid}
 * (os 16 bytes sem sinal, da esquerda para a direita). Linhas podem ser inseridas entre uma página
 * e outra. Guarda quantas linhas cada consulta pediu.
 */
public final class MemoryRows {

  /** Uma linha: posição e referência externa. */
  public record Row(Instant createdAt, UUID id, String externalReference) {

    public PagePosition position() {
      return new PagePosition(createdAt, id);
    }

    public Map<String, Object> view() {
      return Map.of(
          "id", id.toString(),
          "created_at", createdAt.toString(),
          "external_reference", externalReference);
    }
  }

  /** Ordem do PostgreSQL para {@code uuid}: bytes sem sinal. */
  public static final Comparator<UUID> UNSIGNED =
      (left, right) -> {
        int high =
            Long.compareUnsigned(left.getMostSignificantBits(), right.getMostSignificantBits());
        return high != 0
            ? high
            : Long.compareUnsigned(left.getLeastSignificantBits(), right.getLeastSignificantBits());
      };

  /** Ordem crescente de {@code (created_at, id)}. */
  public static final Comparator<Row> ASCENDING =
      Comparator.comparing(Row::createdAt).thenComparing(Row::id, UNSIGNED);

  static final String REFERENCE = "external_reference";

  private final List<Row> rows = new ArrayList<>();
  private final List<Integer> requested = new ArrayList<>();
  private final AtomicInteger queries = new AtomicInteger();

  public synchronized void insert(Row row) {
    rows.add(row);
  }

  public synchronized void clear() {
    rows.clear();
    requested.clear();
  }

  public synchronized List<Row> all() {
    return List.copyOf(rows);
  }

  /** Linhas que cada consulta pediu, na ordem. */
  public synchronized List<Integer> requested() {
    return List.copyOf(requested);
  }

  /** A consulta da página, como o repositório a faria no banco. */
  public synchronized List<Row> query(PageRequest page) {
    queries.incrementAndGet();
    requested.add(page.fetchSize());
    Comparator<Row> order =
        page.direction() == Direction.NEWEST_FIRST ? ASCENDING.reversed() : ASCENDING;
    String reference =
        page.listing().filter(REFERENCE).isPresent() ? page.filter(REFERENCE).orElse(null) : null;
    return rows.stream()
        .filter(row -> reference == null || row.externalReference().equals(reference))
        .filter(row ->
            page.after()
                .map(after -> order.compare(row, new Row(after.createdAt(), after.id(), "")) > 0)
                .orElse(true))
        .sorted(order)
        .limit(page.fetchSize())
        .toList();
  }
}
