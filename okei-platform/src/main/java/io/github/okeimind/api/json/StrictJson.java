package io.github.okeimind.api.json;

import java.io.InputStream;
import java.io.Reader;
import tools.jackson.core.JsonParser;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.type.LogicalType;

/**
 * Leitura estrita do corpo das requisições, montada a partir de outro {@code JsonMapper}, sem
 * alterar o original.
 *
 * <ul>
 *   <li>Campo desconhecido, nome repetido no mesmo objeto e valor de tipo errado são recusados
 *       juntos numa {@link BodyFieldsException}, um item por campo, na ordem do corpo, com o
 *       caminho ({@code items[1].label}). A leitura para no primeiro campo além do teto de itens.
 *   <li>Nome repetido: não vale nem o primeiro nem o último valor.
 *   <li>Caixa diferente ({@code Name} para {@code name}): campo desconhecido.
 *   <li>Tipo errado: texto onde se espera número ou booleano, e número ou booleano onde se espera
 *       texto, são recusados, sem conversão. Número com fração onde se espera inteiro também é
 *       recusado, em vez de truncado.
 *   <li>Tamanho do documento: o parser recusa o corpo acima de {@code maxDocumentLength} bytes,
 *       pelo {@code StreamReadConstraints} do Jackson.
 * </ul>
 */
public final class StrictJson {

  private final JsonMapper mapper;
  private final JsonFactory parsers;
  private final int maxFields;

  private StrictJson(JsonMapper mapper, JsonFactory parsers, int maxFields) {
    this.mapper = mapper;
    this.parsers = parsers;
    this.maxFields = maxFields;
  }

  /**
   * Leitura estrita sobre a configuração de {@code base}.
   *
   * @param maxDocumentLength teto do corpo em bytes, aplicado pelo parser
   * @param maxFields teto de campos recusados na resposta; a leitura para no seguinte
   */
  public static StrictJson of(JsonMapper base, long maxDocumentLength, int maxFields) {
    SimpleModule rootCheck = new SimpleModule("strict-request-body");
    rootCheck.setDeserializerModifier(new StrictBodyDeserializers());
    JsonMapper mapper =
        base.rebuild()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(
                LogicalType.Textual,
                config ->
                    config
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .addHandler(new UnknownFieldCollector())
            .addModule(rootCheck)
            .build();
    JsonFactory factory = (JsonFactory) mapper.tokenStreamFactory();
    StreamReadConstraints constraints =
        factory.streamReadConstraints().rebuild().maxDocumentLength(maxDocumentLength).build();
    JsonFactory parsers = factory.rebuild().streamReadConstraints(constraints).build();
    return new StrictJson(mapper, parsers, maxFields);
  }

  /** O {@code JsonMapper} da leitura estrita, também usado para escrever as respostas. */
  public JsonMapper mapper() {
    return mapper;
  }

  /** Limites do parser do corpo, com o {@code maxDocumentLength}. */
  public StreamReadConstraints streamReadConstraints() {
    return parsers.streamReadConstraints();
  }

  /** Lê o corpo em bytes, em UTF-8, UTF-16 ou UTF-32. */
  public <T> T read(JavaType type, InputStream body) {
    try (JsonParser parser = parsers.createParser(ObjectReadContext.empty(), body)) {
      return read(type, parser);
    }
  }

  /** Lê o corpo já decodificado para texto. */
  public <T> T read(JavaType type, Reader body) {
    try (JsonParser parser = parsers.createParser(ObjectReadContext.empty(), body)) {
      return read(type, parser);
    }
  }

  private <T> T read(JavaType type, JsonParser raw) {
    BodyFields fields = new BodyFields(maxFields);
    ObjectReader reader = mapper.readerFor(type).withAttribute(BodyFields.KEY, fields);
    StrictParser parser = new StrictParser(raw, fields);
    T value = reader.readValue(parser);
    fields.failIfAny(parser);
    return value;
  }
}
