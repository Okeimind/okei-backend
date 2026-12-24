package io.github.okeimind.api.paging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnitAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.github.okeimind.api.RawHttp;
import io.github.okeimind.api.paging.ListingDeclaration.FilterDeclaration;
import io.github.okeimind.api.paging.MemoryRows.Row;
import io.github.okeimind.api.paging.PagingTestConfiguration.Caller;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.tenancy.TenantScope;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Cursor autenticado e ligado. Pelo codec: ida e volta, inversão de cada bit de cada byte da
 * versão, da posição e da marca, truncado, com bytes a mais, base64 inválido, com preenchimento,
 * vazio, de versão desconhecida assinado com a chave certa, maior que 512 caracteres e com outra
 * ligação, inclusive com outro pai numa listagem aninhada, e o teto de 512 antes do decodificador.
 * Pela regra estrutural: a marca é comparada só por {@code MessageDigest.isEqual}. Pelo servidor
 * real: todo cursor inválido, inclusive o de outro dono, de outra listagem, de outro filtro e de
 * outra direção, recebe a mesma resposta 400 {@code invalid_cursor}, comparada byte a byte menos o
 * request id, sem eco do cursor na resposta nem no log.
 */
class CursorCodecTest {

  private static final Instant AT = Instant.parse("2026-12-01T10:00:00.123456Z");

  private final String keyText = TestCursorKeys.generated();
  private final byte[] key = TestCursorKeys.bytesOf(keyText);
  private final CursorCodec codec = new CursorCodec(key);
  private final PagePosition position = new PagePosition(AT, UUID.randomUUID());
  private final byte[] binding = binding(Caller.ACCOUNT_A.scope, "test_items", "r");

  // Codec

  @Test
  void roundTripKeepsTheMicrosecondAndTheId() {
    String cursor = codec.encode(position, binding);

    assertThat(cursor).matches("[A-Za-z0-9_-]{76}");
    assertThat(codec.decode(cursor, binding)).isEqualTo(position);
    PagePosition old =
        new PagePosition(Instant.parse("1969-12-31T23:59:59.999999Z"), position.id());
    assertThat(codec.decode(codec.encode(old, binding), binding)).isEqualTo(old);
  }

