package io.github.okeimind.privacy.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.SignerSubkeys;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository.StoredSignerKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * HMAC da trilha: o primitivo contra a RFC 4231, a subchave da trilha, o formato de saída, a
 * separação entre signatários, contas e ambientes, a comparação em tempo constante e a adivinhação
 * por dicionário sem a chave do signatário.
 */
class TrailHmacTest {

  private static final HexFormat HEX = HexFormat.of();

  private final CryptoFixture fixture = new CryptoFixture();
  private final TrailHmac service = fixture.hmac();

  // Primitivo

  @ParameterizedTest(name = "RFC 4231, caso {0}")
  @CsvSource({
    "1, 0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b, 4869205468657265,"
        + " b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
    "2, 4a656665, 7768617420646f2079612077616e7420666f72206e6f7468696e673f,"
        + " 5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
    "3, aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa,"
        + " dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd,"
        + " 773ea91e36800e46854db8ebd09181a72959098b3ef8c122d9635514ced565fe",
    "4, 0102030405060708090a0b0c0d0e0f10111213141516171819,"
        + " cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd,"
        + " 82558a389a443c0ea4cc819899f2083a85f0faa3e578f8077a2e3ff46729665b"
  })
  void primitivePassesTheRfc4231Vectors(int testCase, String key, String data, String expected) {
    assertThat(HEX.formatHex(TrailHmac.hmacSha256(HEX.parseHex(key), HEX.parseHex(data))))
        .as("caso %d", testCase)
        .isEqualTo(expected);
  }

  // Subchave e formato

  @Test
  void hmacIsTheHmacSha256OfTheUtf8BytesWithTheTrailSubkeyInLowercaseHex() {
    byte[] signerKey = CryptoFixture.random(32);
    UUID keyRef = fixture.knownKey(signerKey, UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    String value = "Conceição D'Ávila ✓ 😀";

    String hmac = service.hmac(keyRef, value);

    byte[] trailSubkey = CryptoFixture.subkey(signerKey, "trail-hmac-v1");
    assertThat(hmac)
        .hasSize(64)
        .matches("[0-9a-f]{64}")
        .isEqualTo(HEX.formatHex(CryptoFixture.hmacByHand(trailSubkey, value)))
        .isNotEqualTo(
            HEX.formatHex(
                CryptoFixture.hmacByHand(CryptoFixture.subkey(signerKey, "field-enc-v1"), value)))
        .isNotEqualTo(
            HEX.formatHex(
                CryptoFixture.hmacByHand(CryptoFixture.subkey(signerKey, "image-enc-v1"), value)))
        .isNotEqualTo(HEX.formatHex(CryptoFixture.hmacByHand(signerKey, value)));
  }

  @Test
  void hmacIsNeverTheSha256OfTheValue() throws Exception {
    UUID keyRef = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    for (String value : List.of("", "signer1@example.com", "+5500900001234", "52998224725")) {
      String sha256 =
          HEX.formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
      assertThat(service.hmac(keyRef, value)).isNotEqualTo(sha256);
    }
  }

  // Separação

  @Test
  void sameValueGivesDifferentHmacsForTwoSignersOfTheSameAccount() {
    UUID account = UUID.randomUUID();
    UUID first = fixture.newKey(account, KeyEnvironment.PRODUCTION);
    UUID second = fixture.newKey(account, KeyEnvironment.PRODUCTION);

    assertThat(service.hmac(first, "signer7@example.com"))
        .isNotEqualTo(service.hmac(second, "signer7@example.com"));
  }

  @Test
  void sameValueGivesDifferentHmacsInDifferentAccountsAndEnvironments() {
    UUID inProduction = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    UUID otherAccount = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    UUID inSandbox = fixture.newKey(UUID.randomUUID(), KeyEnvironment.SANDBOX);

    List<String> hmacs =
        List.of(
            service.hmac(inProduction, "+5500900004321"),
            service.hmac(otherAccount, "+5500900004321"),
            service.hmac(inSandbox, "+5500900004321"));

    assertThat(hmacs).doesNotHaveDuplicates();
  }

  @Test
  void sameValueAndKeyGiveTheSameHmacAndDifferentValuesDoNotMatch() {
    UUID keyRef = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);

    assertThat(service.hmac(keyRef, "a@example.com"))
        .isEqualTo(service.hmac(keyRef, "a@example.com"))
        .isEqualTo(fixture.hmac().hmac(keyRef, "a@example.com"));
    List<String> variants =
        List.of(
            "jose@example.com",
            "Jose@example.com",
            "JOSE@EXAMPLE.COM",
            " jose@example.com",
            "jose@example.com ",
            "josé@example.com",
            "josé@example.com");
    List<String> hmacs = new ArrayList<>();
    for (String variant : variants) {
      hmacs.add(service.hmac(keyRef, variant));
    }
    assertThat(hmacs).as("o serviço não normaliza").doesNotHaveDuplicates();
  }

