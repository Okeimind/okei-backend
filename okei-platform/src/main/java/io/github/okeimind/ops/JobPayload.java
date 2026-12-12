package io.github.okeimind.ops;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Dados de um job: só ids e valores não pessoais.
 *
 * <p>{@link #of} aceita como valor {@link UUID}, número inteiro ({@link Integer}, {@link Long} ou
 * {@link Short}), {@link Boolean}, {@link Instant} e constante de {@link Enum}. Texto livre fica de
 * fora, porque nele caberia telefone, e-mail, token ou OTP em claro; qualquer outro tipo também é
 * recusado. O nome do campo segue o formato {@code camelCase}, com até 63 caracteres.
 */
public final class JobPayload {

  private static final Pattern FIELD_NAME = Pattern.compile("[a-z][A-Za-z0-9]{0,62}");
  private static final int MAX_FIELDS = 32;
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final JobPayload EMPTY = new JobPayload(Map.of());

  /** Valores já normalizados: {@link String} (uuid, instante, enum), {@link Long} ou booleano. */
  private final Map<String, Object> fields;

  private JobPayload(Map<String, Object> fields) {
    this.fields = Collections.unmodifiableMap(fields);
  }

  public static JobPayload empty() {
    return EMPTY;
  }

  /** Monta o payload e recusa campo com nome fora do formato ou valor de tipo não permitido. */
  public static JobPayload of(Map<String, ?> values) {
    Objects.requireNonNull(values, "values");
    checkSize(values.size());
    Map<String, Object> fields = new LinkedHashMap<>();
    values.forEach((name, value) -> {
      checkName(name);
      fields.put(name, normalized(name, value));
    });
    return new JobPayload(fields);
  }

  /** Lê o JSON gravado na fila. Aceita só objeto plano com texto, inteiro ou booleano. */
  public static JobPayload fromJson(String json) {
    Map<?, ?> values;
    try {
      values = JSON.readValue(json, Map.class);
    } catch (JacksonException e) {
      throw new IllegalArgumentException("job payload is not a JSON object", e);
    }
    checkSize(values.size());
    Map<String, Object> fields = new LinkedHashMap<>();
    values.forEach((name, value) -> {
      String field = String.valueOf(name);
      checkName(field);
      fields.put(field, stored(field, value));
    });
    return new JobPayload(fields);
  }

  public String toJson() {
    return JSON.writeValueAsString(fields);
  }

  public boolean has(String name) {
    return fields.containsKey(name);
  }

  public UUID uuid(String name) {
    return UUID.fromString(text(name));
  }

  public Instant instant(String name) {
    return Instant.parse(text(name));
  }

  public <E extends Enum<E>> E constant(String name, Class<E> type) {
    return Enum.valueOf(type, text(name));
  }

  public long number(String name) {
    if (required(name) instanceof Long number) {
      return number;
    }
    throw new IllegalArgumentException("field " + name + " is not a number");
  }

  public boolean flag(String name) {
    if (required(name) instanceof Boolean flag) {
      return flag;
    }
    throw new IllegalArgumentException("field " + name + " is not a boolean");
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof JobPayload payload && fields.equals(payload.fields);
  }

  @Override
  public int hashCode() {
    return fields.hashCode();
  }

  /** Mostra só os nomes dos campos, para o payload não ir parar em log. */
  @Override
  public String toString() {
    return "JobPayload" + fields.keySet();
  }

  private String text(String name) {
    if (required(name) instanceof String text) {
      return text;
    }
    throw new IllegalArgumentException("field " + name + " is not a text value");
  }

  private Object required(String name) {
    Object value = fields.get(name);
    if (value == null) {
      throw new IllegalArgumentException("missing field " + name);
    }
    return value;
  }

  private static void checkSize(int size) {
    if (size > MAX_FIELDS) {
      throw new IllegalArgumentException("job payload takes at most " + MAX_FIELDS + " fields");
    }
  }

  private static void checkName(String name) {
    if (name == null || !FIELD_NAME.matcher(name).matches()) {
      throw new IllegalArgumentException("invalid job payload field name");
    }
  }

  private static Object normalized(String name, Object value) {
    return switch (value) {
      case UUID id -> id.toString();
      case Instant instant -> instant.toString();
      case Enum<?> constant -> constant.name();
      case Long number -> number;
      case Integer number -> number.longValue();
      case Short number -> number.longValue();
      case Boolean flag -> flag;
      case null -> throw new IllegalArgumentException("field " + name + " is null");
      default ->
          throw new IllegalArgumentException(
              "field "
                  + name
                  + " has a type not allowed in a job payload: "
                  + value.getClass().getName());
    };
  }

  private static Object stored(String name, Object value) {
    return switch (value) {
      case String text -> text;
      case Long number -> number;
      case Integer number -> number.longValue();
      case Boolean flag -> flag;
      case null, default ->
          throw new IllegalArgumentException("field " + name + " has an unexpected stored value");
    };
  }
}
