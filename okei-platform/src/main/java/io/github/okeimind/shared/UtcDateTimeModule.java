package io.github.okeimind.shared;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.function.Function;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.StdSerializer;

/**
 * Módulo do Jackson que escreve todo instante em UTC, no formato RFC 3339 com o sufixo {@code Z}
 * (por exemplo {@code 2026-12-11T13:15:30Z}), qualquer que seja a zona do valor, do {@link
 * java.time.Clock} que o criou ou da JVM.
 *
 * <p>Vale para {@link Instant}, {@link OffsetDateTime}, {@link ZonedDateTime} e {@link Date}. A
 * fração de segundo aparece só quando não é zero, com 3, 6 ou 9 dígitos. {@link LocalDateTime} não
 * tem offset e por isso é recusado: a serialização falha.
 */
public final class UtcDateTimeModule extends SimpleModule {

  private static final long serialVersionUID = 1L;

  public UtcDateTimeModule() {
    super("okei-utc-date-time");
    addSerializer(Instant.class, new UtcSerializer<>(Instant.class, Function.identity()));
    addSerializer(
        OffsetDateTime.class, new UtcSerializer<>(OffsetDateTime.class, OffsetDateTime::toInstant));
    addSerializer(
        ZonedDateTime.class, new UtcSerializer<>(ZonedDateTime.class, ZonedDateTime::toInstant));
    addSerializer(Date.class, new UtcSerializer<>(Date.class, Date::toInstant));
    addSerializer(LocalDateTime.class, new RejectingSerializer());
  }

  /** Formata o instante em UTC, RFC 3339, com {@code Z}. */
  public static String format(Instant instant) {
    return DateTimeFormatter.ISO_INSTANT.format(instant);
  }

  private static final class UtcSerializer<T> extends StdSerializer<T> {

    private final Function<T, Instant> toInstant;

    UtcSerializer(Class<T> type, Function<T, Instant> toInstant) {
      super(type);
      this.toInstant = toInstant;
    }

    @Override
    public void serialize(T value, JsonGenerator generator, SerializationContext context) {
      generator.writeString(format(toInstant.apply(value)));
    }
  }

  private static final class RejectingSerializer extends StdSerializer<LocalDateTime> {

    RejectingSerializer() {
      super(LocalDateTime.class);
    }

    @Override
    public void serialize(
        LocalDateTime value, JsonGenerator generator, SerializationContext context) {
      context.reportBadDefinition(
          LocalDateTime.class,
          "LocalDateTime has no offset and cannot be written; use Instant or OffsetDateTime");
    }
  }
}
