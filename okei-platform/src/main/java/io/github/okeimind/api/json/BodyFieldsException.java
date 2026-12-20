package io.github.okeimind.api.json;

import java.util.List;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DatabindException;

/**
 * Corpo com campos recusados: desconhecidos, repetidos ou de tipo errado, na ordem em que aparecem
 * no corpo. A mensagem é fixa: os nomes vêm do cliente e saem só por {@link #fields()}, para quem
 * os filtra antes de responder.
 *
 * <p>A lista tem no máximo o teto de itens da resposta mais um: a leitura para no primeiro campo
 * além do teto, que serve só para saber que houve corte.
 */
public final class BodyFieldsException extends DatabindException {

  private static final long serialVersionUID = 1L;

  private final transient List<BodyField> fields;

  BodyFieldsException(JsonParser parser, List<BodyField> fields) {
    super(parser, "Invalid fields in the request body");
    this.fields = List.copyOf(fields);
  }

  /** Campos recusados, na ordem do corpo. */
  public List<BodyField> fields() {
    return fields;
  }
}
