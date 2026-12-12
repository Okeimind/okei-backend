package io.github.okeimind.api.json;

import java.util.List;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DatabindException;

/**
 * Corpo com campos desconhecidos. A mensagem é fixa: os nomes vêm do cliente e saem só por {@link
 * #fields()}, para quem os filtra antes de responder.
 */
public final class UnknownFieldsException extends DatabindException {

  private static final long serialVersionUID = 1L;

  private final List<String> fields;

  UnknownFieldsException(JsonParser parser, List<String> fields) {
    super(parser, "Unknown fields in the request body");
    this.fields = List.copyOf(fields);
  }

  /** Caminho de cada campo desconhecido, na ordem do corpo. */
  public List<String> fields() {
    return fields;
  }
}
