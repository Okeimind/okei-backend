package io.github.okeimind.api.json;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.DeserializationProblemHandler;

/**
 * Segunda rede para campo desconhecido: o {@link StrictParser} já tira da leitura o campo que o
 * tipo do objeto não declara, e este tratador só recebe o que chega por outro caminho, como um
 * objeto lido de um trecho guardado. Registra o campo no {@link BodyFields} e pula o valor sem
 * entregá-lo ao objeto.
 */
final class UnknownFieldCollector extends DeserializationProblemHandler {

  @Override
  public boolean handleUnknownProperty(
      DeserializationContext context,
      JsonParser parser,
      ValueDeserializer<?> deserializer,
      Object beanOrClass,
      String propertyName) {
    BodyFields fields = BodyFields.of(context);
    if (fields == null) {
      return false;
    }
    fields.add(parser, FieldPaths.of(parser, propertyName), BodyField.UNKNOWN);
    parser.skipChildren();
    return true;
  }
}