  // Comparação

  @Test
  void matchesAcceptsTheRecomputedHmacAndRefusesEverythingElse() {
    UUID keyRef = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    String hmac = service.hmac(keyRef, "+5500900001111");
    char last = hmac.charAt(63);
    String lastChanged = hmac.substring(0, 63) + (last == '0' ? '1' : '0');

    assertThat(service.matches(keyRef, "+5500900001111", hmac)).isTrue();
    assertThat(service.matches(keyRef, "+5500900001112", hmac)).isFalse();
    assertThat(service.matches(keyRef, "+5500900001111", lastChanged)).isFalse();
    assertThat(service.matches(keyRef, "+5500900001111", hmac.toUpperCase(Locale.ROOT))).isFalse();
    assertThat(service.matches(keyRef, "+5500900001111", hmac.substring(1))).isFalse();
    assertThat(service.matches(keyRef, "+5500900001111", hmac + "0")).isFalse();
    assertThat(service.matches(keyRef, "+5500900001111", "z".repeat(64))).isFalse();
    assertThat(service.matches(keyRef, "+5500900001111", "")).isFalse();
  }

  @Test
  void comparisonGoesThroughTheInjectedComparatorWithTheRecomputedBytes() {
    UUID keyRef = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    String hmac = service.hmac(keyRef, "signer3@example.com");
    AtomicInteger calls = new AtomicInteger();
    List<byte[]> seen = new ArrayList<>();
    TrailHmac.Comparison recording =
        (expected, received) -> {
          calls.incrementAndGet();
          seen.add(expected.clone());
          seen.add(received.clone());
          return MessageDigest.isEqual(expected, received);
        };
    TrailHmac instrumented = new TrailHmac(fixture.lease(), recording);
    TrailHmac refusing = new TrailHmac(fixture.lease(), (expected, received) -> false);

    assertThat(instrumented.matches(keyRef, "signer3@example.com", hmac)).isTrue();
    assertThat(calls).hasValue(1);
    assertThat(seen.get(0)).isEqualTo(HEX.parseHex(hmac));
    assertThat(seen.get(1)).isEqualTo(HEX.parseHex(hmac));
    assertThat(refusing.matches(keyRef, "signer3@example.com", hmac))
        .as("o resultado vem do comparador, e não de outra comparação")
        .isFalse();
  }

  @Test
  void productionComparatorIsMessageDigestIsEqual() {
    byte[] a = CryptoFixture.random(32);
    byte[] b = a.clone();
    b[31] ^= 1;

    assertThat(TrailHmac.CONSTANT_TIME.equal(a, a.clone())).isTrue();
    assertThat(TrailHmac.CONSTANT_TIME.equal(a, b)).isFalse();
    assertThat(TrailHmac.CONSTANT_TIME.equal(a, Arrays.copyOf(a, 31))).isFalse();
  }

