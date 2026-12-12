package io.github.okeimind.api.json;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.type.LogicalType;

/**
 * Monta o {@code JsonMapper} de leitura estrita a partir de outro, sem alterar o original.
 *
 * <ul>
 *   <li>Campo desconhecido: recusado. Todos os campos desconhecidos do corpo são reunidos e saem
 *       juntos numa {@link UnknownFieldsException}, um por campo, com o caminho ({@code
 *       items[1].label}).
 *   <li>Nome repetido no mesmo objeto: recusado com a {@link DuplicateFieldException}; não vale nem
 *       o primeiro nem o último valor.
 *   <li>Caixa diferente ({@code Name} para {@code name}): campo desconhecido.
 *   <li>Tipo errado: texto onde se espera número ou booleano, e número ou booleano onde se espera
 *       texto, são recusados, sem conversão. Número com fração onde se espera inteiro também é
 *       recusado, em vez de truncado.
 * </ul>
 */
public final class StrictJson {

  private StrictJson() {}

  public static JsonMapper mapper(JsonMapper base) {
    SimpleModule rootCheck = new SimpleModule("strict-request-body");
    rootCheck.setDeserializerModifier(new StrictBodyDeserializers());
    return base.rebuild()
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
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
  }
}
