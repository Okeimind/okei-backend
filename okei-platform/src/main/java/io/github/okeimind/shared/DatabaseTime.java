package io.github.okeimind.shared;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * Regra única de gravação de instantes: o {@code timestamptz} guarda microssegundos, e o instante
 * do {@code Clock} é truncado no microssegundo antes de ir ao banco, nunca arredondado. Assim, um
 * relógio que não volta produz instantes gravados que também não voltam.
 */
public final class DatabaseTime {

  private DatabaseTime() {}

  /** Instante truncado no microssegundo, em UTC, para o parâmetro JDBC. */
  public static OffsetDateTime toColumn(Instant instant) {
    return OffsetDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
  }
}
