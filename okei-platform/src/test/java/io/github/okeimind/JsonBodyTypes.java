package io.github.okeimind;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.deser.ValueInstantiator;
import tools.jackson.databind.deser.bean.BeanDeserializerBase;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/**
 * Como o Jackson cria um tipo a partir do corpo. Pergunta ao leitor que o próprio Jackson monta, e
 * não às anotações, porque ele também trata como delegante um criador de um argumento sem modo
 * declarado.
 */
final class JsonBodyTypes {

  private static final Map<Class<?>, ValueInstantiator> CREATORS = new ConcurrentHashMap<>();

  private static final JsonMapper JSON =
      JsonMapper.builder()
          .addModule(new SimpleModule("creators").setDeserializerModifier(new Creators()))
          .build();

  private JsonBodyTypes() {}

  /**
   * O tipo só é lido de um objeto JSON, campo a campo. Falso quando um criador recebe o corpo
   * inteiro, seja texto, número, booleano, lista ou outro tipo, e quando o Jackson não o lê como
   * bean.
   */
  static boolean readsOnlyFields(Class<?> type) {
    try {
      JSON.readerFor(type).readValue("null");
    } catch (JacksonException unreadable) {
      return false;
    }
    ValueInstantiator creator = CREATORS.get(type);
    return creator != null
        && !creator.canCreateUsingDelegate()
        && !creator.canCreateUsingArrayDelegate()
        && !creator.canCreateFromString()
        && !creator.canCreateFromInt()
        && !creator.canCreateFromLong()
        && !creator.canCreateFromBigInteger()
        && !creator.canCreateFromDouble()
        && !creator.canCreateFromBigDecimal()
        && !creator.canCreateFromBoolean();
  }

  /** Guarda como cada bean é criado, na hora em que o Jackson monta o leitor dele. */
  private static final class Creators extends ValueDeserializerModifier {

    private static final long serialVersionUID = 1L;

    @Override
    public ValueDeserializer<?> modifyDeserializer(
        DeserializationConfig config,
        BeanDescription.Supplier description,
        ValueDeserializer<?> deserializer) {
      if (deserializer instanceof BeanDeserializerBase bean) {
        CREATORS.put(description.getBeanClass(), bean.getValueInstantiator());
      }
      return deserializer;
    }
  }
}