  @Test
  void comparisonTimeIsRecorded() {
    UUID keyRef = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    String hmac = service.hmac(keyRef, "signer9@example.com");
    String firstDiffers = (hmac.charAt(0) == '0' ? '1' : '0') + hmac.substring(1);
    String lastDiffers = hmac.substring(0, 63) + (hmac.charAt(63) == '0' ? '1' : '0');
    byte[] expected = HEX.parseHex(hmac);
    byte[][] candidates = {HEX.parseHex(firstDiffers), HEX.parseHex(lastDiffers), expected};
    long[] totals = new long[3];
    for (int round = 0; round < 200_000; round++) {
      for (int i = 0; i < 3; i++) {
        long start = System.nanoTime();
        MessageDigest.isEqual(expected, candidates[i]);
        totals[i] += System.nanoTime() - start;
      }
    }
    // Registro, sem critério: o tempo depende da máquina
    System.out.printf(
        Locale.ROOT,
        "comparação de HMAC (ns por chamada): primeiro byte %.1f, último byte %.1f, igual %.1f%n",
        totals[0] / 200_000.0,
        totals[1] / 200_000.0,
        totals[2] / 200_000.0);
  }

  @Test
  void unpairedSurrogatesAreRefusedBeforeTheKeyAndNeverCollideWithAQuestionMark() {
    UUID keyRef = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    UUID missing = UUID.randomUUID();
    String questionMark = service.hmac(keyRef, "ana?");

    for (String malformed :
        List.of("ana\uD800", "ana\uDC00", "\uD800ana", "ana\uDE00\uD83D", "ana\uD83D?")) {
      assertThatThrownBy(() -> service.hmac(keyRef, malformed))
          .as(HEX.formatHex(malformed.getBytes(StandardCharsets.UTF_16BE)))
          .isInstanceOfSatisfying(
              CryptoInputRejectedException.class,
              e ->
                  assertThat(e.reason())
                      .isEqualTo(CryptoInputRejectedException.Reason.INVALID_TEXT))
          .hasNoCause();
      assertThatThrownBy(() -> service.matches(keyRef, malformed, questionMark))
          .isInstanceOf(CryptoInputRejectedException.class);
      assertThatThrownBy(() -> service.hmac(missing, malformed))
          .as("recusado antes de buscar a chave")
          .isInstanceOf(CryptoInputRejectedException.class);
    }
    assertThat(service.hmac(keyRef, "ana\uD83D\uDE00"))
        .as("o par completo é aceito")
        .isNotEqualTo(questionMark);
  }

