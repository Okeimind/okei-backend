package io.github.okeimind.api.paging;

import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorCodes;
import io.github.okeimind.shared.ErrorStatus;
import io.github.okeimind.shared.FieldViolation;
import io.github.okeimind.tenancy.TenantScope;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Lê e valida a consulta de uma listagem e devolve o {@link PageRequest}. A ordem das recusas é
 * fixa:
 *
 * <ol>
 *   <li>parâmetro que a listagem não declara: 400 {@code unknown_parameter}, um item por nome
 *       desconhecido, até 10, com o nome saneado;
 *   <li>{@code cursor} repetido: 400 {@code invalid_cursor};
 *   <li>outro parâmetro de valor único repetido: 400 {@code bad_request}, um item por nome, com o
 *       motivo {@code duplicate_parameter}; não vale nem o primeiro nem o último;
 *   <li>{@code limit} e filtros com valor inválido: 422 {@code validation_failed}, com o motivo
 *       {@code invalid_format}, {@code out_of_range} ou {@code too_long}; o {@code limit} nunca é
 *       ajustado;
 *   <li>cursor que não confere: 400 {@code invalid_cursor}.
 * </ol>
 *
 * <p>O {@code account_id} da conta-alvo é lido e conferido pela autenticação, que vem antes; a
 * paginação não o recusa nem o lê. Nenhum valor recebido entra na resposta, no log nem em mensagem
 * de exceção. A classe não lê a hora.
 */
public final class Paging {

  /** Parâmetro do tamanho da página. */
  public static final String LIMIT = "limit";

  /** Parâmetro do cursor. */
  public static final String CURSOR = "cursor";

  /** Parâmetro da conta-alvo, da autenticação. */
  public static final String ACCOUNT_ID = "account_id";

  /** {@code limit} ausente. */
  public static final int DEFAULT_LIMIT = 20;

  /** Maior {@code limit} aceito. Acima dele, 422, sem ajuste. */
  public static final int MAX_LIMIT = 100;

  /** Motivo do parâmetro de valor único repetido. */
  public static final String DUPLICATE_PARAMETER = "duplicate_parameter";

  /** Motivo do valor acima do tamanho máximo do filtro. */
  public static final String TOO_LONG = "too_long";

  /** Motivo do valor fora do formato aceito. */
  public static final String INVALID_FORMAT = "invalid_format";

  /** Motivo do {@code limit} fora de 1 a 100. */
  public static final String OUT_OF_RANGE = "out_of_range";

  static final String DUPLICATE_MESSAGE = "Parâmetro de consulta repetido.";
  static final String VALIDATION_MESSAGE = "Um ou mais campos são inválidos.";

  private static final Pattern DIGITS = Pattern.compile("[0-9]+");

  private final CursorCodec codec;

  /**
   * @param cursorKey chave do HMAC do cursor, com pelo menos 32 bytes; copiada
   */
  public Paging(byte[] cursorKey) {
    if (cursorKey.length < HmacKeys.MIN_BYTES) {
      throw new IllegalArgumentException("cursor key must have at least 32 bytes");
    }
    this.codec = new CursorCodec(cursorKey);
  }

  /**
   * O pedido de página da consulta crua, para a listagem declarada e o escopo da requisição.
   *
   * @param rawQuery query string crua da requisição, sem decodificar; nula quando não há
   * @param listing declaração da listagem
   * @param scope escopo de tenant da requisição, o dono da ligação do cursor
   * @throws DomainException 400 ou 422, pela ordem descrita na classe
   */
  public PageRequest read(
      @Nullable String rawQuery, ListingDeclaration listing, TenantScope scope) {
    return read(rawQuery, listing, scope, Map.of());
  }

  /**
   * Como {@link #read(String, ListingDeclaration, TenantScope)}, para a rota com variáveis de
   * caminho: elas entram na ligação do cursor, e o cursor de {@code /pais/A/filhos} não vale em
   * {@code /pais/B/filhos}.
   *
   * @param pathVariables variáveis de caminho da rota, por nome, já decodificadas
   */
  public PageRequest read(
      @Nullable String rawQuery,
      ListingDeclaration listing,
      TenantScope scope,
      Map<String, String> pathVariables) {
    Objects.requireNonNull(listing, "listing");
    Objects.requireNonNull(scope, "scope");
    List<QueryString.Parameter> parameters = QueryString.parse(rawQuery);
    refuseUnknown(parameters, listing);

    Map<String, List<@Nullable String>> values = new LinkedHashMap<>();
    for (QueryString.Parameter parameter : parameters) {
      String name = Objects.requireNonNull(parameter.name());
      if (!name.equals(ACCOUNT_ID)) {
        values.computeIfAbsent(name, key -> new ArrayList<>()).add(parameter.value());
      }
    }
    refuseRepeated(values, listing);

    List<FieldViolation> invalid = new ArrayList<>();
    int limit = limit(values.get(LIMIT), invalid);
    Map<String, List<String>> filters = new LinkedHashMap<>();
    for (ListingDeclaration.FilterDeclaration filter : listing.filters()) {
      List<@Nullable String> received = values.get(filter.name());
      if (received != null) {
        filters.put(filter.name(), filterValues(filter, received, invalid));
      }
    }
    if (!invalid.isEmpty()) {
      throw new DomainException(
          ErrorStatus.UNPROCESSABLE_CONTENT,
          ErrorCodes.VALIDATION_FAILED,
          VALIDATION_MESSAGE,
          invalid,
          null);
    }

    byte[] binding = CursorBinding.of(scope, listing, listing.direction(), filters, pathVariables);
    PagePosition after = null;
    List<@Nullable String> cursor = values.get(CURSOR);
    if (cursor != null) {
      String text = cursor.getFirst();
      if (text == null) {
        throw new InvalidCursorException();
      }
      after = codec.decode(text, binding);
    }
    return new PageRequest(limit, after, listing, filters, binding, codec);
  }

