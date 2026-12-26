package io.github.okeimind.privacy.crypto;

import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.logging.LogTestData;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository.StoredSignerKey;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Caminhos de falha do HMAC da trilha e da cifra de campo e de imagem para a varredura de log, sem
 * banco: texto cifrado adulterado, truncado, vazio e com versão desconhecida; vínculo trocado
 * (coluna, linha, conta, organização, ambiente, outro signatário, campo aberto como imagem); linha
 * do keystore copiada para outra conta; chave destruída; nome de tabela fora da regra e valor acima
 * do limite. Os canários são o texto claro, a chave do signatário, as três subchaves, o texto
 * cifrado inteiro, o HMAC e o {@code key_ref}, gerados por código. Cada exceção é também registrada
 * com a exceção anexada, como faria um chamador descuidado. Os serviços não publicam métrica.
 */
public final class CryptoLogScan {

  private static final Logger CALLER =
      LoggerFactory.getLogger("io.github.okeimind.privacy.crypto.caller");

  public final List<String> lines = new ArrayList<>();
  public final List<String> exceptionTexts = new ArrayList<>();
  public final Map<String, Set<String>> canaries = new LinkedHashMap<>();

  public static CryptoLogScan run() {
    CryptoLogScan scan = new CryptoLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      scan.exercise();
      scan.lines.addAll(captured.lines());
    }
    return scan;
  }

  private void exercise() {
    CryptoFixture fixture = new CryptoFixture();
    TrailHmac hmac = fixture.hmac();
    FieldCrypto field = fixture.field();
    ImageCrypto image = fixture.image();
    UUID account = UUID.randomUUID();
    UUID organization = UUID.randomUUID();
    byte[] signerKey = CryptoFixture.random(32);
    UUID keyRef = fixture.knownKey(signerKey, account, KeyEnvironment.PRODUCTION);
    UUID other = fixture.newKey(account, KeyEnvironment.PRODUCTION);
    String plaintext = "canary-" + LogTestData.letters(12);

    canary("signer key", signerKey);
    canary("trail subkey", CryptoFixture.subkey(signerKey, "trail-hmac-v1"));
    canary("field subkey", CryptoFixture.subkey(signerKey, "field-enc-v1"));
    canary("image subkey", CryptoFixture.subkey(signerKey, "image-enc-v1"));
    canary("plaintext", plaintext.getBytes(StandardCharsets.UTF_8));
    canaries.computeIfAbsent("plaintext", n -> new LinkedHashSet<>()).add(plaintext);
    canaries.computeIfAbsent("key_ref", n -> new LinkedHashSet<>()).add(keyRef.toString());

    FieldBinding binding =
        new FieldBinding(
            KeyEnvironment.PRODUCTION,
            organization,
            account,
            keyRef,
            "signer",
            "phone_enc",
            UUID.randomUUID());
    byte[] sealed = field.encrypt(binding, plaintext);
    canary("ciphertext", sealed);
    String trailHmac = hmac.hmac(keyRef, plaintext);
    canaries.computeIfAbsent("hmac", n -> new LinkedHashSet<>()).add(trailHmac);
    canary("hmac", HexFormat.of().parseHex(trailHmac));
    ImageBinding imageBinding =
        new ImageBinding(
            KeyEnvironment.PRODUCTION, organization, account, keyRef, UUID.randomUUID());
    byte[] picture = plaintext.repeat(4).getBytes(StandardCharsets.UTF_8);
    byte[] sealedPicture = image.encrypt(imageBinding, picture);
    canary("ciphertext", sealedPicture);

    // Adulteração e formato
    for (int index : new int[] {0, 5, 20, sealed.length - 1}) {
      byte[] tampered = sealed.clone();
      tampered[index] ^= 1;
      attempt(() -> field.decrypt(binding, tampered));
    }
    attempt(() -> field.decrypt(binding, Arrays.copyOf(sealed, 20)));
    attempt(() -> field.decrypt(binding, Arrays.copyOf(sealed, sealed.length + 3)));
    attempt(() -> field.decrypt(binding, new byte[0]));
    byte[] unknownVersion = sealed.clone();
    unknownVersion[0] = (byte) 0xFF;
    attempt(() -> field.decrypt(binding, unknownVersion));
    byte[] tamperedPicture = sealedPicture.clone();
    tamperedPicture[30] ^= 1;
    attempt(() -> image.decrypt(imageBinding, tamperedPicture));

    // Vínculo trocado
    attempt(() -> field.decrypt(with(binding, "signer", "email_enc", binding.rowId()), sealed));
    attempt(() -> field.decrypt(with(binding, "signer", "phone_enc", UUID.randomUUID()), sealed));
    attempt(() ->
        field.decrypt(
            new FieldBinding(
                KeyEnvironment.SANDBOX,
                organization,
                account,
                keyRef,
                "signer",
                "phone_enc",
                binding.rowId()),
            sealed));
    attempt(() ->
        field.decrypt(
            new FieldBinding(
                KeyEnvironment.PRODUCTION,
                UUID.randomUUID(),
                account,
                keyRef,
                "signer",
                "phone_enc",
                binding.rowId()),
            sealed));
    attempt(() ->
        field.decrypt(
            new FieldBinding(
                KeyEnvironment.PRODUCTION,
                organization,
                UUID.randomUUID(),
                keyRef,
                "signer",
                "phone_enc",
                binding.rowId()),
            sealed));
    attempt(() ->
        field.decrypt(
            new FieldBinding(
                KeyEnvironment.PRODUCTION,
                organization,
                account,
                other,
                "signer",
                "phone_enc",
                binding.rowId()),
            sealed));
    attempt(() ->
        image.decrypt(
            new ImageBinding(
                KeyEnvironment.PRODUCTION, organization, account, keyRef, binding.rowId()),
            sealed));
    attempt(() -> with(binding, "Signer;DROP", "phone_enc", binding.rowId()));
    attempt(() -> field.encrypt(binding, plaintext.repeat(10_000)));

    // Linha do keystore copiada para outra conta
    StoredSignerKey row = fixture.repository.signerKey(other).orElseThrow();
    fixture.keys.evict(other);
    fixture.repository.replace(
        new StoredSignerKey(
            other, UUID.randomUUID(), row.environment(), row.wrapped(), row.kekVersion()));
    attempt(() -> hmac.hmac(other, plaintext));
    canary("wrapped key", row.wrapped());

    // Chave destruída
    fixture.destroy(keyRef);
    attempt(() -> hmac.hmac(keyRef, plaintext));
    attempt(() -> hmac.matches(keyRef, plaintext, trailHmac));
    attempt(() -> field.decrypt(binding, sealed));
    attempt(() -> field.encrypt(binding, plaintext));
    attempt(() -> image.decrypt(imageBinding, sealedPicture));
    attempt(() -> image.encrypt(imageBinding, picture));
  }

  private static FieldBinding with(FieldBinding b, String table, String column, UUID row) {
    return new FieldBinding(
        b.environment(), b.organizationId(), b.accountId(), b.keyRef(), table, column, row);
  }

  @FunctionalInterface
  private interface Action {
    Object run();
  }

  private void attempt(Action action) {
    RuntimeException failure = null;
    try {
      action.run();
    } catch (RuntimeException e) {
      failure = e;
    }
    if (failure == null) {
      throw new AssertionError("the failure path did not fail");
    }
    StringBuilder text = new StringBuilder();
    for (Throwable current = failure; current != null; current = current.getCause()) {
      text.append(current).append('\n');
    }
    exceptionTexts.add(text.toString());
    CALLER.warn("crypto failure: " + failure, failure);
  }

  private void canary(String name, byte[] bytes) {
    Set<String> forms = canaries.computeIfAbsent(name, n -> new LinkedHashSet<>());
    forms.addAll(LogTestData.loggedForms(HexFormat.of().formatHex(bytes)));
    forms.addAll(LogTestData.loggedForms(HexFormat.of().withUpperCase().formatHex(bytes)));
    forms.addAll(LogTestData.loggedForms(Base64.getEncoder().encodeToString(bytes)));
    forms.addAll(
        LogTestData.loggedForms(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)));
    forms.add(Arrays.toString(bytes));
  }
}
