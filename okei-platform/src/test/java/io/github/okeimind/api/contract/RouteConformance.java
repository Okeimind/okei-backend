package io.github.okeimind.api.contract;

import io.github.okeimind.api.contract.MvcRoutes.Route;
import io.github.okeimind.api.contract.OpenApiContract.Operation;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import tools.jackson.databind.JsonNode;

/**
 * Compara, nos dois sentidos, as rotas do Spring MVC com as operações do contrato, pelo método e
 * pelo caminho com o nome das variáveis; o escopo declarado no método do controller com o {@code
 * x-scopes} da operação; o {@code @RequiresTargetAccount} do método com o {@code x-target-account:
 * required} da operação; e, nas operações de listagem, os parâmetros de consulta que a listagem
 * declara com os do contrato.
 */
final class RouteConformance {

  /**
   * Rota fora da comparação, com o motivo. A exceção de rota implícita ({@code mapped} falso) só
   * registra o motivo: ela não cobre nenhuma rota do mapeamento.
   */
  record Exception(String method, String pattern, String reason, boolean mapped) {

    boolean covers(Route route) {
      if (!mapped) {
        return false;
      }
      boolean methodMatches = method.equals(MvcRoutes.ANY_METHOD) || method.equals(route.method());
      PathPattern parsed = PathPatternParser.defaultInstance.parse(pattern);
      return methodMatches && parsed.matches(PathContainer.parsePath(route.path()));
    }
  }

  /**
   * Lista fixa de exceções. As rotas de {@code HEAD} e {@code OPTIONS} implícitas não aparecem no
   * mapeamento; ficam aqui para registro, e uma declarada à mão em {@code /v1} é comparada como
   * qualquer outra.
   */
  static final List<Exception> EXCEPTIONS =
      List.of(
          new Exception(
              "HEAD",
              "/v1/**",
              "implícita: o Spring MVC responde HEAD em toda rota GET, sem mapeamento próprio",
              false),
          new Exception(
              "OPTIONS",
              "/v1/**",
              "implícita: o Spring MVC responde OPTIONS com o Allow, sem mapeamento próprio",
              false),
          new Exception(
              MvcRoutes.ANY_METHOD,
              "/actuator/health/**",
              "saúde do actuator, fora de /v1 e fora do contrato de integração",
              true),
          new Exception(
              MvcRoutes.ANY_METHOD,
              "/error",
              "despacho de erro do contêiner, fora de /v1; responde no modelo de erro",
              true),
          new Exception(
              MvcRoutes.ANY_METHOD,
              "/v1/test/**",
              "controller só de teste da autenticação por chave; não entra no jar",
              true));

  private RouteConformance() {}

  /** Divergências entre as rotas e o contrato; vazia quando os dois batem. */
  static List<String> divergences(OpenApiContract contract, List<Route> routes) {
    List<String> divergences = new ArrayList<>();
    List<Operation> operations = contract.operations();
    Set<Operation> routed = new LinkedHashSet<>();
    for (Route route : routes) {
      if (EXCEPTIONS.stream().anyMatch(exception -> exception.covers(route))) {
        continue;
      }
      if (!route.path().startsWith(OpenApiContract.SERVER + "/")) {
        divergences.add("route outside /v1 and outside the exception list: " + route);
        continue;
      }
      if (isWildcard(route.path())) {
        divergences.add("wildcard route under /v1: " + route);
        continue;
      }
      if (route.method().equals(MvcRoutes.ANY_METHOD)) {
        divergences.add("route without a declared method: " + route);
        continue;
      }
      Optional<Operation> operation = matching(operations, route);
      if (operation.isEmpty()) {
        divergences.add("route not in the contract: " + route);
        continue;
      }
      routed.add(operation.get());
      if (operation.get().planned()) {
        divergences.add("planned operation has a route: " + operation.get());
      } else {
        divergences.addAll(scopeDivergences(operation.get(), route));
        divergences.addAll(targetDivergences(operation.get(), route));
        divergences.addAll(queryDivergences(contract, operation.get(), route));
      }
    }
    for (Operation operation : operations) {
      if (!operation.planned() && !routed.contains(operation)) {
        divergences.add("implemented operation without a route: " + operation);
      }
    }
    return divergences;
  }

  /** Número de operações {@code planned}. */
  static long planned(OpenApiContract contract) {
    return contract.operations().stream().filter(Operation::planned).count();
  }

  private static Optional<Operation> matching(List<Operation> operations, Route route) {
    return operations.stream()
        .filter(operation -> operation.method().equals(route.method()))
        .filter(operation -> operation.route().equals(route.path()))
        .findFirst();
  }

  private static List<String> scopeDivergences(Operation operation, Route route) {
    Set<String> declared = new LinkedHashSet<>();
    for (JsonNode scope : operation.node().path("x-scopes")) {
      declared.add(scope.asString(""));
    }
    if (route.scope() == null) {
      return List.of("route without an api scope: " + route);
    }
    if (!declared.equals(Set.of(route.scope()))) {
      return List.of(
          "scope of "
              + route
              + " is "
              + route.scope()
              + " but the contract declares "
              + declared
              + " for "
              + operation);
    }
    return List.of();
  }

  private static List<String> targetDivergences(Operation operation, Route route) {
    boolean marked =
        "required".equals(operation.node().path(ContractConventions.TARGET_ACCOUNT).asString(""));
    if (marked == route.requiresTarget()) {
      return List.of();
    }
    return List.of(
        "target account of "
            + route
            + (route.requiresTarget() ? " is required" : " is not required")
            + " but the contract "
            + (marked ? "marks " : "does not mark ")
            + operation);
  }

  /**
   * Operação de listagem (a resposta 200 é um esquema {@code ...List}): o método declara a listagem
   * com {@code @Listing}, e o conjunto de parâmetros de consulta que ela aceita, somado aos lidos
   * por {@code @RequestParam}, é o mesmo do contrato. Rota com listagem em operação que não lista
   * também diverge.
   */
  static List<String> queryDivergences(OpenApiContract contract, Operation operation, Route route) {
    boolean lists = isListing(operation);
    Set<String> listing = route.listingParameters();
    if (!lists) {
      return listing == null
          ? List.of()
          : List.of("listing declared on " + route + " but " + operation + " does not list");
    }
    if (listing == null) {
      return List.of("listing without @Listing: " + route + " for " + operation);
    }
    Set<String> declared = new TreeSet<>(listing);
    declared.addAll(route.requestParameters());
    Set<String> documented = new TreeSet<>();
    for (JsonNode parameter : operation.parameters()) {
      JsonNode resolved = contract.resolve(parameter);
      if ("query".equals(resolved.path("in").asString(""))) {
        documented.add(resolved.path("name").asString(""));
      }
    }
    if (declared.equals(documented)) {
      return List.of();
    }
    return List.of(
        "query parameters of "
            + route
            + " are "
            + declared
            + " but the contract declares "
            + documented
            + " for "
            + operation);
  }

  /** A operação responde uma lista: a resposta 200 é um esquema {@code ...List}. */
  static boolean isListing(Operation operation) {
    return operation
        .node()
        .path("responses")
        .path("200")
        .path("content")
        .path("application/json")
        .path("schema")
        .path("$ref")
        .asString("")
        .endsWith("List");
  }

  private static boolean isWildcard(String path) {
    return path.contains("*") || path.contains("{*");
  }
}
