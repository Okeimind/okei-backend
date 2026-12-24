package io.github.okeimind.api.error;

import io.github.okeimind.api.error.ViolationPaths.Element;
import io.github.okeimind.api.error.ViolationPaths.Property;
import io.github.okeimind.api.error.ViolationPaths.Step;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.springframework.core.MethodParameter;
import org.springframework.util.StringUtils;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.introspect.BeanPropertyDefinition;
import tools.jackson.databind.introspect.ClassIntrospector;
import tools.jackson.databind.json.JsonMapper;

/**
 * Nome e lugar de um campo no esquema do corpo, a partir do caminho no DTO. O nome é o que o
 * Jackson do contexto usa para a propriedade ({@code @JsonProperty} ou a regra de nomes), nunca o
 * nome Java. O lugar é a posição de cada propriedade na declaração do DTO: os componentes do record
 * ou os campos da classe, os da superclasse antes. A ordem das propriedades do Jackson não serve,
 * porque o Jackson 3 as põe em ordem alfabética.
 */
final class JsonFieldNames {

  /** Propriedade que o DTO não declara: depois das declaradas, na ordem recebida. */
  private static final int UNDECLARED = Integer.MAX_VALUE;

  private final JsonMapper json;
  private final Map<JavaType, Map<String, Mapped>> byType = new ConcurrentHashMap<>();

  JsonFieldNames(JsonMapper json) {
    this.json = json;
  }

  /**
   * Campo no JSON: o caminho a partir da raiz do corpo, vazio quando é o próprio corpo, e a posição
   * de cada passo, para ordenar pelo esquema.
   */
  record Located(String name, List<Integer> order) {}

  /** Propriedade de um DTO como o Jackson a lê; o nome é nulo quando o Jackson não a lê. */
  private record Mapped(@Nullable String name, int position, @Nullable JavaType type) {}

  /** Tipo da raiz do corpo: o declarado no parâmetro ou, se o valor é de um subtipo, o do valor. */
  JavaType rootType(MethodParameter parameter, @Nullable Object value) {
    JavaType declared = json.getTypeFactory().constructType(parameter.getGenericParameterType());
    if (value == null || declared.isContainerType() || declared.hasRawClass(value.getClass())) {
      return declared;
    }
    return json.getTypeFactory().constructType(value.getClass());
  }

  /**
   * O campo do caminho dado. Sem o tipo da raiz (parâmetro ligado por outra coisa que não o JSON),
   * os nomes do caminho ficam. Uma propriedade do DTO que o Jackson não lê não existe para o
   * cliente, e o campo passa a ser o objeto que a contém.
   */
  Located locate(List<Step> steps, @Nullable JavaType root) {
    StringBuilder name = new StringBuilder();
    List<Integer> order = new ArrayList<>();
    JavaType type = root;
    for (Step step : steps) {
      switch (step) {
        case Element element -> {
          ViolationPaths.append(name, element);
          order.add(element.index() == null ? 0 : element.index());
          type = type == null ? null : type.getContentType();
        }
        case Property property -> {
          Mapped mapped = find(type, property.name());
          if (mapped.name() == null) {
            return new Located(name.toString(), order);
          }
          ViolationPaths.append(name, mapped.name());
          order.add(mapped.position());
          type = mapped.type();
        }
      }
    }
    return new Located(name.toString(), order);
  }

  private Mapped find(@Nullable JavaType type, String property) {
    JavaType bean = type;
    while (bean != null && (bean.isContainerType() || bean.isReferenceType())) {
      bean = bean.getContentType();
    }
    Mapped given = new Mapped(property, UNDECLARED, null);
    if (bean == null) {
      return given;
    }
    Mapped mapped = byType.computeIfAbsent(bean, this::propertiesOf).get(property);
    if (mapped != null) {
      return mapped;
    }
    return hasGetter(bean.getRawClass(), property) ? new Mapped(null, UNDECLARED, null) : given;
  }

  private Map<String, Mapped> propertiesOf(JavaType type) {
    List<String> declared = declaredNames(type.getRawClass());
    Map<String, Mapped> properties = new LinkedHashMap<>();
    for (String name : declared) {
      properties.put(name, new Mapped(null, UNDECLARED, null));
    }
    DeserializationConfig config = json.deserializationConfig();
    ClassIntrospector introspector = config.classIntrospectorInstance().forOperation(config);
    for (BeanPropertyDefinition property :
        introspector
            .introspectForDeserialization(type, introspector.introspectClassAnnotations(type))
            .findProperties()) {
      if (property.couldDeserialize()) {
        int position = declared.indexOf(property.getInternalName());
        properties.put(
            property.getInternalName(),
            new Mapped(
                property.getName(),
                position < 0 ? UNDECLARED : position,
                property.getPrimaryType()));
      }
    }
    return properties;
  }

  private static List<String> declaredNames(Class<?> type) {
    if (type.isRecord()) {
      return Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).toList();
    }
    List<String> names = new ArrayList<>();
    for (Class<?> level = type; level != null; level = level.getSuperclass()) {
      names.addAll(
          0,
          Arrays.stream(level.getDeclaredFields())
              .filter(field -> !field.isSynthetic())
              .map(Field::getName)
              .toList());
    }
    return names;
  }

  private static boolean hasGetter(Class<?> type, String property) {
    String suffix = StringUtils.capitalize(property);
    Set<String> getters = Set.of("get" + suffix, "is" + suffix);
    return Arrays.stream(type.getMethods())
        .filter(method -> method.getParameterCount() == 0)
        .map(Method::getName)
        .anyMatch(getters::contains);
  }
}
