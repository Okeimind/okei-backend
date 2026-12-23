package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import org.erdtman.jcs.NumberToJSON;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

/** Vetores publicados na RFC 8785 e propriedades da forma canônica. */
class JcsTest {

  // Apêndice B da RFC 8785: bits do double IEEE 754 e a forma JSON esperada
  @ParameterizedTest(name = "{0} -> {1}")
  @CsvSource({
    "0000000000000000, 0",
    "8000000000000000, 0",
    "0000000000000001, 5e-324",
    "8000000000000001, -5e-324",
    "7fefffffffffffff, 1.7976931348623157e+308",
    "ffefffffffffffff, -1.7976931348623157e+308",
    "4340000000000000, 9007199254740992",
    "c340000000000000, -9007199254740992",
    "4430000000000000, 295147905179352830000",
    "44b52d02c7e14af5, 9.999999999999997e+22",
    "44b52d02c7e14af6, 1e+23",
    "44b52d02c7e14af7, 1.0000000000000001e+23",
    "444b1ae4d6e2ef4e, 999999999999999700000",
    "444b1ae4d6e2ef4f, 999999999999999900000",
    "444b1ae4d6e2ef50, 1e+21",
    "3eb0c6f7a0b5ed8c, 9.999999999999997e-7",
    "3eb0c6f7a0b5ed8d, 0.000001",
    "41b3de4355555553, 333333333.3333332",
    "41b3de4355555554, 333333333.33333325",
    "41b3de4355555555, 333333333.3333333",
    "41b3de4355555556, 333333333.3333334",
    "41b3de4355555557, 333333333.33333343",
    "becbf647612f3696, -0.0000033333333333333333",
    "43143ff3c1cb0959, 1424953923781206.2",
  })
  void serializesTheNumberSamplesOfAppendixB(String ieee754, String expected) {
    double value = Double.longBitsToDouble(Long.parseUnsignedLong(ieee754, 16));

    assertThat(Jcs.formatNumber(value)).isEqualTo(expected);
    assertThat(Jcs.canonicalString(value)).isEqualTo(expected);
  }

  @ParameterizedTest
  @ValueSource(strings = {"7fffffffffffffff", "7ff0000000000000", "fff0000000000000"})
  void rejectsNanAndInfinity(String ieee754) {
    double value = Double.longBitsToDouble(Long.parseUnsignedLong(ieee754, 16));

    assertThatThrownBy(() -> Jcs.canonicalize(value)).isInstanceOf(IllegalArgumentException.class);
  }

  // Seções 3.2.2 a 3.2.4: o exemplo de entrada, a forma ordenada e os bytes UTF-8
  private static final String SECTION_3_2_2_INPUT =
      """
      {
        "numbers": [333333333.33333329, 1E30, 4.50,
                    2e-3, 0.000000000000000000000000001],
        "string": "\\u20ac$\\u000F\\u000aA'\\u0042\\u0022\\u005c\\\\\\"\\/",
        "literals": [null, true, false]
      }
      """;

  private static final String SECTION_3_2_4_HEX =
      """
      7b 22 6c 69 74 65 72 61 6c 73 22 3a 5b 6e 75 6c 6c 2c 74 72
      75 65 2c 66 61 6c 73 65 5d 2c 22 6e 75 6d 62 65 72 73 22 3a
      5b 33 33 33 33 33 33 33 33 33 2e 33 33 33 33 33 33 33 2c 31
      65 2b 33 30 2c 34 2e 35 2c 30 2e 30 30 32 2c 31 65 2d 32 37
      5d 2c 22 73 74 72 69 6e 67 22 3a 22 e2 82 ac 24 5c 75 30 30
      30 66 5c 6e 41 27 42 5c 22 5c 5c 5c 5c 5c 22 2f 22 7d
      """;

  @Test
  void canonicalizesTheSampleOfSection322AndProducesTheBytesOfSection324() {
    Object parsed = Jcs.parse(SECTION_3_2_2_INPUT);

    assertThat(Jcs.canonicalString(parsed))
        .isEqualTo(
            "{\"literals\":[null,true,false],\"numbers\":[333333333.3333333,1e+30,4.5,0.002,1e-27],"
                + "\"string\":\"\u20ac$\\u000f\\nA'B\\\"\\\\\\\\\\\"/\"}");
    byte[] expected = HexFormat.of().parseHex(SECTION_3_2_4_HEX.replaceAll("\\s", ""));
    assertThat(Jcs.canonicalize(parsed)).isEqualTo(expected);
  }

