package io.github.okeimind.api.error;

import io.github.okeimind.api.error.JsonFieldNames.Located;
import io.github.okeimind.api.json.FieldNames;
import io.github.okeimind.shared.FieldViolation;
import jakarta.validation.ConstraintViolation;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BinaryOperator;
import org.jspecify.annotations.Nullable;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.core.MethodParameter;
import org.springframework.validation.BindingResult;
import org.springframework.validation.Errors;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.MatrixVariable;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;

/**
 * Itens de {@code fields} das regras de campo, na ordem do contrato e ainda sem o corte: primeiro
 * os parâmetros, na ordem em que o método os declara, e depois o corpo, na ordem de declaração do
 * DTO, com os elementos de lista em ordem de índice. Um item por campo, com o primeiro motivo na
 * ordem do {@link FieldReasons#PRECEDENCE}. A regra do objeto inteiro sai no fim, como {@code
 * body}.
 */
final class ValidationFields {

  static final String BODY_FIELD = "body";

  private static final List<Integer> LAST = List.of(Integer.MAX_VALUE, Integer.MAX_VALUE);

  private final FieldReasons reasons;
  private final JsonFieldNames names;

  ValidationFields(JsonMapper json, Collection<OwnReason> ownReasons) {
    this.reasons = new FieldReasons(ownReasons);
    this.names = new JsonFieldNames(json);
  }

  /** Uma recusa antes de juntar as do mesmo campo. */
  private record Refusal(String field, List<Integer> order, String reason) {}

  List<FieldViolation> of(MethodArgumentNotValidException exception) {
    return arrange(refusals(exception.getBindingResult(), exception.getParameter()));
  }

  List<FieldViolation> of(HandlerMethodValidationException exception) {
    Map<Integer, List<Refusal>> parameters = new TreeMap<>();
    List<Refusal> body = new ArrayList<>();
    for (ParameterValidationResult result : exception.getParameterValidationResults()) {
      MethodParameter parameter = result.getMethodParameter();
      List<Refusal> target =
          readsJson(parameter)
              ? body
              : parameters.computeIfAbsent(
                  parameter.getParameterIndex(), index -> new ArrayList<>());
      if (result instanceof Errors errors) {
        target.addAll(refusals(errors, parameter));
      } else {
        String name = parameterName(parameter);
        for (MessageSourceResolvable error : result.getResolvableErrors()) {
          target.add(new Refusal(name, List.of(), reasonOf(result, error)));
        }
      }
    }
    for (MessageSourceResolvable error : exception.getCrossParameterValidationResults()) {
      body.add(new Refusal(BODY_FIELD, LAST, reasons.of(error.getCodes(), null)));
    }
    List<FieldViolation> fields = new ArrayList<>();
    parameters.values().forEach(refusals -> fields.addAll(arrange(refusals)));
    fields.addAll(arrange(body));
    return fields;
  }

  private List<Refusal> refusals(Errors errors, MethodParameter parameter) {
    JavaType root = readsJson(parameter) ? names.rootType(parameter, valueOf(errors)) : null;
    List<Refusal> refusals = new ArrayList<>();
    for (FieldError error : errors.getFieldErrors()) {
      Located field = names.locate(ViolationPaths.steps(error), root);
      String reason = reasonOf(error, error.getRejectedValue());
      refusals.add(
          field.name().isEmpty()
              ? new Refusal(BODY_FIELD, LAST, reason)
              : new Refusal(field.name(), field.order(), reason));
    }
    for (ObjectError error : errors.getGlobalErrors()) {
      refusals.add(new Refusal(BODY_FIELD, LAST, reasonOf(error, null)));
    }
    return refusals;
  }

  /** Ordena pelo esquema e deixa um item por nome que sai na resposta. */
  private static List<FieldViolation> arrange(List<Refusal> refusals) {
    Map<String, String> byField = new LinkedHashMap<>();
    refusals.stream()
        .sorted(Comparator.comparing(Refusal::order, ValidationFields::compare))
        .forEach(refusal ->
            byField.merge(
                FieldNames.forResponse(refusal.field()),
                refusal.reason(),
                BinaryOperator.minBy(FieldReasons.PRECEDENCE)));
    return byField.entrySet().stream()
        .map(entry -> new FieldViolation(entry.getKey(), entry.getValue()))
        .toList();
  }

  /** Posição a posição; o campo que contém o outro vem antes dele. */
  private static int compare(List<Integer> left, List<Integer> right) {
    for (int index = 0; index < Math.min(left.size(), right.size()); index++) {
      int step = Integer.compare(left.get(index), right.get(index));
      if (step != 0) {
        return step;
      }
    }
    return Integer.compare(left.size(), right.size());
  }

  private String reasonOf(ObjectError error, @Nullable Object rejected) {
    return error.contains(ConstraintViolation.class)
        ? reasons.of(error.unwrap(ConstraintViolation.class))
        : reasons.of(error.getCodes(), rejected);
  }

  /** Motivo do erro de um parâmetro, pela violação que o Spring guardou ou pelo código dele. */
  @SuppressWarnings("unchecked")
  private String reasonOf(ParameterValidationResult result, MessageSourceResolvable error) {
    Object source = result.unwrap(error, (Class<Object>) (Class<?>) ConstraintViolation.class);
    return source instanceof ConstraintViolation<?> violation
        ? reasons.of(violation)
        : reasons.of(error.getCodes(), null);
  }

  private static boolean readsJson(MethodParameter parameter) {
    return parameter.hasParameterAnnotation(RequestBody.class)
        || parameter.hasParameterAnnotation(RequestPart.class);
  }

  private static @Nullable Object valueOf(Errors errors) {
    return switch (errors) {
      case ParameterValidationResult result -> result.getArgument();
      case BindingResult result -> result.getTarget();
      default -> null;
    };
  }

  /** Nome público do parâmetro: o da anotação de binding, quando há, senão o do código. */
  private static String parameterName(MethodParameter parameter) {
    RequestParam requestParam = parameter.getParameterAnnotation(RequestParam.class);
    if (requestParam != null) {
      return firstNonEmpty(requestParam.name(), requestParam.value(), parameter);
    }
    RequestHeader requestHeader = parameter.getParameterAnnotation(RequestHeader.class);
    if (requestHeader != null) {
      return firstNonEmpty(requestHeader.name(), requestHeader.value(), parameter);
    }
    PathVariable pathVariable = parameter.getParameterAnnotation(PathVariable.class);
    if (pathVariable != null) {
      return firstNonEmpty(pathVariable.name(), pathVariable.value(), parameter);
    }
    CookieValue cookie = parameter.getParameterAnnotation(CookieValue.class);
    if (cookie != null) {
      return firstNonEmpty(cookie.name(), cookie.value(), parameter);
    }
    MatrixVariable matrix = parameter.getParameterAnnotation(MatrixVariable.class);
    if (matrix != null) {
      return firstNonEmpty(matrix.name(), matrix.value(), parameter);
    }
    return firstNonEmpty("", "", parameter);
  }

  private static String firstNonEmpty(String name, String value, MethodParameter parameter) {
    if (!name.isEmpty()) {
      return name;
    }
    if (!value.isEmpty()) {
      return value;
    }
    String declared = parameter.getParameterName();
    return declared == null ? BODY_FIELD : declared;
  }
}