  @Test
  void positionWithNanosecondsIsRefusedInsteadOfTruncated() {
    assertThatThrownBy(() -> new PagePosition(AT.plusNanos(1), UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void everyFlippedBitOfEveryByteIsRefused() {
    byte[] cursor = Base64.getUrlDecoder().decode(codec.encode(position, binding));

    int refused = 0;
    for (int index = 0; index < cursor.length; index++) {
      for (int bit = 0; bit < 8; bit++) {
        byte[] flipped = cursor.clone();
        flipped[index] ^= (byte) (1 << bit);
        assertRefused(encode(flipped));
        refused++;
      }
    }
    assertThat(refused).isEqualTo(57 * 8);
  }

  /**
   * A troca do último caractere sempre dá outro cursor, qualquer que seja o final do original:
   * procura um cursor válido terminado em cada um dos 64 caracteres, inclusive o usado na troca.
   */
  @Test
  void changedLastCharacterIsRefusedForEveryEndingOfTheOriginal() {
    Set<Character> endings = new HashSet<>();
    for (int attempt = 0; attempt < 100_000 && endings.size() < 64; attempt++) {
      String cursor = codec.encode(new PagePosition(AT, UUID.randomUUID()), binding);
      if (endings.add(cursor.charAt(75))) {
        assertThat(tampered(cursor)).hasSize(76).isNotEqualTo(cursor);
        assertRefused(tampered(cursor));
      }
    }
    assertThat(endings).hasSize(64).contains('B');
  }

  @Test
  void truncatedOrExtendedCursorIsRefused() {
    String cursor = codec.encode(position, binding);
    byte[] bytes = Base64.getUrlDecoder().decode(cursor);

    for (int length = 0; length < cursor.length(); length++) {
      assertRefused(cursor.substring(0, length));
    }
    for (int length = 1; length < bytes.length; length++) {
      assertRefused(encode(Arrays.copyOf(bytes, length)));
    }
    for (int extra = 1; extra <= 4; extra++) {
      assertRefused(encode(Arrays.copyOf(bytes, bytes.length + extra)));
      assertRefused(cursor + "A".repeat(extra));
    }
  }

  @Test
  void invalidBase64PaddingAndOtherAlphabetsAreRefused() {
    String cursor = codec.encode(position, binding);

    for (String bad :
        List.of(
            cursor + "=",
            cursor + "==",
            cursor.substring(0, 75) + "=",
            cursor.replace('-', '+').replace('_', '/') + "+/",
            cursor.substring(0, 10) + "." + cursor.substring(11),
            cursor.substring(0, 10) + " " + cursor.substring(11),
            cursor.substring(0, 10) + "é" + cursor.substring(11),
            cursor.substring(0, 10) + "\n" + cursor.substring(11),
            Base64.getEncoder().encodeToString(Base64.getUrlDecoder().decode(cursor)),
            "",
            "%")) {
      assertRefused(bad);
    }
  }

  @Test
  void unknownVersionIsRefusedEvenWhenSignedWithTheRightKey() throws Exception {
    byte[] cursor = Base64.getUrlDecoder().decode(codec.encode(position, binding));
    byte[] content = Arrays.copyOf(cursor, 25);
    content[0] = 2;

    byte[] resigned = ByteBuffer.allocate(57).put(content).put(hmac(content, binding)).array();
    assertRefused(encode(resigned));

    content[0] = 1;
    byte[] same = ByteBuffer.allocate(57).put(content).put(hmac(content, binding)).array();
    assertThat(codec.decode(encode(same), binding))
        .as("controle: o mesmo recálculo na versão 1")
        .isEqualTo(position);
  }

  @Test
  void cursorLongerThanFiveHundredTwelveCharactersIsRefusedBeforeDecoding() {
    String cursor = codec.encode(position, binding);

    assertRefused("A".repeat(513));
    assertRefused(cursor + "A".repeat(513 - cursor.length()));
    assertRefused("A".repeat(5_000_000));
  }

  /**
   * O teto de 512 caracteres vem antes da decodificação: com um decodificador que conta as
   * chamadas, o texto de 512 caracteres chega a ele, e o de 513 e o de 5 milhões não chegam. Vazio
   * e fora do alfabeto também param antes.
   */
  @Test
  void cursorLongerThanFiveHundredTwelveCharactersNeverReachesTheDecoder() {
    java.util.concurrent.atomic.AtomicInteger calls =
        new java.util.concurrent.atomic.AtomicInteger();
    CursorCodec counted =
        new CursorCodec(
            key,
            text -> {
              calls.incrementAndGet();
              return Base64.getUrlDecoder().decode(text);
            });
    String valid = counted.encode(position, binding);

    for (String refused :
        List.of(
            "A".repeat(513),
            valid + "A".repeat(513 - valid.length()),
            "A".repeat(5_000_000),
            "",
            valid + "=")) {
      assertThatThrownBy(() -> counted.decode(refused, binding))
          .isInstanceOf(InvalidCursorException.class);
    }
    assertThat(calls).as("nenhum texto recusado pelo formato chegou ao decodificador").hasValue(0);

    assertThatThrownBy(() -> counted.decode("A".repeat(512), binding))
        .isInstanceOf(InvalidCursorException.class);
    assertThat(calls).as("controle: 512 caracteres chegam ao decodificador").hasValue(1);
    assertThat(counted.decode(valid, binding)).isEqualTo(position);
    assertThat(calls).hasValue(2);
  }

  @Test
  void cursorOfAnotherParentInANestedListingIsRefused() {
    ListingDeclaration nested =
        new ListingDeclaration("test_group_items", Direction.NEWEST_FIRST, List.of(), true);
    byte[] groupA =
        CursorBinding.of(
            Caller.ACCOUNT_A.scope, nested, Direction.NEWEST_FIRST, Map.of(), Map.of("group", "a"));
    byte[] groupB =
        CursorBinding.of(
            Caller.ACCOUNT_A.scope, nested, Direction.NEWEST_FIRST, Map.of(), Map.of("group", "b"));
    byte[] sameGroup =
        CursorBinding.of(
            Caller.ACCOUNT_A.scope, nested, Direction.NEWEST_FIRST, Map.of(), Map.of("group", "a"));
    String cursor = codec.encode(position, groupA);

    assertThatThrownBy(() -> codec.decode(cursor, groupB))
        .isInstanceOf(InvalidCursorException.class);
    assertThatThrownBy(() ->
            codec.decode(
                cursor,
                CursorBinding.of(
                    Caller.ACCOUNT_A.scope,
                    nested,
                    Direction.NEWEST_FIRST,
                    Map.of(),
                    Map.of("group", "a", "extra", "x"))))
        .isInstanceOf(InvalidCursorException.class);
    assertThat(codec.decode(cursor, sameGroup)).isEqualTo(position);
  }

  @Test
  void cursorWithAnotherBindingIsRefused() {
    String cursor = codec.encode(position, binding);

    for (byte[] other :
        List.of(
            binding(Caller.ACCOUNT_B.scope, "test_items", "r"),
            binding(Caller.OTHER_ORGANIZATION_ACCOUNT.scope, "test_items", "r"),
            binding(Caller.ORGANIZATION_PRODUCTION.scope, "test_items", "r"),
            binding(Caller.ACCOUNT_A.scope, "test_others", "r"),
            binding(Caller.ACCOUNT_A.scope, "test_items", "s"),
            binding(Caller.ACCOUNT_A.scope, "test_items", null),
            CursorBinding.of(
                Caller.ACCOUNT_A.scope,
                listing("test_items"),
                Direction.OLDEST_FIRST,
                filters("r")))) {
      assertThatThrownBy(() -> codec.decode(cursor, other))
          .isInstanceOf(InvalidCursorException.class);
    }
    assertThat(
            CursorBinding.of(
                Caller.ORGANIZATION_PRODUCTION.scope,
                listing("test_items"),
                Direction.NEWEST_FIRST,
                filters("r")))
        .isNotEqualTo(
            CursorBinding.of(
                Caller.ORGANIZATION_SANDBOX.scope,
                listing("test_items"),
                Direction.NEWEST_FIRST,
                filters("r")));
  }

  @Test
  void cursorFromAnotherKeyIsRefused() {
    String cursor =
        new CursorCodec(TestCursorKeys.bytesOf(TestCursorKeys.generated()))
            .encode(position, binding);

    assertRefused(cursor);
  }

  @Test
  void exceptionCarriesNeitherTheCursorNorAStackTrace() {
    String cursor = codec.encode(position, binding);
    InvalidCursorException refused =
        (InvalidCursorException)
            org.assertj.core.api.Assertions.catchThrowable(
                () -> codec.decode(cursor + "x", binding));

    assertThat(refused.getMessage())
        .isEqualTo("Cursor de paginação inválido.")
        .doesNotContain(cursor);
    assertThat(refused.getStackTrace()).isEmpty();
    assertThat(refused.fields()).isEmpty();
  }

  // Regra estrutural da comparação

  /**
   * A marca é comparada só em tempo constante: o pacote da paginação chama {@code
   * MessageDigest.isEqual} no codec, e nenhuma classe dele compara bytes por {@code Arrays} ou
   * {@code ByteBuffer}.
   */
  @Test
  void tagIsComparedOnlyWithMessageDigestIsEqual() {
    JavaClasses paging =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("io.github.okeimind.api.paging");
    Set<String> byteComparisons =
        Set.of("equals", "compare", "compareUnsigned", "mismatch", "deepEquals", "compareTo");

    List<String> found = new ArrayList<>();
    boolean constantTime = false;
    for (JavaClass type : paging) {
      List<JavaCodeUnitAccess<?>> accesses = new ArrayList<>(type.getMethodCallsFromSelf());
      accesses.addAll(type.getMethodReferencesFromSelf());
      for (JavaCodeUnitAccess<?> access : accesses) {
        String owner = access.getTargetOwner().getName();
        if ((owner.equals(Arrays.class.getName()) || owner.equals(ByteBuffer.class.getName()))
            && byteComparisons.contains(access.getName())) {
          found.add(access.getDescription());
        }
        if (owner.equals(MessageDigest.class.getName())
            && access.getName().equals("isEqual")
            && type.getName().equals(CursorCodec.class.getName())) {
          constantTime = true;
        }
      }
    }
    assertThat(paging.contain(CursorCodec.class)).isTrue();
    assertThat(found).isEmpty();
    assertThat(constantTime).isTrue();
  }

  // Apoio do codec

  /** O cursor com o último caractere trocado por outro; o original pode já terminar em "B". */
  private static String tampered(String cursor) {
    String start = cursor.substring(0, 75);
    return cursor.endsWith("B") ? start + "C" : start + "B";
  }

  private void assertRefused(String cursor) {
    assertThatThrownBy(() -> codec.decode(cursor, binding))
        .as("cursor %s", cursor.length() > 80 ? cursor.length() + " caracteres" : cursor)
        .isInstanceOf(InvalidCursorException.class);
  }

  private byte[] hmac(byte[] content, byte[] binding) throws Exception {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key, "HmacSHA256"));
    mac.update(content);
    mac.update(binding);
    return mac.doFinal();
  }

  private static String encode(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  static ListingDeclaration listing(String resource) {
    return new ListingDeclaration(
        resource,
        Direction.NEWEST_FIRST,
        List.of(FilterDeclaration.exact("external_reference", PagingTestController.REFERENCE_MAX)),
        true);
  }

  private static Map<String, List<String>> filters(String reference) {
    Map<String, List<String>> filters = new LinkedHashMap<>();
    if (reference != null) {
      filters.put("external_reference", List.of(reference));
    }
    return filters;
  }

  private static byte[] binding(TenantScope scope, String resource, String reference) {
    return CursorBinding.of(scope, listing(resource), Direction.NEWEST_FIRST, filters(reference));
  }

  /**
   * Pelo servidor real. A conta A recebe um cursor válido na listagem {@code /items} com o filtro
   * {@code external_reference=r}; cada variação inválida volta com a mesma resposta.
   */
  @Nested
  class OverHttp extends PagingHttpTestBase {

    private static final String ITEMS = "/v1/test/paging/items?external_reference=r&limit=5";

    private String valid;

    @BeforeEach
    void listWithACursor() {
      rows.clear();
      for (int i = 0; i < 12; i++) {
        rows.insert(new Row(AT.plusSeconds(i), UUID.randomUUID(), "r"));
        rows.insert(new Row(AT.plusSeconds(i), UUID.randomUUID(), "s"));
      }
      RawHttp.Response first = get(Caller.ACCOUNT_A, ITEMS);
      assertThat(first.status()).isEqualTo(200);
      valid = json(first).path("next_cursor").asString();
      assertThat(valid).matches("[A-Za-z0-9_-]{76}");
    }

    @Test
    void validCursorReadsTheNextPageAndAnotherLimitIsStillValid() {
      RawHttp.Response second = get(Caller.ACCOUNT_A, ITEMS + "&cursor=" + valid);
      RawHttp.Response other =
          get(
              Caller.ACCOUNT_A,
              "/v1/test/paging/items?cursor=" + valid + "&limit=100&external_reference=r");

      assertThat(second.status()).isEqualTo(200);
      assertThat(json(second).path("data")).hasSize(5);
      assertThat(other.status()).isEqualTo(200);
      assertThat(json(other).path("data")).hasSize(7);
      assertThat(json(other).path("next_cursor").isNull()).isTrue();
    }

    @Test
    void everyInvalidCursorGetsTheSameResponseWithoutEchoingIt() throws Exception {
      byte[] bytes = Base64.getUrlDecoder().decode(valid);
      Map<String, String> cursors = new LinkedHashMap<>();
      for (int index = 0; index < bytes.length; index++) {
        byte[] flipped = bytes.clone();
        flipped[index] ^= (byte) (1 << (index % 8));
        cursors.put("bit " + index, encode(flipped));
      }
      cursors.put("truncated", valid.substring(0, 75));
      cursors.put("half", valid.substring(0, 38));
      cursors.put("appended", valid + "AAAA");
      cursors.put("appended byte", encode(Arrays.copyOf(bytes, 58)));
      cursors.put("invalid base64", valid.substring(0, 20) + "." + valid.substring(21));
      cursors.put("plus encoded", valid.substring(0, 20) + "%2B" + valid.substring(21));
      cursors.put("padding", valid + "=");
      cursors.put("encoded padding", valid + "%3D%3D");
      cursors.put("invalid escape", valid.substring(0, 20) + "%ZZ");
      cursors.put("unknown version", unknownVersion(bytes));
      cursors.put("too long", "A".repeat(513));
      cursors.put("from another key", anotherKey());

      Map<String, RawHttp.Response> responses = new LinkedHashMap<>();
      try (CapturedLogs captured = CapturedLogs.start()) {
        cursors.forEach((name, cursor) ->
            responses.put(name, get(Caller.ACCOUNT_A, ITEMS + "&cursor=" + cursor)));
        responses.put("empty", get(Caller.ACCOUNT_A, ITEMS + "&cursor="));
        responses.put("without value", get(Caller.ACCOUNT_A, ITEMS + "&cursor"));
        responses.put(
            "repeated", get(Caller.ACCOUNT_A, ITEMS + "&cursor=" + valid + "&cursor=" + valid));
        responses.put(
            "repeated encoded",
            get(Caller.ACCOUNT_A, ITEMS + "&cursor=" + valid + "&%63ursor=" + valid));
        String logs = String.join("", captured.lines());
        assertThat(logs).doesNotContain(valid.substring(0, 40));
        cursors.values().stream()
            .filter(cursor -> cursor.length() > 30)
            .forEach(cursor -> assertThat(logs).doesNotContain(cursor.substring(0, 30)));
      }

      assertAllTheSame(responses, cursors.values());
    }

    @Test
    void cursorOfAnotherOwnerListingFilterOrDirectionGetsTheSameResponse() {
      String sandboxCursor = cursorOf(Caller.ORGANIZATION_SANDBOX, ITEMS);
      String productionCursor = cursorOf(Caller.ORGANIZATION_PRODUCTION, ITEMS);
      String targetCursor =
          cursorOf(
              Caller.ORGANIZATION_PRODUCTION,
              ITEMS + "&account_id=" + PagingTestConfiguration.ACCOUNT_A);

      Map<String, RawHttp.Response> responses = new LinkedHashMap<>();
      responses.put("tampered", get(Caller.ACCOUNT_A, ITEMS + "&cursor=" + tampered(valid)));
      responses.put("sibling account", get(Caller.ACCOUNT_B, ITEMS + "&cursor=" + valid));
      responses.put(
          "other organization", get(Caller.OTHER_ORGANIZATION_ACCOUNT, ITEMS + "&cursor=" + valid));
      responses.put(
          "organization instead of the account",
          get(Caller.ORGANIZATION_PRODUCTION, ITEMS + "&cursor=" + valid));
      responses.put(
          "production cursor in sandbox",
          get(Caller.ORGANIZATION_SANDBOX, ITEMS + "&cursor=" + productionCursor));
      responses.put(
          "sandbox cursor in production",
          get(Caller.ORGANIZATION_PRODUCTION, ITEMS + "&cursor=" + sandboxCursor));
      responses.put(
          "organization cursor on behalf of an account",
          get(
              Caller.ORGANIZATION_PRODUCTION,
              ITEMS
                  + "&cursor="
                  + productionCursor
                  + "&account_id="
                  + PagingTestConfiguration.ACCOUNT_A));
      responses.put(
          "other listing",
          get(
              Caller.ACCOUNT_A,
              "/v1/test/paging/others?external_reference=r&limit=5&cursor=" + valid));
      responses.put(
          "other filter value",
          get(
              Caller.ACCOUNT_A,
              "/v1/test/paging/items?external_reference=s&limit=5&cursor=" + valid));
      responses.put(
          "without the filter",
          get(Caller.ACCOUNT_A, "/v1/test/paging/items?limit=5&cursor=" + valid));
      responses.put(
          "other direction",
          get(
              Caller.ACCOUNT_A,
              "/v1/test/paging/oldest?external_reference=r&limit=5&cursor=" + valid));

      String groupCursor = cursorOf(Caller.ACCOUNT_A, "/v1/test/paging/groups/a/items?limit=5");
      responses.put(
          "other parent in a nested listing",
          get(Caller.ACCOUNT_A, "/v1/test/paging/groups/b/items?limit=5&cursor=" + groupCursor));

      assertAllTheSame(responses, List.of(valid, sandboxCursor, productionCursor, groupCursor));
      assertThat(
              get(Caller.ACCOUNT_A, "/v1/test/paging/groups/a/items?limit=5&cursor=" + groupCursor)
                  .status())
          .as("controle: o mesmo pai")
          .isEqualTo(200);
      assertThat(
              get(
                      Caller.ORGANIZATION_PRODUCTION,
                      ITEMS
                          + "&cursor="
                          + targetCursor
                          + "&account_id="
                          + PagingTestConfiguration.ACCOUNT_A)
                  .status())
          .as("controle: a credencial de organização na mesma conta-alvo")
          .isEqualTo(200);
      assertThat(get(Caller.ACCOUNT_A, ITEMS + "&cursor=" + targetCursor).status())
          .as("a conta-alvo e a própria conta são o mesmo dono")
          .isEqualTo(200);
    }

    private String cursorOf(Caller caller, String target) {
      RawHttp.Response response = get(caller, target);
      assertThat(response.status()).as(caller.name()).isEqualTo(200);
      return json(response).path("next_cursor").asString();
    }

    private void assertAllTheSame(
        Map<String, RawHttp.Response> responses, java.util.Collection<String> cursors) {
      RawHttp.Response reference = responses.values().iterator().next();
      JsonNode body = json(reference);
      assertThat(reference.status()).isEqualTo(400);
      assertThat(body.path("error").path("code").asString()).isEqualTo("invalid_cursor");
      assertThat(body.path("error").path("fields")).isEmpty();
      for (Map.Entry<String, RawHttp.Response> entry : responses.entrySet()) {
        RawHttp.Response response = entry.getValue();
        assertThat(bodyWithoutRequestId(response))
            .as(entry.getKey())
            .isEqualTo(bodyWithoutRequestId(reference));
        assertThat(headWithoutRequestId(response))
            .as(entry.getKey())
            .isEqualTo(headWithoutRequestId(reference));
        for (String cursor : cursors) {
          String prefix = cursor.substring(0, Math.min(cursor.length(), 30));
          if (prefix.length() >= 20) {
            assertThat(response.head() + response.body()).as(entry.getKey()).doesNotContain(prefix);
          }
        }
      }
    }

    private String unknownVersion(byte[] bytes) throws Exception {
      byte[] content = Arrays.copyOf(bytes, 25);
      content[0] = 2;
      byte[] binding =
          CursorBinding.of(
              Caller.ACCOUNT_A.scope, listing("test_items"), Direction.NEWEST_FIRST, filters("r"));
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(TestCursorKeys.bytesOf(CURSOR_KEY), "HmacSHA256"));
      mac.update(content);
      mac.update(binding);
      return encode(ByteBuffer.allocate(57).put(content).put(mac.doFinal()).array());
    }

    private String anotherKey() {
      PagePosition position = new PagePosition(AT.plusSeconds(6), UUID.randomUUID());
      return new CursorCodec(TestCursorKeys.bytesOf(TestCursorKeys.generated()))
          .encode(
              position,
              CursorBinding.of(
                  Caller.ACCOUNT_A.scope,
                  listing("test_items"),
                  Direction.NEWEST_FIRST,
                  filters("r")));
    }
  }
}
