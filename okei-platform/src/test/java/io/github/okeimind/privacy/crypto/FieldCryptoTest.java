package io.github.okeimind.privacy.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.privacy.KeyEnvironment;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Cifra de campo: AAD v1 com vetor literal, formato v1 conferido por fora do serviço, ida e volta,
 * limites, nomes de tabela e coluna, nonce e cifra não determinística, adulteração e troca de
 * vínculo. As chaves nascem em código a cada execução.
 */
class FieldCryptoTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final UUID ORGANIZATION = UUID.fromString("01020304-0506-0708-090a-0b0c0d0e0f10");
  private static final UUID ACCOUNT = UUID.fromString("11121314-1516-1718-191a-1b1c1d1e1f20");
  private static final UUID KEY_REF = UUID.fromString("21222324-2526-2728-292a-2b2c2d2e2f30");
  private static final UUID ROW = UUID.fromString("31323334-3536-3738-393a-3b3c3d3e3f40");

  /** AAD v1 esperada para o vínculo fixo: escrita à mão, byte a byte, e não lida do código. */
  private static final String EXPECTED_AAD =
      "01" // versão
          + "01" // uso: campo
          + "01" // ambiente: production
          + "0102030405060708090a0b0c0d0e0f10" // organization_id
          + "1112131415161718191a1b1c1d1e1f20" // account_id
          + "2122232425262728292a2b2c2d2e2f30" // key_ref
          + "3132333435363738393a3b3c3d3e3f40" // id da linha
          + "06" // tamanho da tabela
          + "7369676e6572" // signer
          + "09" // tamanho da coluna
          + "70686f6e655f656e63"; // phone_enc

  private final CryptoFixture fixture = new CryptoFixture();
  private final FieldCrypto service = fixture.field();

  private FieldBinding binding(UUID keyRef) {
    return new FieldBinding(
        KeyEnvironment.PRODUCTION,
        UUID.randomUUID(),
        UUID.randomUUID(),
        keyRef,
        "signer",
        "phone_enc",
        UUID.randomUUID());
  }

  private UUID key() {
    return fixture.newKey(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
  }

  // AAD e formato

  @Test
  void aadOfAFixedBindingIsTheLiteralVector() {
    FieldBinding fixed =
        new FieldBinding(
            KeyEnvironment.PRODUCTION, ORGANIZATION, ACCOUNT, KEY_REF, "signer", "phone_enc", ROW);
    FieldBinding sandbox =
        new FieldBinding(
            KeyEnvironment.SANDBOX, ORGANIZATION, ACCOUNT, KEY_REF, "signer", "phone_enc", ROW);

    assertThat(HEX.formatHex(fixed.aad())).isEqualTo(EXPECTED_AAD);
    assertThat(HEX.formatHex(sandbox.aad()))
        .isEqualTo(EXPECTED_AAD.substring(0, 4) + "02" + EXPECTED_AAD.substring(6));
  }

  @Test
  void ciphertextIsVersionNonceCiphertextAndTagAndOpensByHandWithTheFieldSubkey() throws Exception {
    byte[] signerKey = CryptoFixture.random(32);
    UUID keyRef = fixture.knownKey(signerKey, ACCOUNT, KeyEnvironment.PRODUCTION);
    FieldBinding fixed =
        new FieldBinding(
            KeyEnvironment.PRODUCTION, ORGANIZATION, ACCOUNT, keyRef, "signer", "phone_enc", ROW);
    String value = "+5500900001234";

    byte[] sealed = service.encrypt(fixed, value);

    assertThat(sealed).hasSize(1 + 12 + value.length() + 16);
    assertThat(sealed[0]).isEqualTo((byte) 0x01);
    byte[] aad =
        HEX.parseHex(EXPECTED_AAD.replace("2122232425262728292a2b2c2d2e2f30", hex(keyRef)));
    byte[] fieldSubkey = CryptoFixture.subkey(signerKey, "field-enc-v1");
    assertThat(
            new String(CryptoFixture.openByHand(fieldSubkey, aad, sealed), StandardCharsets.UTF_8))
        .isEqualTo(value);
    for (String other : List.of("trail-hmac-v1", "image-enc-v1")) {
      assertThatThrownBy(
              () -> CryptoFixture.openByHand(CryptoFixture.subkey(signerKey, other), aad, sealed))
          .as(other)
          .isInstanceOf(GeneralSecurityException.class);
    }
    assertThatThrownBy(() -> CryptoFixture.openByHand(fieldSubkey, new byte[0], sealed))
        .as("sem a AAD")
        .isInstanceOf(GeneralSecurityException.class);
  }

  // Ida e volta e limites

  @Test
  void roundTripReturnsExactlyTheInputForEveryLengthUpTo4KiB() {
    UUID keyRef = key();
    FieldBinding binding = binding(keyRef);
    StringBuilder value = new StringBuilder();
    for (int length = 0; length <= 4096; length++) {
      String text = value.toString();
      assertThat(service.decrypt(binding, service.encrypt(binding, text))).isEqualTo(text);
      value.append((char) ('a' + length % 26));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Conceição",
        "São João D'Ávila Müller",
        "😀👍🏽",
        "é",
        "  \t\n",
        "日本語のテキスト",
        "\u0000"
      })
  void roundTripKeepsAccentsEmojiAndControlCharacters(String value) {
    FieldBinding binding = binding(key());

    assertThat(service.decrypt(binding, service.encrypt(binding, value))).isEqualTo(value);
  }

  @Test
  void valueAboveTheLimitIsRefusedBeforeTouchingTheKey() {
    FieldBinding missingKey = binding(UUID.randomUUID());
    FieldBinding binding = binding(key());
    String limit = "a".repeat(FieldCrypto.DEFAULT_MAX_BYTES);
    String twoByteLimit = "é".repeat(FieldCrypto.DEFAULT_MAX_BYTES / 2);

    assertThat(service.decrypt(binding, service.encrypt(binding, limit))).isEqualTo(limit);
    assertThat(service.decrypt(binding, service.encrypt(binding, twoByteLimit)))
        .isEqualTo(twoByteLimit);
    for (String above : List.of(limit + "a", twoByteLimit + "é", twoByteLimit + "a")) {
      assertThatThrownBy(() -> service.encrypt(missingKey, above))
          .isInstanceOfSatisfying(
              CryptoInputRejectedException.class,
              e -> assertThat(e.reason()).isEqualTo(CryptoInputRejectedException.Reason.TOO_LARGE));
    }
  }

  @Test
  void limitIsConfigurable() {
    FieldCrypto small = new FieldCrypto(fixture.lease(), 10);
    FieldBinding binding = binding(key());

    assertThat(small.maxBytes()).isEqualTo(10);
    assertThat(small.decrypt(binding, small.encrypt(binding, "0123456789")))
        .isEqualTo("0123456789");
    assertThatThrownBy(() -> small.encrypt(binding, "0123456789a"))
        .isInstanceOf(CryptoInputRejectedException.class);
    assertThatThrownBy(() -> small.encrypt(binding, "012345678é"))
        .isInstanceOf(CryptoInputRejectedException.class);
    assertThatThrownBy(() -> new FieldCrypto(fixture.lease(), 0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void textThatIsNotValidUnicodeIsRefused() {
    FieldBinding binding = binding(key());

    for (String malformed : List.of("abc\uD800", "abc\uDC00", "\uDE00\uD83Dabc", "abc?\uD83D")) {
      assertThatThrownBy(() -> service.encrypt(binding, malformed))
          .isInstanceOfSatisfying(
              CryptoInputRejectedException.class,
              e ->
                  assertThat(e.reason())
                      .isEqualTo(CryptoInputRejectedException.Reason.INVALID_TEXT));
    }
  }

  @Test
  void bindingToStringShowsOnlyTheTableAndTheColumn() {
    FieldBinding field =
        new FieldBinding(
            KeyEnvironment.PRODUCTION, ORGANIZATION, ACCOUNT, KEY_REF, "signer", "phone_enc", ROW);
    ImageBinding image =
        new ImageBinding(KeyEnvironment.SANDBOX, ORGANIZATION, ACCOUNT, KEY_REF, ROW);

    assertThat(field.toString()).isEqualTo("FieldBinding[signer.phone_enc]");
    assertThat(image.toString()).isEqualTo("ImageBinding[evidence.storage_key]");
    for (UUID id : List.of(ORGANIZATION, ACCOUNT, KEY_REF, ROW)) {
      assertThat(field.toString() + image.toString())
          .doesNotContain(id.toString())
          .doesNotContain(hex(id));
    }
  }

  // Nomes de tabela e coluna

  @Test
  void namesWith1To63BytesOfTheAllowedSetAreAccepted() {
    for (String name : List.of("a", "signer", "phone_enc", "t0_9", "a".repeat(63))) {
      assertThatCode(() -> bindingNamed(name, "phone_enc")).as(name).doesNotThrowAnyException();
      assertThatCode(() -> bindingNamed("signer", name)).as(name).doesNotThrowAnyException();
    }
  }

  @Test
  void emptyLongAndOutOfSetNamesAreRefusedWithATypedException() {
    assertRefused("", InvalidBindingException.Problem.EMPTY);
    assertRefused("a".repeat(64), InvalidBindingException.Problem.TOO_LONG);
    assertRefused("a".repeat(200), InvalidBindingException.Problem.TOO_LONG);
    for (String name :
        List.of(
            "Signer",
            "signer-enc",
            "signer enc",
            "signer.phone_enc",
            "sígner",
            "signer\u0000",
            "signer\n",
            "public.signer",
            "\"signer\"",
            "ｓigner")) {
      assertRefused(name, InvalidBindingException.Problem.INVALID_CHARACTER);
    }
  }

  private void assertRefused(String name, InvalidBindingException.Problem problem) {
    assertThatThrownBy(() -> bindingNamed(name, "phone_enc"))
        .as("tabela %s", name)
        .isInstanceOfSatisfying(
            InvalidBindingException.class,
            e -> {
              assertThat(e.part()).isEqualTo(InvalidBindingException.Part.TABLE);
              assertThat(e.problem()).isEqualTo(problem);
            });
    assertThatThrownBy(() -> bindingNamed("signer", name))
        .as("coluna %s", name)
        .isInstanceOfSatisfying(
            InvalidBindingException.class,
            e -> {
              assertThat(e.part()).isEqualTo(InvalidBindingException.Part.COLUMN);
              assertThat(e.problem()).isEqualTo(problem);
            });
  }

  private static FieldBinding bindingNamed(String table, String column) {
    return new FieldBinding(
        KeyEnvironment.PRODUCTION,
        ORGANIZATION,
        ACCOUNT,
        KEY_REF,
        table,
        column,
        UUID.randomUUID());
  }

  // Nonce e determinismo

  @Test
  void tenThousandEncryptionsOfTheSameValueRepeatNeitherNonceNorCiphertext() {
    FieldBinding binding = binding(key());
    String value = "signer" + HEX.formatHex(CryptoFixture.random(8)) + "@example.com";
    byte[] plain = value.getBytes(StandardCharsets.UTF_8);
    Set<String> nonces = new HashSet<>();
    Set<String> ciphertexts = new HashSet<>();

    for (int i = 0; i < 10_000; i++) {
      byte[] sealed = service.encrypt(binding, value);
      nonces.add(HEX.formatHex(Arrays.copyOfRange(sealed, 1, 13)));
      ciphertexts.add(HEX.formatHex(sealed));
      assertThat(CryptoFixture.indexOf(sealed, plain)).isEqualTo(-1);
    }

    assertThat(nonces).hasSize(10_000);
    assertThat(ciphertexts).hasSize(10_000);
  }

  // Adulteração

  @Test
  void aFlippedBitInTheNonceCiphertextOrTagFailsAuthentication() {
    FieldBinding binding = binding(key());
    byte[] sealed = service.encrypt(binding, "+5500900009876");

    for (int index = 1; index < sealed.length; index++) {
      for (int bit = 0; bit < 8; bit++) {
        byte[] tampered = sealed.clone();
        tampered[index] ^= (byte) (1 << bit);
        assertAuthenticationFailure(() -> service.decrypt(binding, tampered), sealed);
      }
    }
  }

  @Test
  void aFlippedBitInTheVersionIsAFormatFailure() {
    FieldBinding binding = binding(key());
    byte[] sealed = service.encrypt(binding, "+5500900009876");

    for (int bit = 0; bit < 8; bit++) {
      byte[] tampered = sealed.clone();
      tampered[0] ^= (byte) (1 << bit);
      assertThatThrownBy(() -> service.decrypt(binding, tampered))
          .isInstanceOf(CiphertextFormatException.class);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {0x00, 0x02, 0xFF})
  void unknownVersionIsAFormatFailure(int version) {
    FieldBinding binding = binding(key());
    byte[] sealed = service.encrypt(binding, "x");
    sealed[0] = (byte) version;

    assertThatThrownBy(() -> service.decrypt(binding, sealed))
        .isInstanceOf(CiphertextFormatException.class)
        .hasMessage("unknown ciphertext format version")
        .hasNoCause();
  }

  @Test
  void truncatedAtAnyLengthExtendedEmptyAndNonceFromAnotherTextFailAuthentication() {
    FieldBinding binding = binding(key());
    byte[] sealed = service.encrypt(binding, "signer5@example.com");
    byte[] other = service.encrypt(binding, "signer5@example.com");

    for (int length = 0; length < sealed.length; length++) {
      byte[] truncated = Arrays.copyOf(sealed, length);
      assertAuthenticationFailure(() -> service.decrypt(binding, truncated), sealed);
    }
    for (int extra : List.of(1, 16, 1024)) {
      byte[] extended = Arrays.copyOf(sealed, sealed.length + extra);
      assertAuthenticationFailure(() -> service.decrypt(binding, extended), sealed);
    }
    byte[] swapped = sealed.clone();
    System.arraycopy(other, 1, swapped, 1, 12);
    assertAuthenticationFailure(() -> service.decrypt(binding, swapped), sealed);
    assertThat(service.decrypt(binding, sealed)).isEqualTo("signer5@example.com");
  }

  // Troca de vínculo

  @Test
  void ciphertextOpensOnlyWithTheBindingItWasSealedWith() {
    UUID account = UUID.randomUUID();
    UUID keyRef = fixture.newKey(account, KeyEnvironment.PRODUCTION);
    UUID otherSigner = fixture.newKey(account, KeyEnvironment.PRODUCTION);
    UUID organization = UUID.randomUUID();
    UUID row = UUID.randomUUID();
    FieldBinding original =
        new FieldBinding(
            KeyEnvironment.PRODUCTION, organization, account, keyRef, "signer", "phone_enc", row);
    byte[] sealed = service.encrypt(original, "+5500900005555");

    List<Function<FieldBinding, FieldBinding>> swaps =
        List.of(
            b -> with(b, "signer", "email_enc", b.rowId()),
            b -> with(b, "signer", "name_enc", b.rowId()),
            b -> with(b, b.table(), b.column(), UUID.randomUUID()),
            b -> with(b, "evidence", b.column(), b.rowId()),
            b -> with(b, "signerphone", "_enc", b.rowId()),
            b ->
                new FieldBinding(
                    b.environment(),
                    b.organizationId(),
                    UUID.randomUUID(),
                    b.keyRef(),
                    b.table(),
                    b.column(),
                    b.rowId()),
            b ->
                new FieldBinding(
                    b.environment(),
                    UUID.randomUUID(),
                    b.accountId(),
                    b.keyRef(),
                    b.table(),
                    b.column(),
                    b.rowId()),
            b ->
                new FieldBinding(
                    KeyEnvironment.SANDBOX,
                    b.organizationId(),
                    b.accountId(),
                    b.keyRef(),
                    b.table(),
                    b.column(),
                    b.rowId()),
            b ->
                new FieldBinding(
                    b.environment(),
                    b.organizationId(),
                    b.accountId(),
                    otherSigner,
                    b.table(),
                    b.column(),
                    b.rowId()));

    for (Function<FieldBinding, FieldBinding> swap : swaps) {
      FieldBinding swapped = swap.apply(original);
      assertAuthenticationFailure(() -> service.decrypt(swapped, sealed), sealed);
    }
    assertThat(service.decrypt(original, sealed)).isEqualTo("+5500900005555");
  }

  @Test
  void fieldCiphertextDoesNotOpenAsAnImageOfTheSameRow() {
    UUID account = UUID.randomUUID();
    UUID organization = UUID.randomUUID();
    UUID keyRef = fixture.newKey(account, KeyEnvironment.PRODUCTION);
    UUID evidence = UUID.randomUUID();
    FieldBinding field =
        new FieldBinding(
            KeyEnvironment.PRODUCTION,
            organization,
            account,
            keyRef,
            ImageBinding.TABLE,
            ImageBinding.COLUMN,
            evidence);
    ImageBinding image =
        new ImageBinding(KeyEnvironment.PRODUCTION, organization, account, keyRef, evidence);
    byte[] sealed = service.encrypt(field, "valor");

    assertAuthenticationFailure(() -> fixture.image().decrypt(image, sealed), sealed);
    assertThat(service.decrypt(field, sealed)).isEqualTo("valor");
  }

  // Chave

  @Test
  void subkeyDerivedForEachUseIsZeroedAtTheEndAlsoOnFailure() {
    FieldBinding binding = binding(key());
    byte[] sealed = service.encrypt(binding, "x");
    service.decrypt(binding, sealed);
    byte[] tampered = sealed.clone();
    tampered[tampered.length - 1] ^= 1;
    assertThatThrownBy(() -> service.decrypt(binding, tampered))
        .isInstanceOf(CiphertextAuthenticationException.class);

    assertThat(fixture.derived).hasSize(3);
    assertThat(fixture.derived)
        .allSatisfy(subkey -> assertThat(subkey).hasSize(32).containsOnly((byte) 0));
  }

  @Test
  void destroyedKeyFailsToEncryptAndToDecrypt() {
    UUID keyRef = key();
    FieldBinding binding = binding(keyRef);
    byte[] sealed = service.encrypt(binding, "x");
    fixture.destroy(keyRef);

    assertThatThrownBy(() -> service.decrypt(binding, sealed))
        .isInstanceOf(SignerKeyUnavailableException.class);
    assertThatThrownBy(() -> service.encrypt(binding, "x"))
        .isInstanceOf(SignerKeyUnavailableException.class);
  }

  private static FieldBinding with(FieldBinding b, String table, String column, UUID row) {
    return new FieldBinding(
        b.environment(), b.organizationId(), b.accountId(), b.keyRef(), table, column, row);
  }

  /** Falha de autenticação tipada, com mensagem fixa, sem causa e sem bytes do texto cifrado. */
  static void assertAuthenticationFailure(
      org.assertj.core.api.ThrowableAssert.ThrowingCallable call, byte[] sealed) {
    assertThatThrownBy(call)
        .isInstanceOf(CiphertextAuthenticationException.class)
        .hasMessage("ciphertext does not authenticate with its binding")
        .hasNoCause()
        .satisfies(e ->
            assertThat(String.valueOf(e))
                .doesNotContain(HEX.formatHex(sealed))
                .doesNotContain(Base64.getEncoder().encodeToString(sealed))
                .doesNotContain(HEX.formatHex(Arrays.copyOfRange(sealed, 13, sealed.length))));
  }

  private static String hex(UUID uuid) {
    return uuid.toString().replace("-", "");
  }
}
