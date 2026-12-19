package io.github.okeimind.api.json;

import java.util.Deque;
import java.util.List;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.deser.std.DelegatingDeserializer;
import tools.jackson.databind.type.ArrayType;
import tools.jackson.databind.type.CollectionType;
import tools.jackson.databind.type.MapType;

/**
 * Envolve os leitores de objeto, de mapa, de lista e de array. Ao terminar o valor da raiz, recusa
 * o corpo com todos os campos desconhecidos que o {@link UnknownFieldCollector} reuniu. Troca a
 * recusa de nome repetido do parser pela {@link DuplicateFieldException}, com o caminho do campo.
 */
final class StrictBodyDeserializers extends ValueDeserializerModifier {

  private static final long serialVersionUID = 1L;

  /** Início da mensagem do Jackson para nome repetido com {@code STRICT_DUPLICATE_DETECTION}. */
  private static final String DUPLICATE_MESSAGE = "Duplicate Object property";

  @Override
  public ValueDeserializer<?> modifyDeserializer(
      DeserializationConfig config,
      BeanDescription.Supplier description,
      ValueDeserializer<?> deserializer) {
    return new RootCheck(deserializer, true);
  }

  @Override
  public ValueDeserializer<?> modifyCollectionDeserializer(
      DeserializationConfig config,
      CollectionType type,
      BeanDescription.Supplier description,
      ValueDeserializer<?> deserializer) {
    return new RootCheck(deserializer, false);
  }

  @Override
  public ValueDeserializer<?> modifyMapDeserializer(
      DeserializationConfig config,
      MapType type,
      BeanDescription.Supplier description,
      ValueDeserializer<?> deserializer) {
    return new RootCheck(deserializer, false);
  }

  @Override
  public ValueDeserializer<?> modifyArrayDeserializer(
      DeserializationConfig config,
      ArrayType type,
      BeanDescription.Supplier description,
      ValueDeserializer<?> deserializer) {
    return new RootCheck(deserializer, false);
  }

  static final class RootCheck extends DelegatingDeserializer {

    private static final long serialVersionUID = 1L;

    /** Leitor de objeto, que anota o caminho do objeto na entrada. */
    private final boolean object;

    RootCheck(ValueDeserializer<?> delegate, boolean object) {
      super(delegate);
      this.object = object;
    }

    @Override
    protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
      return new RootCheck(delegate, object);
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
      boolean entered = object && entersAnObject(parser);
      Deque<String> objects = UnknownFieldCollector.objectPaths(context);
      if (entered) {
        objects.push(FieldPaths.objectPath(parser));
      }
      Object value;
      try {
        value = reader.get();
      } catch (StreamReadException error) {
        throw duplicateOr(error, parser);
      } finally {
        if (entered) {
          objects.pop();
        }
      }
      failOnUnknownFieldsAtTheRoot(parser, context);
      return value;
    }

    private static boolean entersAnObject(JsonParser parser) {
      JsonToken token = parser.currentToken();
      return token == JsonToken.START_OBJECT || token == JsonToken.PROPERTY_NAME;
    }

    private static RuntimeException duplicateOr(StreamReadException error, JsonParser parser) {
      String message = error.getOriginalMessage();
      String name = parser.currentName();
      if (message != null && message.startsWith(DUPLICATE_MESSAGE) && name != null) {
        return new DuplicateFieldException(parser, FieldPaths.of(parser, name));
      }
      return error;
    }

    private static void failOnUnknownFieldsAtTheRoot(
        JsonParser parser, DeserializationContext context) {
      if (!parser.streamReadContext().inRoot()) {
        return;
      }
      List<String> unknown = UnknownFieldCollector.collected(context);
      if (!unknown.isEmpty()) {
        throw new UnknownFieldsException(parser, unknown);
      }
    }
  }
}
