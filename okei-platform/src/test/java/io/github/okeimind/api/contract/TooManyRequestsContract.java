package io.github.okeimind.api.contract;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;

/**
 * Os cabeçalhos do 429 no contrato, conferidos pela origem dele. O da credencial traz todos os
 * declarados. O de quem não se autenticou, por falhas repetidas ou numa rota pública, traz só o
 * {@code Retry-After}, e o que falta tem de estar declarado como opcional.
 */
public final class TooManyRequestsContract {

  /** De onde saiu o 429. */
  public enum Origin {
    /** O limite de uma credencial reconhecida. */
    CREDENTIAL,
    /** Falhas de autenticação repetidas. */
    AUTHENTICATION_FAILURES,
    /** O limite por endereço de uma rota pública. */
    PUBLIC_ROUTE
  }

  private static final String RETRY_AFTER = "Retry-After";

  private TooManyRequestsContract() {}

  /** Problemas dos cabeçalhos {@code sent} de um 429 real de {@code origin}; vazio sem nenhum. */
  public static List<String> problems(
      OpenApiContract contract, Origin origin, Collection<String> sent) {
    TreeSet<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    names.addAll(sent);
    JsonNode declared = contract.root().at("/components/responses/TooManyRequests/headers");
    List<String> problems = new ArrayList<>();
    if (!declared.has(RETRY_AFTER)) {
      problems.add("429 does not declare " + RETRY_AFTER);
    }
    if (!names.contains(RETRY_AFTER)) {
      problems.add("429 of " + origin + " without " + RETRY_AFTER);
    }
    for (String header : ContractConventions.RATE_LIMIT_HEADERS) {
      boolean came = names.contains(header);
      if (came != (origin == Origin.CREDENTIAL)) {
        problems.add("429 of " + origin + (came ? " with " : " without ") + header);
      }
      if (came && !declared.has(header)) {
        problems.add("429 does not declare " + header);
      }
      if (!came && !optional(declared.path(header))) {
        problems.add("429 of " + origin + " lacks " + header + ", not declared optional");
      }
    }
    return problems;
  }

  /** Opcional por escrito: sem o {@code required}, quem lê o contrato não sabe que ele falta. */
  static boolean optional(JsonNode header) {
    return header.has("required") && !header.path("required").asBoolean();
  }
}