  @Test
  @SuppressWarnings("unchecked")
  void sortsPropertiesByUtf16CodeUnitsAsInSection323() {
    String input =
        """
        {
          "\\u20ac": "Euro Sign",
          "\\r": "Carriage Return",
          "\\ufb33": "Hebrew Letter Dalet With Dagesh",
          "1": "One",
          "\\ud83d\\ude00": "Emoji: Grinning Face",
          "\\u0080": "Control",
          "\\u00f6": "Latin Small Letter O With Diaeresis"
        }
        """;

    Map<String, Object> sorted =
        (Map<String, Object>) Jcs.parse(Jcs.canonicalString(Jcs.parse(input)));

    assertThat(sorted.values())
        .containsExactly(
            "Carriage Return",
            "One",
            "Control",
            "Latin Small Letter O With Diaeresis",
            "Euro Sign",
            "Emoji: Grinning Face",
            "Hebrew Letter Dalet With Dagesh");
  }

  @Test
  void escapesControlCharactersAsInSection3222() {
    StringBuilder all = new StringBuilder();
    for (char c = 0; c < 0x20; c++) {
      all.append(c);
    }
    all.append("\u007f/\"\\");

    assertThat(Jcs.canonicalString(all.toString()))
        .isEqualTo(
            "\"\\u0000\\u0001\\u0002\\u0003\\u0004\\u0005\\u0006\\u0007\\b\\t\\n\\u000b\\f\\r"
                + "\\u000e\\u000f\\u0010\\u0011\\u0012\\u0013\\u0014\\u0015\\u0016\\u0017\\u0018"
                + "\\u0019\\u001a\\u001b\\u001c\\u001d\\u001e\\u001f\u007f/\\\"\\\\\"");
  }

  @Test
  void keepsNonAsciiCharactersAndSurrogatePairsAsUtf8() {
    assertThat(Jcs.canonicalize("ação \ud83d\ude00"))
        .isEqualTo("\"ação \ud83d\ude00\"".getBytes(StandardCharsets.UTF_8));
  }