  private static void refuseUnknown(
      List<QueryString.Parameter> parameters, ListingDeclaration listing) {
    Set<String> known = listing.queryParameters();
    Set<String> unknown = new LinkedHashSet<>();
    for (QueryString.Parameter parameter : parameters) {
      String name = parameter.name();
      if (name == null) {
        unknown.add(ParameterNames.INVALID);
      } else if (!known.contains(name) && !name.equals(ACCOUNT_ID)) {
        unknown.add(name);
      }
    }
    if (unknown.isEmpty()) {
      return;
    }
    List<FieldViolation> fields =
        unknown.stream()
            .map(ParameterNames::forResponse)
            .distinct()
            .map(field -> new FieldViolation(field, UnknownParameterException.CODE))
            .toList();
    throw new UnknownParameterException(fields);
  }

  private static void refuseRepeated(
      Map<String, List<@Nullable String>> values, ListingDeclaration listing) {
    List<@Nullable String> cursor = values.get(CURSOR);
    if (cursor != null && cursor.size() > 1) {
      throw new InvalidCursorException();
    }
    List<String> repeated = new ArrayList<>();
    values.forEach((name, received) -> {
      boolean repeatable =
          listing.filter(name).map(ListingDeclaration.FilterDeclaration::repeatable).orElse(false);
      if (received.size() > 1 && !repeatable) {
        repeated.add(name);
      }
    });
    if (!repeated.isEmpty()) {
      throw repeatedParameters(repeated);
    }
  }

  /**
   * O 400 {@code bad_request} de parâmetro de consulta de valor único repetido, com um item por
   * nome. É o mesmo para os parâmetros da listagem e para o {@code account_id}.
   */
  public static DomainException repeatedParameters(List<String> names) {
    return new DomainException(
        ErrorStatus.BAD_REQUEST,
        "bad_request",
        DUPLICATE_MESSAGE,
        names.stream().map(name -> new FieldViolation(name, DUPLICATE_PARAMETER)).toList(),
        null);
  }

  /**
   * {@code limit}: só dígitos ASCII, sem sinal, espaço, fração nem hexadecimal; de 1 a 100. Zeros à
   * esquerda não mudam o número ({@code 0100} vale 100).
   */
  private static int limit(
      @Nullable List<@Nullable String> received, List<FieldViolation> invalid) {
    if (received == null) {
      return DEFAULT_LIMIT;
    }
    String text = received.getFirst();
    if (text == null || !DIGITS.matcher(text).matches()) {
      invalid.add(new FieldViolation(LIMIT, INVALID_FORMAT));
      return DEFAULT_LIMIT;
    }
    String digits = text.replaceFirst("^0+(?=.)", "");
    if (digits.length() > 3
        || Integer.parseInt(digits) < 1
        || Integer.parseInt(digits) > MAX_LIMIT) {
      invalid.add(new FieldViolation(LIMIT, OUT_OF_RANGE));
      return DEFAULT_LIMIT;
    }
    return Integer.parseInt(digits);
  }

  /**
   * Valores de um filtro de texto: vazio, com codificação inválida ou com o caractere nulo (que uma
   * coluna {@code text} do PostgreSQL não guarda) dão {@code invalid_format}; acima do tamanho
   * máximo, {@code too_long}. Um item por filtro.
   */
  private static List<String> filterValues(
      ListingDeclaration.FilterDeclaration filter,
      List<@Nullable String> received,
      List<FieldViolation> invalid) {
    List<String> accepted = new ArrayList<>();
    String reason = null;
    for (String value : received) {
      if (value == null || value.isEmpty() || value.indexOf('\0') >= 0) {
        reason = INVALID_FORMAT;
        break;
      }
      if (value.codePointCount(0, value.length()) > filter.maxLength()) {
        reason = TOO_LONG;
        break;
      }
      accepted.add(value);
    }
    if (reason != null) {
      invalid.add(new FieldViolation(filter.name(), reason));
    }
    return accepted;
  }
}
