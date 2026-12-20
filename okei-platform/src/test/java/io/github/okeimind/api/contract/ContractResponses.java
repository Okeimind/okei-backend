package io.github.okeimind.api.contract;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialect;
import com.networknt.schema.dialect.Dialects;
import com.networknt.schema.keyword.AnnotationKeyword;
import io.github.okeimind.api.contract.OpenApiContract.Operation;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Valida o corpo de uma resposta real contra o esquema da operação no contrato. A validação é de
 * mundo fechado: objeto sem {@code additionalProperties} nem {@code unevaluatedProperties}
 * explícito recusa campo que o contrato não declara. Quem quer objeto aberto declara {@code
 * additionalProperties: true}, como o {@code data} do evento.
 */
final class ContractResponses {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /**
   * JSON Schema 2020-12 em que palavra desconhecida ({@code components}, {@code x-resource}, {@code
   * example}) é só anotação, sem aviso no log a cada validação.
   */
  private static final Dialect DIALECT =
      Dialect.builder(Dialects.getDraft202012())
          .unknownKeywordFactory((keyword, context) -> new AnnotationKeyword(keyword))
          .build();

  private ContractResponses() {}

  /**
   * Problemas do corpo {@code body} na resposta {@code status} da operação; vazio quando valida.
   */
  static List<String> problems(
      OpenApiContract contract, String operationId, int status, String body) {
    Operation operation = contract.operation(operationId);
    JsonNode response =
        contract.resolve(operation.node().path("responses").path(Integer.toString(status)));
    JsonNode schema = response.path("content").path("application/json").path("schema");
    if (schema.isMissingNode()) {
      return List.of("no application/json schema for " + operation + " " + status);
    }
    ObjectNode document = JSON.createObjectNode();
    document.set("components", closed(contract.root().path("components").deepCopy()));
    document.setAll((ObjectNode) closed(schema.deepCopy()));
    Schema validator = SchemaRegistry.withDefaultDialect(DIALECT).getSchema(document);
    List<Error> errors = validator.validate(JSON.readTree(body));
    return errors.stream()
        .map(error -> error.getInstanceLocation() + " " + error.getMessage())
        .toList();
  }

  /**
   * Problemas do corpo {@code body} contra o esquema {@code Error} do contrato, com o mesmo
   * validador de JSON Schema 2020-12 e o mesmo mundo fechado; vazio quando valida.
   */
  static List<String> errorProblems(OpenApiContract contract, String body) {
    ObjectNode document = JSON.createObjectNode();
    document.set("components", closed(contract.root().path("components").deepCopy()));
    document.put("$ref", "#/components/schemas/Error");
    Schema validator = SchemaRegistry.withDefaultDialect(DIALECT).getSchema(document);
    return validator.validate(JSON.readTree(body)).stream()
        .map(error -> error.getInstanceLocation() + " " + error.getMessage())
        .toList();
  }

  /** Fecha todo objeto de esquema sem regra explícita para campos não declarados. */
  private static JsonNode closed(JsonNode node) {
    if (node instanceof ObjectNode object) {
      boolean schemaObject =
          object.has("properties") || "object".equals(object.path("type").asString(""));
      if (schemaObject
          && !object.has("additionalProperties")
          && !object.has("unevaluatedProperties")) {
        object.put("unevaluatedProperties", false);
      }
      for (Map.Entry<String, JsonNode> entry : object.properties()) {
        closed(entry.getValue());
      }
    } else if (node.isArray()) {
      node.forEach(ContractResponses::closed);
    }
    return node;
  }
}
