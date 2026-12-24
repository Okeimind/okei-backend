package io.github.okeimind.api.json;

import java.util.Collection;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.TokenStreamContext;
import tools.jackson.core.exc.InputCoercionException;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.deser.std.DelegatingDeserializer;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.type.ArrayType;
import tools.jackson.databind.type.CollectionType;
import tools.jackson.databind.type.MapType;

/**
 * Envolve os leitores de valor, de objeto, de mapa, de lista e de array da leitura estrita.
 *
 * <ul>
 *   <li>Na entrada de um objeto, ou depois do nome do tipo num objeto polimórfico, passa ao {@link
 *       StrictParser} os nomes que o tipo declara.
 *   <li>Valor de tipo errado fora da raiz vai para o {@link BodyFields} com o motivo {@code
 *       invalid_format}, e a leitura segue com o valor nulo do tipo, para os outros campos também
 *       aparecerem. Só quando o leitor recusou o valor sem consumir nada dele; senão a exceção
 *       segue.
 *   <li>Ao terminar o valor da raiz, recusa o corpo com todos os campos reunidos.
 * </ul>
 */
final class StrictBodyDeserializers extends ValueDeserializerModifier {

  private static final long serialVersionUID = 1L;

  @Override
  public ValueDeserializer<?> modifyDeserializer(
      DeserializationConfig config,
      BeanDescription.Supplier description,
      ValueDeserializer<?> deserializer) {
    return new RootCheck(deserializer);
  }

  @Override
  public ValueDeserializer<?> modifyCollectionDeserializer(
      DeserializationConfig config,
      CollectionType type,
      BeanDescription.Supplier description,
      ValueDeserializer<?> deserializer) {
    return new RootCheck(deserializer);
  }

  @Override
  public ValueDeserializer<?> modifyMapDeserializer(
      DeserializationConfig config,
      MapType type,
      BeanDescription.Supplier description,
      ValueDeserializer<?> deserializer) {
    return new RootCheck(deserializer);
  }

  @Override
  public ValueDeserializer<?> modifyArrayDeserializer(
      DeserializationConfig config,
      ArrayType type,
      BeanDescription.Supplier description,
      ValueDeserializer<?> deserializer) {
    return new RootCheck(deserializer);
  }

  static final class RootCheck extends DelegatingDeserializer {

    private static final long serialVersionUID = 1L;

    RootCheck(ValueDeserializer<?> delegate) {
      super(delegate);
    }

    @Override
    protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
      return new RootCheck(delegate);
    }

    @Override
    public @Nullable Object deserialize(JsonParser parser, DeserializationContext context) {
      return read(parser, context, () -> super.deserialize(parser, context));
    }

    @Override
    public @Nullable Object deserialize(
        JsonParser parser, DeserializationContext context, Object intoValue) {
      return read(parser, context, () -> super.deserialize(parser, context, intoValue));
    }

    private @Nullable Object read(
        JsonParser parser, DeserializationContext context, Supplier<@Nullable Object> reader) {
      BodyFields fields = BodyFields.of(context);
      JsonToken entry = parser.currentToken();
      TokenStreamContext place = parser.streamReadContext();
      if ((entry == JsonToken.START_OBJECT || entry == JsonToken.PROPERTY_NAME)
          && parser instanceof StrictParser strict) {
        Collection<Object> known = getDelegatee().getKnownPropertyNames();
        if (known != null) {
          strict.expect(known);
        }
      }
      Object value;
      try {
        value = reader.get();
      } catch (MismatchedInputException | InputCoercionException refused) {
        if (fields == null || !refusedWithoutReading(parser, entry, place)) {
          throw refused;
        }
        fields.add(parser, FieldPaths.valuePath(parser), BodyField.INVALID_FORMAT);
        if (entry == JsonToken.START_OBJECT || entry == JsonToken.START_ARRAY) {
          parser.skipChildren();
        }
        return getNullValue(context);
      }
      if (fields != null && parser.streamReadContext().inRoot()) {
        fields.failIfAny(parser);
      }
      return value;
    }

    /**
     * O leitor recusou o valor parado onde começou, fora da raiz: dá para pular o valor e seguir.
     */
    private static boolean refusedWithoutReading(
        JsonParser parser, @Nullable JsonToken entry, TokenStreamContext place) {
      return entry != null
          && parser.currentToken() == entry
          && parser.streamReadContext() == place
          && !FieldPaths.valuePath(parser).isEmpty();
    }
  }
}
