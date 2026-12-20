package io.github.okeimind.api.json;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;

/**
 * Campos recusados de uma leitura, na ordem do corpo. Guarda no máximo {@code limit + 1} campos: ao
 * receber o primeiro além do teto, lança a {@link BodyFieldsException} na hora, e a leitura do
 * corpo para ali.
 */
final class BodyFields {

  /** Chave do atributo da leitura que guarda a instância. */
  static final Object KEY = BodyFields.class;

  private final int limit;
  private final List<BodyField> fields = new ArrayList<>();

  BodyFields(int limit) {
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be positive");
    }
    this.limit = limit;
  }

  /** A instância da leitura em curso, ou nula quando a leitura não é a do corpo estrito. */
  static @Nullable BodyFields of(DeserializationContext context) {
    return context.getAttribute(KEY) instanceof BodyFields fields ? fields : null;
  }

  void add(JsonParser parser, String path, String reason) {
    fields.add(new BodyField(path, reason));
    if (fields.size() > limit) {
      throw new BodyFieldsException(parser, fields);
    }
  }

  boolean isEmpty() {
    return fields.isEmpty();
  }

  /** Lança a recusa com os campos reunidos, se houver algum. */
  void failIfAny(JsonParser parser) {
    if (!fields.isEmpty()) {
      throw new BodyFieldsException(parser, fields);
    }
  }
}
