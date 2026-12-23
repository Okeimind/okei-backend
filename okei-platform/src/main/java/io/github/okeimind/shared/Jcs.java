package io.github.okeimind.shared;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * Canonicalização JSON da RFC 8785 (JCS) sobre valores Java, e leitura de texto JSON para esses
 * valores.
 *
 * <p>Valores aceitos: {@code null}, {@link Boolean}, {@link String}, {@link Map} com chaves {@link
 * String}, {@link List} e números. Objetos têm as propriedades ordenadas pelas unidades UTF-16 do
 * nome ({@link String#compareTo}), sem espaço entre os elementos. Strings seguem a seção 3.2.2.2 e
 * recusam surrogate isolado. Números seguem o {@code Number::toString} do ECMAScript (seção
 * 3.2.2.3).
 *
 * <p>Números na escrita: {@link Double}, {@link Float} e {@link BigDecimal} viram o double IEEE 754
 * mais próximo, como faria um parser JSON. Inteiros ({@link Integer}, {@link Long}, {@link Short},
 * {@link Byte}, {@link BigInteger}) precisam estar entre -(2^53 - 1) e 2^53 - 1: fora disso o
 * double perde precisão e dois valores diferentes teriam a mesma forma canônica. {@code NaN} e
 * infinito são recusados.
 *
 * <p>Números na leitura ({@link #parse}): um número escrito sem fração e sem expoente, com valor
 * entre -(2^53 - 1) e 2^53 - 1, vira {@link Long}; qualquer outro número, inclusive {@code 7.0} e
 * {@code 1e2}, vira o {@link Double} mais próximo. A forma canônica dos dois tipos é a mesma para o
 * mesmo valor. Nome de propriedade repetido é recusado na leitura.
 *
 * <p>Limites de leitura ({@link #parse}): aninhamento de objetos e listas até {@link
 * #MAX_NESTING_DEPTH}, nome de propriedade até {@link #MAX_NAME_LENGTH} e texto até {@link
 * #MAX_STRING_LENGTH} caracteres. A escrita não os impõe sozinha; quem grava um valor que precisa
 * ser lido de volta, como os dados da trilha, confere antes com {@link #requireReadable}, que usa
 * as mesmas constantes.
 *
 * <p>Toda recusa sai como {@link IllegalArgumentException}, sem o valor de entrada na mensagem.
 */
public final class Jcs {

  /** Maior inteiro que o double representa sem perda, junto com todos os menores. */
  public static final long MAX_SAFE_INTEGER = (1L << 53) - 1;

  private static final BigInteger MAX_SAFE = BigInteger.valueOf(MAX_SAFE_INTEGER);
  private static final MathContext ONE_DIGIT_DOWN = new MathContext(1, RoundingMode.FLOOR);
  private static final MathContext ONE_DIGIT_UP = new MathContext(1, RoundingMode.CEILING);

  /** Maior aninhamento de objetos e listas que {@link #parse} lê. */
  public static final int MAX_NESTING_DEPTH = 500;

  /** Maior nome de propriedade, em caracteres, que {@link #parse} lê. */
  public static final int MAX_NAME_LENGTH = 50_000;

  /** Maior texto, em caracteres, que {@link #parse} lê. */
  public static final int MAX_STRING_LENGTH = 100_000_000;

  private static final JsonMapper MAPPER =
      JsonMapper.builder(
              JsonFactory.builder()
                  .streamReadConstraints(
                      StreamReadConstraints.builder()
                          .maxNestingDepth(MAX_NESTING_DEPTH)
                          .maxNameLength(MAX_NAME_LENGTH)
                          .maxStringLength(MAX_STRING_LENGTH)
                          .build())
                  .build())
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  private Jcs() {}

  /** Forma canônica em UTF-8. */
  public static byte[] canonicalize(@Nullable Object value) {
    return canonicalString(value).getBytes(StandardCharsets.UTF_8);
  }

  /** Forma canônica como texto, antes da codificação em UTF-8. */
  public static String canonicalString(@Nullable Object value) {
    StringBuilder out = new StringBuilder();
    write(value, out);
    return out.toString();
  }

  /**
   * Confere que {@link #parse} lê de volta a forma canônica do valor: aninhamento até {@link
   * #MAX_NESTING_DEPTH}, nomes até {@link #MAX_NAME_LENGTH} e textos até {@link #MAX_STRING_LENGTH}
   * caracteres.
   *
   * @throws IllegalArgumentException com o limite que o valor passa, sem o valor
   */
  public static void requireReadable(@Nullable Object value) {
    requireReadable(value, 0);
  }

  private static void requireReadable(@Nullable Object value, int depth) {
    switch (value) {
      case String text -> {
        if (text.length() > MAX_STRING_LENGTH) {
          throw new IllegalArgumentException("string longer than " + MAX_STRING_LENGTH);
        }
      }
      case Map<?, ?> map -> {
        requireDepth(depth + 1);
        for (Map.Entry<?, ?> entry : map.entrySet()) {
          if (entry.getKey() instanceof String name && name.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("property name longer than " + MAX_NAME_LENGTH);
          }
          requireReadable(entry.getValue(), depth + 1);
        }
      }
      case List<?> list -> {
        requireDepth(depth + 1);
        for (Object element : list) {
          requireReadable(element, depth + 1);
        }
      }
      case null, default -> {}
    }
  }

  private static void requireDepth(int depth) {
    if (depth > MAX_NESTING_DEPTH) {
      throw new IllegalArgumentException("nesting deeper than " + MAX_NESTING_DEPTH);
    }
  }

  /**
   * Lê texto JSON para os valores aceitos por {@link #canonicalize}: objetos como {@link Map}
   * imutável na ordem do texto, listas como {@link List} imutável, e números como {@link Long} ou
   * {@link Double}, pela regra descrita na classe.
   *
   * @throws IllegalArgumentException se o texto não é JSON válido ou repete uma propriedade
   */
  public static @Nullable Object parse(String json) {
    try (JsonParser parser = MAPPER.createParser(json)) {
      JsonToken first = parser.nextToken();
      if (first == null) {
        throw new IllegalArgumentException("empty JSON text");
      }
      Object value = read(parser, first);
      if (parser.nextToken() != null) {
        throw new IllegalArgumentException("trailing content after the JSON value");
      }
      return value;
    } catch (JacksonException e) {
      throw new IllegalArgumentException("invalid JSON text or repeated property name");
    }
  }

  /**
   * Lê o valor que começa no token corrente. O tipo do número vem do token: {@code
   * VALUE_NUMBER_INT} é um número escrito sem fração e sem expoente.
   */
  private static @Nullable Object read(JsonParser parser, JsonToken token) {
    return switch (token) {
      case START_OBJECT -> {
        Map<String, @Nullable Object> map = new LinkedHashMap<>();
        for (JsonToken next = parser.nextToken();
            next != JsonToken.END_OBJECT;
            next = parser.nextToken()) {
          String name = parser.currentName();
          map.put(name, read(parser, parser.nextToken()));
        }
        yield Collections.unmodifiableMap(map);
      }
      case START_ARRAY -> {
        List<@Nullable Object> list = new ArrayList<>();
        for (JsonToken next = parser.nextToken();
            next != JsonToken.END_ARRAY;
            next = parser.nextToken()) {
          list.add(read(parser, next));
        }
        yield Collections.unmodifiableList(list);
      }
      case VALUE_STRING -> parser.getString();
      case VALUE_TRUE -> Boolean.TRUE;
      case VALUE_FALSE -> Boolean.FALSE;
      case VALUE_NULL -> null;
      case VALUE_NUMBER_INT -> {
        // Sem operador ternário: entre long e double ele promove os dois lados a double
        BigInteger integer = parser.getBigIntegerValue();
        if (integer.abs().compareTo(MAX_SAFE) <= 0) {
          yield Long.valueOf(integer.longValue());
        }
        yield Double.valueOf(integer.doubleValue());
      }
      case VALUE_NUMBER_FLOAT -> parser.getDoubleValue();
      default -> throw new IllegalArgumentException("unsupported JSON token");
    };
  }

  private static void write(@Nullable Object value, StringBuilder out) {
    switch (value) {
      case null -> out.append("null");
      case Boolean b -> out.append(b ? "true" : "false");
      case String s -> writeString(s, out);
      case Number n -> out.append(formatNumber(toDouble(n)));
      case Map<?, ?> map -> writeObject(map, out);
      case List<?> list -> writeArray(list, out);
      default ->
          throw new IllegalArgumentException(
              "unsupported JSON value type: " + value.getClass().getName());
    }
  }

  private static void writeObject(Map<?, ?> map, StringBuilder out) {
    List<String> names = new ArrayList<>(map.size());
    for (Object key : map.keySet()) {
      if (!(key instanceof String name)) {
        throw new IllegalArgumentException("object property names must be strings");
      }
      names.add(name);
    }
    // String.compareTo compara unidades UTF-16 como inteiros sem sinal, como pede a seção 3.2.3
    names.sort(String::compareTo);
    out.append('{');
    for (int i = 0; i < names.size(); i++) {
      if (i > 0) {
        out.append(',');
      }
      String name = names.get(i);
      writeString(name, out);
      out.append(':');
      write(map.get(name), out);
    }
    out.append('}');
  }

  private static void writeArray(List<?> list, StringBuilder out) {
    out.append('[');
    for (int i = 0; i < list.size(); i++) {
      if (i > 0) {
        out.append(',');
      }
      write(list.get(i), out);
    }
    out.append(']');
  }

  private static void writeString(String value, StringBuilder out) {
    out.append('"');
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '\b' -> out.append("\\b");
        case '\t' -> out.append("\\t");
        case '\n' -> out.append("\\n");
        case '\f' -> out.append("\\f");
        case '\r' -> out.append("\\r");
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        default -> {
          if (c < 0x20) {
            out.append("\\u00")
                .append(Character.forDigit(c >> 4, 16))
                .append(Character.forDigit(c & 0xF, 16));
          } else if (Character.isHighSurrogate(c)) {
            if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
              throw new IllegalArgumentException("lone surrogate at index " + i);
            }
            out.append(c).append(value.charAt(i + 1));
            i++;
          } else if (Character.isLowSurrogate(c)) {
            throw new IllegalArgumentException("lone surrogate at index " + i);
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }

  private static double toDouble(Number number) {
    return switch (number) {
      case Double d -> d;
      case Float f -> f;
      case BigDecimal d -> d.doubleValue();
      case Integer i -> i;
      case Short s -> s;
      case Byte b -> b;
      case Long l -> {
        // Sem Math.abs: o módulo de Long.MIN_VALUE é ele mesmo, negativo, e passaria.
        if (l < -MAX_SAFE_INTEGER || l > MAX_SAFE_INTEGER) {
          throw new IllegalArgumentException("integer outside the IEEE 754 safe range");
        }
        yield l;
      }
      case BigInteger i -> {
        if (i.abs().compareTo(MAX_SAFE) > 0) {
          throw new IllegalArgumentException("integer outside the IEEE 754 safe range");
        }
        yield i.doubleValue();
      }
      default ->
          throw new IllegalArgumentException(
              "unsupported number type: " + number.getClass().getName());
    };
  }

  /**
   * Número no formato do {@code Number::toString} do ECMAScript.
   *
   * <p>Os dígitos vêm do {@link Double#toString} do JDK, que escolhe o decimal mais curto que volta
   * ao mesmo double, e entre os mais curtos o mais próximo. A diferença para o ECMAScript está no
   * caso em que o mais curto tem um só dígito: o JDK escreve pelo menos dois dígitos e escolhe o
   * decimal de dois dígitos mais próximo, que pode não terminar em zero ({@code 4.9E-324} para o
   * menor subnormal, que o ECMAScript escreve {@code 5e-324}). Nesse caso este método procura o
   * decimal de um dígito que volta ao mesmo double.
   */
  public static String formatNumber(double value) {
    if (Double.isNaN(value) || Double.isInfinite(value)) {
      throw new IllegalArgumentException("NaN and infinity are not valid JSON numbers");
    }
    if (value == 0) {
      return "0"; // inclui -0
    }
    if (value < 0) {
      return "-" + formatNumber(-value);
    }
    BigDecimal shortest = shortestDecimal(value);
    String digits = shortest.unscaledValue().toString();
    int k = digits.length();
    // valor = 0,digits x 10^n, na notação da especificação do ECMAScript
    int n = k - shortest.scale();
    StringBuilder out = new StringBuilder();
    if (k <= n && n <= 21) {
      out.append(digits).repeat('0', n - k);
    } else if (0 < n && n <= 21) {
      out.append(digits, 0, n).append('.').append(digits, n, k);
    } else if (-6 < n && n <= 0) {
      out.append("0.").repeat('0', -n).append(digits);
    } else {
      int exponent = n - 1;
      out.append(digits.charAt(0));
      if (k > 1) {
        out.append('.').append(digits, 1, k);
      }
      out.append('e').append(exponent >= 0 ? '+' : '-').append(Math.abs(exponent));
    }
    return out.toString();
  }

  private static BigDecimal shortestDecimal(double value) {
    BigDecimal jdk = new BigDecimal(Double.toString(value)).stripTrailingZeros();
    if (jdk.precision() != 2) {
      return jdk;
    }
    BigDecimal exact = new BigDecimal(value);
    BigDecimal best = null;
    for (BigDecimal candidate : List.of(jdk.round(ONE_DIGIT_DOWN), jdk.round(ONE_DIGIT_UP))) {
      if (Double.parseDouble(candidate.toString()) != value) {
        continue;
      }
      if (best == null || isCloser(candidate, best, exact)) {
        best = candidate;
      }
    }
    return best == null ? jdk : best.stripTrailingZeros();
  }

  /** Mais próximo do valor exato; no empate, o de dígito par, como na Note 2 da especificação. */
  private static boolean isCloser(BigDecimal candidate, BigDecimal current, BigDecimal exact) {
    int comparison = candidate.subtract(exact).abs().compareTo(current.subtract(exact).abs());
    if (comparison != 0) {
      return comparison < 0;
    }
    return !candidate.unscaledValue().testBit(0);
  }
}