  @ParameterizedTest
  @ValueSource(strings = {"\udead", "a\ud83d", "\ude00b", "\ude00\ud83d"})
  void rejectsLoneSurrogates(String value) {
    assertThatThrownBy(() -> Jcs.canonicalize(value)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Jcs.canonicalize(Map.of(value, 1)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsALoneSurrogateEscapedInJsonText() {
    Object parsed = Jcs.parse("{\"a\":\"\\udead\"}");

    assertThatThrownBy(() -> Jcs.canonicalize(parsed)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsDuplicatePropertyNamesInJsonText() {
    assertThatThrownBy(() -> Jcs.parse("{\"a\":1,\"a\":2}"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("\"a\"");
    assertThatThrownBy(() -> Jcs.parse("{\"o\":{\"b\":true,\"b\":true}}"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsIntegersOutsideTheSafeRange() {
    assertThat(Jcs.canonicalString(Jcs.MAX_SAFE_INTEGER)).isEqualTo("9007199254740991");
    assertThat(Jcs.canonicalString(-Jcs.MAX_SAFE_INTEGER)).isEqualTo("-9007199254740991");

    assertThatThrownBy(() -> Jcs.canonicalize(Jcs.MAX_SAFE_INTEGER + 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Jcs.canonicalize(BigInteger.TWO.pow(60)))
        .isInstanceOf(IllegalArgumentException.class);
    for (long outside :
        new long[] {
          -Jcs.MAX_SAFE_INTEGER - 1, Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE
        }) {
      assertThatThrownBy(() -> Jcs.canonicalize(outside))
          .as(Long.toString(outside))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> Jcs.canonicalString(java.util.Map.of("n", outside)))
          .as(Long.toString(outside))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  /**
   * Tipo devolvido pela leitura: inteiro sem fração nem expoente, dentro de ±(2^53 - 1), vira
   * {@link Long}; o resto vira {@link Double}. Dentro de objeto e de lista vale a mesma regra.
   */
  @Test
  @SuppressWarnings("unchecked")
  void parseReturnsLongForSafeIntegersAndDoubleForEveryOtherNumber() {
    assertThat(Jcs.parse("5")).isInstanceOf(Long.class).isEqualTo(5L);
    assertThat(Jcs.parse("-9007199254740991")).isEqualTo(-Jcs.MAX_SAFE_INTEGER);
    Map<String, Object> object = (Map<String, Object>) Jcs.parse("{\"a\":5,\"b\":[7,-0]}");
    assertThat(object.get("a")).isInstanceOf(Long.class).isEqualTo(5L);
    assertThat((List<Object>) object.get("b")).containsExactly(7L, 0L);

    assertThat(Jcs.parse("7.0")).isInstanceOf(Double.class).isEqualTo(7.0);
    assertThat(Jcs.parse("1e2")).isInstanceOf(Double.class).isEqualTo(100.0);
    assertThat(Jcs.parse("9007199254740992")).isInstanceOf(Double.class);
    assertThat(Jcs.parse("-9007199254740993")).isInstanceOf(Double.class);

    assertThat(Jcs.canonicalString(Jcs.parse("7.0"))).isEqualTo(Jcs.canonicalString(7L));
  }

  @Test
  void otherJavaNumberTypesBecomeTheNearestDouble() {
    assertThat(Jcs.canonicalString(new BigDecimal("4.50"))).isEqualTo("4.5");
    assertThat(Jcs.canonicalString(0.5f)).isEqualTo("0.5");
    assertThat(Jcs.canonicalString((short) 3)).isEqualTo("3");
    assertThatThrownBy(() -> Jcs.canonicalize(new Object()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Jcs.parse("{\"a\":")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void sameEventWithPropertiesInAnotherOrderHasTheSameHash() throws Exception {
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("geo", "not_required");
    data.put("evidence", List.of(Map.of("type", "otp", "verified", true)));
    Map<String, Object> first = new LinkedHashMap<>();
    first.put("scope", "envelope:6f1c1d0e-8e44-4f0a-9d1e-1f2a3b4c5d6e");
    first.put("seq", 7);
    first.put("prev_hash", "00".repeat(32));
    first.put("type", "signer.signed");
    first.put("occurred_at", "2026-12-07T17:03:22.418Z");
    first.put("data", data);

    List<Map.Entry<String, Object>> reversed = new ArrayList<>(first.entrySet());
    Collections.reverse(reversed);
    Map<String, Object> second = new LinkedHashMap<>();
    reversed.forEach(e -> second.put(e.getKey(), e.getValue()));
    String reorderedText =
        "{\"data\":{\"evidence\":[{\"verified\":true,\"type\":\"otp\"}],\"geo\":\"not_required\"},"
            + "\"type\":\"signer.signed\",\"seq\":7.0,\"scope\":\"envelope:6f1c1d0e-8e44-4f0a-9d1e-"
            + "1f2a3b4c5d6e\",\"prev_hash\":\""
            + "00".repeat(32)
            + "\",\"occurred_at\":\"2026-12-07T17:03:22.418Z\"}";

    byte[] hash = sha256(Jcs.canonicalize(first));

    assertThat(sha256(Jcs.canonicalize(second))).isEqualTo(hash);
    assertThat(sha256(Jcs.canonicalize(Jcs.parse(reorderedText)))).isEqualTo(hash);
    first.put("seq", 8);
    assertThat(sha256(Jcs.canonicalize(first))).isNotEqualTo(hash);
  }

  /**
   * Conferência diferencial dos números contra a implementação do Apêndice G da RFC (cuja
   * serialização de números vem do V8 e do dtoa de David Gay). Os bits são sorteados com semente
   * fixa e cobrem normais, subnormais e inteiros.
   */
  @Test
  void numbersMatchTheAppendixGImplementationOnRandomDoubles() throws Exception {
    SplittableRandom random = new SplittableRandom(8785);
    int compared = 0;
    for (int i = 0; i < 300_000; i++) {
      double value =
          switch (i % 3) {
            case 0 -> Double.longBitsToDouble(random.nextLong());
            case 1 -> Double.longBitsToDouble(random.nextLong(0, 1L << 52)); // subnormais
            default -> (double) random.nextLong(-(1L << 60), 1L << 60);
          };
      if (Double.isNaN(value) || Double.isInfinite(value)) {
        continue;
      }
      assertThat(Jcs.formatNumber(value))
          .as("bits %016x", Double.doubleToRawLongBits(value))
          .isEqualTo(NumberToJSON.serializeNumber(value));
      compared++;
    }
    assertThat(compared).isGreaterThan(290_000);
  }

  /**
   * Evento de exemplo com as chaves fora de ordem, números, acento, euro, emoji, quebra de linha e
   * aspas. O SHA-256 esperado é o que o pacote Python {@code rfc8785} 0.1.4 calculou sobre o mesmo
   * evento.
   */
  @Test
  void sampleEventHasTheHashComputedByAnIndependentImplementation() throws Exception {
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("valor", 1234.5);
    data.put("grande", 1e21);
    data.put("pequeno", 0.000001);
    data.put("texto", "ação, \u20ac e \ud83d\ude00\n\"aspas\"");
    data.put("lista", List.of(true, false, 3));
    data.put("vazio", Map.of());
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("type", "signer.signed");
    event.put("data", data);
    event.put("seq", 2L);
    event.put("scope", "envelope:00000000-0000-4000-8000-000000000001");
    event.put("prev_hash", "00".repeat(32));
    event.put("occurred_at", "2026-12-07T17:03:22.418Z");
    String expected = "afd1b68897f65364f6d4890b4e4564bbd2199f8257b907778dff92798d3858af";

    assertThat(HexFormat.of().formatHex(sha256(Jcs.canonicalize(event)))).isEqualTo(expected);

    String pretty =
        JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(event);
    assertThat(HexFormat.of().formatHex(sha256(Jcs.canonicalize(Jcs.parse(pretty)))))
        .isEqualTo(expected);
  }

  /** Objeto com {@code depth} níveis de aninhamento: o mais de dentro tem só um número. */
  private static Map<String, Object> nested(int depth) {
    Map<String, Object> value = Map.of("leaf", 1L);
    for (int i = 1; i < depth; i++) {
      value = Map.of("n", value);
    }
    return value;
  }

  /**
   * A escrita e a leitura têm o mesmo teto de aninhamento: até {@link Jcs#MAX_NESTING_DEPTH} níveis
   * o {@code requireReadable} aceita e o {@code parse} lê; acima, os dois recusam.
   */
  @ParameterizedTest(name = "{0} níveis")
  @ValueSource(ints = {499, 500, 501})
  void writeAndReadShareTheNestingCeiling(int depth) {
    Map<String, Object> value = nested(depth);
    String text = Jcs.canonicalString(value);
    assertThat(Jcs.MAX_NESTING_DEPTH).isEqualTo(500);
    if (depth <= 500) {
      Jcs.requireReadable(value);
      assertThat(Jcs.canonicalString(Jcs.parse(text))).isEqualTo(text);
    } else {
      assertThatThrownBy(() -> Jcs.requireReadable(value))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("nesting deeper than 500");
      assertThatThrownBy(() -> Jcs.parse(text)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void listsCountAsNestingLevelsToo() {
    Object value = List.of(1L);
    for (int i = 1; i < 501; i++) {
      value = List.of(value);
    }
    Object deep = value;
    assertThatThrownBy(() -> Jcs.requireReadable(deep))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Jcs.parse(Jcs.canonicalString(deep)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void writeAndReadShareTheNameLengthCeiling() {
    Map<String, Object> atLimit = Map.of("a".repeat(Jcs.MAX_NAME_LENGTH), 1L);
    Map<String, Object> above = Map.of("a".repeat(Jcs.MAX_NAME_LENGTH + 1), 1L);

    Jcs.requireReadable(atLimit);
    assertThat(Jcs.parse(Jcs.canonicalString(atLimit))).isEqualTo(atLimit);
    assertThatThrownBy(() -> Jcs.requireReadable(above))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Jcs.parse(Jcs.canonicalString(above)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static byte[] sha256(byte[] data) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(data);
  }
}
