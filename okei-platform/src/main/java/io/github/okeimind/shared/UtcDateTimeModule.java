package io.github.okeimind.shared;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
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
 * <p>Vale para {@link Instant}, {@link OffsetDateTime}, {@link ZonedDateTime} e {@link Date}, como
 * valor e como chave de mapa. {@link OffsetTime}, como valor ou chave, sai convertido para UTC com
 * {@code Z} ({@code 13:15:30Z}). A fração de segundo aparece só quando não é zero, com 3, 6 ou 9
 * dígitos. {@link LocalDateTime} não tem offset e por isso é recusado, como valor e como chave: a
 * serialização falha.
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
    addSerializer(
        OffsetTime.class, new TextSerializer<>(OffsetTime.class, UtcDateTimeModule::format));
    addSerializer(LocalDateTime.class, new RejectingSerializer());
    addKeySerializer(Instant.class, new KeySerializer<>(Instant.class, UtcDateTimeModule::format));
    addKeySerializer(
        Date.class, new KeySerializer<>(Date.class, value -> format(value.toInstant())));
    addKeySerializer(
        OffsetDateTime.class,
        new KeySerializer<>(OffsetDateTime.class, value -> format(value.toInstant())));
    addKeySerializer(
        ZonedDateTime.class,
        new KeySerializer<>(ZonedDateTime.class, value -> format(value.toInstant())));
    addKeySerializer(
        OffsetTime.class, new KeySerializer<>(OffsetTime.class, UtcDateTimeModule::format));
    addKeySerializer(LocalDateTime.class, new RejectingSerializer());
  }

  /** Formata o instante em UTC, RFC 3339, com {@code Z}. */
  public static String format(Instant instant) {
    return DateTimeFormatter.ISO_INSTANT.format(instant);
  }

  /**
   * Formata a hora em UTC com {@code Z}, por exemplo {@code 13:15:30Z}, com a fração de segundo
   * igual à de {@link #format(Instant)}.
   */
  static String format(OffsetTime time) {
    Instant onEpochDay =
        time.withOffsetSameInstant(ZoneOffset.UTC).atDate(LocalDate.EPOCH).toInstant();
    String dateAndTime = format(onEpochDay);
    return dateAndTime.substring(dateAndTime.indexOf('T') + 1);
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

  private static final class TextSerializer<T> extends StdSerializer<T> {

    private final Function<T, String> format;

    TextSerializer(Class<T> type, Function<T, String> format) {
      super(type);
      this.format = format;
    }

    @Override
    public void serialize(T value, JsonGenerator generator, SerializationContext context) {
      generator.writeString(format.apply(value));
    }
  }

  /** Escreve o valor como nome de campo, para data usada como chave de mapa. */
  private static final class KeySerializer<T> extends StdSerializer<T> {

    private final Function<T, String> format;

    KeySerializer(Class<T> type, Function<T, String> format) {
      super(type);
      this.format = format;
    }

    @Override
    public void serialize(T value, JsonGenerator generator, SerializationContext context) {
      generator.writeName(format.apply(value));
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
