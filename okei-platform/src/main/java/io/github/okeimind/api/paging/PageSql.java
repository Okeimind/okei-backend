package io.github.okeimind.api.paging;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pedaços do SQL de uma página, para o repositório da listagem montar a consulta com parâmetros
 * nomeados ({@code NamedParameterJdbcTemplate}):
 *
 * <pre>{@code
 * SELECT ... FROM envelope WHERE <where()> ORDER BY <orderBy()> <limit()>
 * }</pre>
 *
 * <p>A página seguinte vem da comparação de linha no banco, {@code (created_at, id) < (:a, :b)} (ou
 * {@code >} na ordem crescente), com a ordem do PostgreSQL para {@code uuid}. Não há {@code OFFSET}
 * nem corte da ordem no Java. Cada filtro de texto é uma igualdade com o valor ligado como
 * parâmetro ({@code coluna = :valor}, ou {@code coluna IN (:valores)} no filtro repetível), nunca
 * concatenado nem transformado em {@code LIKE}. Os parâmetros levam o prefixo {@code okei_page_}.
 */
public final class PageSql {

  /** Nome de coluna aceito: identificador simples, com o alias da tabela opcional. */
  private static final Pattern COLUMN = Pattern.compile("([a-z_][a-z0-9_]*\\.)?[a-z_][a-z0-9_]*");

  static final String CREATED_AT = "okei_page_created_at";
  static final String ID = "okei_page_id";
  static final String FETCH = "okei_page_fetch";
  static final String FILTER = "okei_page_filter_";

  private final String where;
  private final String orderBy;
  private final Map<String, Object> parameters;

  PageSql(
      PageRequest request,
      String createdAtColumn,
      String idColumn,
      Map<String, String> filterColumns) {
    String createdAt = column(createdAtColumn);
    String id = column(idColumn);
    Direction direction = request.direction();
    Map<String, Object> values = new LinkedHashMap<>();
    List<String> conditions = new ArrayList<>();
    request
        .after()
        .ifPresent(position -> {
          conditions.add(
              "(%s, %s) %s (:%s, :%s)".formatted(createdAt, id, direction.after(), CREATED_AT, ID));
          values.put(CREATED_AT, OffsetDateTime.ofInstant(position.createdAt(), ZoneOffset.UTC));
          values.put(ID, position.id());
        });
    ListingDeclaration listing = request.listing();
    Set<String> declared = new HashSet<>();
    listing.filters().forEach(filter -> declared.add(filter.name()));
    if (!declared.equals(filterColumns.keySet())) {
      throw new IllegalArgumentException(
          "filter columns must map exactly the declared filters " + declared);
    }
    int index = 0;
    for (ListingDeclaration.FilterDeclaration filter : listing.filters()) {
      List<String> filterValues = request.filters().getOrDefault(filter.name(), List.of());
      if (filterValues.isEmpty()) {
        continue;
      }
      String column = column(Objects.requireNonNull(filterColumns.get(filter.name())));
      String parameter = FILTER + index++;
      if (filter.repeatable()) {
        conditions.add("%s IN (:%s)".formatted(column, parameter));
        values.put(parameter, filterValues);
      } else {
        conditions.add("%s = :%s".formatted(column, parameter));
        values.put(parameter, filterValues.getFirst());
      }
    }
    values.put(FETCH, request.fetchSize());
    this.where = conditions.isEmpty() ? "TRUE" : String.join(" AND ", conditions);
    this.orderBy = "%s %s, %s %s".formatted(createdAt, direction.order(), id, direction.order());
    this.parameters = Collections.unmodifiableMap(values);
  }

  /** Condição da página e dos filtros, para o {@code WHERE}; {@code TRUE} quando não há nenhuma. */
  public String where() {
    return where;
  }

  /** Ordem total da listagem, para o {@code ORDER BY}. */
  public String orderBy() {
    return orderBy;
  }

  /** O {@code LIMIT} com {@code limit + 1} linhas. */
  public String limit() {
    return "LIMIT :" + FETCH;
  }

  /** Valores dos parâmetros nomeados usados em {@link #where()} e {@link #limit()}. */
  public Map<String, Object> parameters() {
    return parameters;
  }

  @Override
  public String toString() {
    return "PageSql[where=" + where + ", orderBy=" + orderBy + "]";
  }

  private static String column(String name) {
    if (!COLUMN.matcher(name).matches()) {
      throw new IllegalArgumentException("invalid column name");
    }
    return name;
  }
}
