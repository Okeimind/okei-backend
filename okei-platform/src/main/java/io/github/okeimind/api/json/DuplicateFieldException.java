package io.github.okeimind.api.json;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.DatabindException;

/**
 * Nome repetido no mesmo objeto do corpo. A mensagem é fixa: o nome vem do cliente e sai só por
 * {@link #field()}, para quem o filtra antes de responder.
 */
public final class DuplicateFieldException extends DatabindException {

  private static final long serialVersionUID = 1L;

  private final String field;

  DuplicateFieldException(JsonParser parser, String field) {
    super(parser, "Duplicate field in the request body");
    this.field = field;
  }

  /** Caminho do campo repetido. */
  public String field() {
    return field;
  }
}
