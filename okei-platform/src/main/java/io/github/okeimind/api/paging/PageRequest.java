package io.github.okeimind.api.paging;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Pedido de página já validado: {@code limit}, a posição do cursor, os filtros e a ligação do
 * cursor. Só o {@link Paging} o cria, depois de recusar parâmetro desconhecido ou repetido, {@code
 * limit} e filtro inválidos e cursor que não confere.
 *
 * <p>O repositório monta o SQL com {@link #sql}, pede {@link #fetchSize()} linhas ({@code limit +
 * 1}, para saber se há mais) e devolve as linhas ao {@link #page}, que corta a página e emite o
 * cursor seguinte com a mesma ligação. O {@link #toString()} não mostra valores.
 */
public final class PageRequest {

  private final int limit;
  private final @Nullable PagePosition after;
  private final ListingDeclaration listing;
  private final Map<String, List<String>> filters;
  private final byte[] binding;
  private final CursorCodec codec;

  PageRequest(
      int limit,
      @Nullable PagePosition after,
      ListingDeclaration listing,
      Map<String, List<String>> filters,
      byte[] binding,
      CursorCodec codec) {
    this.limit = limit;
    this.after = after;
    this.listing = listing;
    this.filters = copy(filters);
    this.binding = binding.clone();
    this.codec = codec;
  }

  /** Itens por página, de 1 a {@link Paging#MAX_LIMIT}. */
  public int limit() {
    return limit;
  }

  /** Linhas que o repositório pede ao banco: {@code limit + 1}. */
  public int fetchSize() {
    return limit + 1;
  }

  /** Posição do cursor recebido; vazia na primeira página. */
  public Optional<PagePosition> after() {
    return Optional.ofNullable(after);
  }

  /** Direção da listagem. */
  public Direction direction() {
    return listing.direction();
  }

  /** A declaração da listagem. */
  public ListingDeclaration listing() {
    return listing;
  }

  /** Valor do filtro sem repetição; vazio quando o parâmetro não veio. */
  public Optional<String> filter(String name) {
    List<String> values = filterValues(name);
    if (values.size() > 1) {
      throw new IllegalStateException("filter is repeatable: " + name);
    }
    return values.stream().findFirst();
  }

  /** Valores do filtro, na ordem da consulta; vazia quando o parâmetro não veio. */
  public List<String> filterValues(String name) {
    if (listing.filter(name).isEmpty()) {
      throw new IllegalArgumentException("filter not declared by the listing: " + name);
    }
    return filters.getOrDefault(name, List.of());
  }

  /** Filtros recebidos, por nome, na ordem da consulta. */
  Map<String, List<String>> filters() {
    return filters;
  }

  /**
   * SQL da página sobre as colunas dadas, com cada filtro declarado ligado à sua coluna. Os nomes
   * de coluna são do código, nunca do cliente.
   *
   * @param createdAtColumn coluna {@code timestamptz} da ordem
   * @param idColumn coluna {@code uuid} que desempata
   * @param filterColumns coluna de cada filtro declarado, por nome do filtro; todos os declarados
   */
  public PageSql sql(String createdAtColumn, String idColumn, Map<String, String> filterColumns) {
    return new PageSql(this, createdAtColumn, idColumn, filterColumns);
  }

  /**
   * Corta as linhas na página e emite o cursor da página seguinte, com a posição do último item.
   * Com até {@code limit} linhas, a página é a última e o cursor é nulo; com {@code limit + 1}, a
   * linha a mais só indica que há mais e não entra.
   *
   * @param rows linhas na ordem da listagem, no máximo {@link #fetchSize()}
   * @param position posição de uma linha
   */
  public <T> Page<T> page(List<T> rows, Function<? super T, PagePosition> position) {
    if (rows.size() > fetchSize()) {
      throw new IllegalArgumentException("more rows than the fetch size");
    }
    if (rows.size() <= limit) {
      return new Page<>(rows, null);
    }
    List<T> data = rows.subList(0, limit);
    return new Page<>(data, codec.encode(position.apply(data.getLast()), binding));
  }

  @Override
  public String toString() {
    return "PageRequest[redacted]";
  }

  private static Map<String, List<String>> copy(Map<String, List<String>> filters) {
    Map<String, List<String>> copy = new LinkedHashMap<>();
    filters.forEach((name, values) -> copy.put(name, List.copyOf(values)));
    return java.util.Collections.unmodifiableMap(copy);
  }
}
