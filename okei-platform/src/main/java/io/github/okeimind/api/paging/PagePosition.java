package io.github.okeimind.api.paging;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Posição de um item na ordem {@code (created_at, id)}: o que o cursor leva. O instante tem a
 * precisão de microssegundo da coluna {@code timestamptz}; um instante com fração abaixo do
 * microssegundo é recusado, em vez de truncado.
 *
 * <p>O {@link #toString()} não mostra os valores.
 *
 * @param createdAt instante de criação do item, em microssegundos
 * @param id identificador do item
 */
public record PagePosition(Instant createdAt, UUID id) {

  public PagePosition {
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(id, "id");
    if (createdAt.getNano() % 1_000 != 0) {
      throw new IllegalArgumentException("createdAt must have microsecond precision");
    }
  }

  @Override
  public String toString() {
    return "PagePosition[redacted]";
  }
}