  @Test
  void nullInputIsRefused() {
    UUID keyRef = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    String hmac = service.hmac(keyRef, "x");

    assertThatThrownBy(() -> service.hmac(keyRef, nullString()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> service.hmac(nullUuid(), "x"))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> service.matches(keyRef, nullString(), hmac))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> service.matches(keyRef, "x", nullString()))
        .isInstanceOf(NullPointerException.class);
  }

  // Chave

  @Test
  void subkeyDerivedForEachUseIsZeroedAtTheEnd() {
    UUID keyRef = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);

    service.hmac(keyRef, "signer1@example.com");
    service.matches(keyRef, "signer1@example.com", "0".repeat(64));

    assertThat(fixture.derived).hasSize(2);
    assertThat(fixture.derived.get(0)).isNotSameAs(fixture.derived.get(1));
    assertThat(fixture.derived)
        .allSatisfy(subkey -> assertThat(subkey).hasSize(32).containsOnly((byte) 0));
  }

  @Test
  void destroyedOrMissingKeyFailsWithTheFixedReason() {
    UUID keyRef = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    String hmac = service.hmac(keyRef, "signer2@example.com");
    fixture.destroy(keyRef);

    assertThatThrownBy(() -> service.hmac(keyRef, "signer2@example.com"))
        .isInstanceOfSatisfying(
            SignerKeyUnavailableException.class,
            e ->
                assertThat(e.reason())
                    .isEqualTo(SignerKeyUnavailableException.Reason.DESTROYED_OR_ABSENT))
        .hasMessage("signer key is unavailable: destroyed or absent")
        .hasNoCause();
    assertThatThrownBy(() -> service.matches(keyRef, "signer2@example.com", hmac))
        .isInstanceOf(SignerKeyUnavailableException.class);
    assertThatThrownBy(() -> service.hmac(UUID.randomUUID(), "x"))
        .isInstanceOf(SignerKeyUnavailableException.class);
  }

  @Test
  void keystoreRowCopiedToAnotherAccountDoesNotUnwrapAndTheHmacFails() {
    UUID keyRef = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    StoredSignerKey row = fixture.repository.signerKey(keyRef).orElseThrow();
    fixture.keys.evict(keyRef);
    fixture.repository.replace(
        new StoredSignerKey(
            keyRef, UUID.randomUUID(), row.environment(), row.wrapped(), row.kekVersion()));

    assertThatThrownBy(() -> service.hmac(keyRef, "x"))
        .isInstanceOfSatisfying(
            SignerKeyUnavailableException.class,
            e ->
                assertThat(e.reason())
                    .isEqualTo(SignerKeyUnavailableException.Reason.DOES_NOT_UNWRAP))
        .hasNoCause();
  }

  // Dicionário

  @Test
  void dictionaryGuessFindsTheValueOnlyWithTheSignerTrailSubkey() throws Exception {
    UUID account = UUID.randomUUID();
    UUID victim = fixture.newKey(account, KeyEnvironment.PRODUCTION);
    UUID sibling = fixture.newKey(account, KeyEnvironment.PRODUCTION);
    UUID attackerOwn = fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    List<String> emails = new ArrayList<>();
    List<String> cpfs = new ArrayList<>();
    for (int i = 0; i < 1_000; i++) {
      emails.add(String.format(Locale.ROOT, "signer%04d@example.com", i));
      cpfs.add(Cpfs.of(i));
    }
    String email = emails.get(731);
    String cpf = cpfs.get(412);
    String emailHmac = service.hmac(victim, email);
    String cpfHmac = service.hmac(victim, cpf);

    assertThat(guess(emailHmac, emails, fixture.keys.subkeys(victim)))
        .as("controle positivo")
        .contains(email);
    assertThat(guess(cpfHmac, cpfs, fixture.keys.subkeys(victim))).contains(cpf);
    assertThat(guess(emailHmac, emails, fixture.keys.subkeys(sibling))).isEmpty();
    assertThat(guess(emailHmac, emails, fixture.keys.subkeys(attackerOwn))).isEmpty();
    assertThat(guess(cpfHmac, cpfs, fixture.keys.subkeys(attackerOwn))).isEmpty();
    assertThat(unkeyedGuess(emailHmac, emails)).isEmpty();
    assertThat(unkeyedGuess(cpfHmac, cpfs)).isEmpty();
  }

  private static Optional<String> guess(String hmac, List<String> space, SignerSubkeys subkeys) {
    byte[] key = subkeys.trailHmac();
    for (String candidate : space) {
      if (HEX.formatHex(CryptoFixture.hmacByHand(key, candidate)).equals(hmac)) {
        return Optional.of(candidate);
      }
    }
    return Optional.empty();
  }

  /** Sem chave: SHA-256 puro e HMAC com chave vazia e com o rótulo da subchave. */
  private static Optional<String> unkeyedGuess(String hmac, List<String> space) throws Exception {
    for (String candidate : space) {
      byte[] bytes = candidate.getBytes(StandardCharsets.UTF_8);
      List<String> forms =
          List.of(
              HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
              HEX.formatHex(CryptoFixture.hmacByHand(new byte[32], candidate)),
              HEX.formatHex(
                  CryptoFixture.hmacByHand(
                      "trail-hmac-v1".getBytes(StandardCharsets.US_ASCII), candidate)));
      if (forms.contains(hmac)) {
        return Optional.of(candidate);
      }
    }
    return Optional.empty();
  }

  private static String nullString() {
    return null;
  }

  private static UUID nullUuid() {
    return null;
  }
}
