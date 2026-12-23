package io.github.okeimind.api.paging;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Declaração de uma listagem: recurso, direção, filtros e se aceita {@code account_id}. Vem da
 * anotação {@link Listing} ou é montada em código.
 *
 * @param resource recurso listado, em snake_case
 * @param direction direção da ordem
 * @param filters filtros aceitos, com nomes distintos
 * @param acceptsAccountId se a operação aceita o {@code account_id} de consulta
 */
public record ListingDeclaration(
    String resource,
    Direction direction,
    List<FilterDeclaration> filters,
    boolean acceptsAccountId) {

  /** Nome de recurso e de filtro: snake_case. */
  private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9]*(_[a-z0-9]+)*");

  /** Nomes que nenhum filtro pode usar. */
  private static final Set<String> RESERVED =
      Set.of(Paging.LIMIT, Paging.CURSOR, Paging.ACCOUNT_ID);

  public ListingDeclaration {
    Objects.requireNonNull(direction, "direction");
    if (!NAME.matcher(resource).matches()) {
      throw new IllegalArgumentException("listing resource must be snake_case");
    }
    filters = List.copyOf(filters);
    Set<String> names = new HashSet<>();
    for (FilterDeclaration filter : filters) {
      if (RESERVED.contains(filter.name()) || !names.add(filter.name())) {
        throw new IllegalArgumentException(
            "filter name must be distinct and not reserved: " + filter.name());
      }
    }
  }

  /** A declaração da anotação. */
  public static ListingDeclaration of(Listing listing) {
    return new ListingDeclaration(
        listing.resource(),
        listing.direction(),
        Arrays.stream(listing.filters())
            .map(filter ->
                new FilterDeclaration(
                    filter.name(), filter.type(), filter.maxLength(), filter.repeatable()))
            .toList(),
        listing.acceptsAccountId());
  }

  /**
   * Parâmetros de consulta que a listagem aceita: {@code limit}, {@code cursor}, os filtros e,
   * quando aceita, {@code account_id}. É o conjunto comparado com o contrato.
   */
  public Set<String> queryParameters() {
    Set<String> names = new LinkedHashSet<>(List.of(Paging.LIMIT, Paging.CURSOR));
    if (acceptsAccountId) {
      names.add(Paging.ACCOUNT_ID);
    }
    filters.forEach(filter -> names.add(filter.name()));
    return names;
  }

  /** O filtro com o nome. */
  Optional<FilterDeclaration> filter(String name) {
    return filters.stream().filter(filter -> filter.name().equals(name)).findFirst();
  }

  /**
   * Um filtro declarado.
   *
   * @param name nome do parâmetro de consulta, em snake_case
   * @param type tipo do valor
   * @param maxLength tamanho máximo do valor, em pontos de código, pelo menos 1
   * @param repeatable se o parâmetro pode vir mais de uma vez
   */
  public record FilterDeclaration(String name, FilterType type, int maxLength, boolean repeatable) {

    public FilterDeclaration {
      Objects.requireNonNull(type, "type");
      if (!NAME.matcher(name).matches()) {
        throw new IllegalArgumentException("filter name must be snake_case");
      }
      if (maxLength < 1) {
        throw new IllegalArgumentException("filter maxLength must be positive: " + name);
      }
    }

    /** Filtro de texto exato, sem repetição. */
    public static FilterDeclaration exact(String name, int maxLength) {
      return new FilterDeclaration(name, FilterType.TEXT, maxLength, false);
    }
  }
}
