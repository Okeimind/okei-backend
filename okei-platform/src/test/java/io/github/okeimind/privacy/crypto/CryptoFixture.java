package io.github.okeimind.privacy.crypto;

import io.github.okeimind.privacy.InMemoryKms;
import io.github.okeimind.privacy.InMemorySignerKeyRepository;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.TestMasterKeys;
import io.github.okeimind.privacy.internal.keys.Aead;
import io.github.okeimind.privacy.internal.keys.Hkdf;
import io.github.okeimind.privacy.internal.keys.KeyWrapping;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository.StoredSignerKey;
import io.github.okeimind.shared.MutableClock;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Duplo em memória do keystore e do KMS por trás do {@link KeyService} real, com chaves geradas por
 * código. {@link #knownKey} grava uma chave de signatário escolhida pelo teste, para conferir o
 * formato e o HMAC por fora dos serviços, com HKDF e JCE.
 */
final class CryptoFixture {

  final InMemorySignerKeyRepository repository = new InMemorySignerKeyRepository();
  final InMemoryKms kms = new InMemoryKms();
  final MutableClock clock =
      new MutableClock(Instant.parse("2026-12-12T10:00:00.250Z"), ZoneOffset.UTC);
  final KeyService keys = new KeyService(repository, kms, clock);

  /** Subchaves que os serviços derivaram, na ordem, guardadas pela referência do array. */
  final List<byte[]> derived = Collections.synchronizedList(new ArrayList<>());

  SubkeyLease lease() {
    return new SubkeyLease(keys, (purpose, subkey) -> derived.add(subkey));
  }

  TrailHmac hmac() {
    return new TrailHmac(lease(), TrailHmac.CONSTANT_TIME);
  }

  FieldCrypto field() {
    return new FieldCrypto(lease(), FieldCrypto.DEFAULT_MAX_BYTES);
  }

  ImageCrypto image() {
    return new ImageCrypto(lease(), ImageCrypto.DEFAULT_MAX_BYTES);
  }

  UUID newKey(UUID account, KeyEnvironment environment) {
    return keys.create(account, environment);
  }

  /** Grava a chave dada como a de um signatário novo, embrulhada com a KEK de dados ativa. */
  UUID knownKey(byte[] signerKey, UUID account, KeyEnvironment environment) {
    keys.create(UUID.randomUUID(), environment);
    byte[] kek =
        kms.unwrapDataKey(
            repository.dataKey(1).orElseThrow().wrapped(), KeyWrapping.dataKeyContext(1));
    UUID keyRef = UUID.randomUUID();
    byte[] wrapped =
        Aead.encrypt(
            Aead.key(kek), signerKey, KeyWrapping.signerKeyAad(keyRef, account, environment));
    repository.insertSignerKey(
        new StoredSignerKey(keyRef, account, environment, wrapped, 1), clock.instant());
    Arrays.fill(kek, (byte) 0);
    return keyRef;
  }

  /** Apaga a linha e tira a chave do cache, como depois da destruição. */
  void destroy(UUID keyRef) {
    repository.delete(keyRef);
    keys.retire(keyRef);
  }

  static byte[] random(int length) {
    return TestMasterKeys.randomBytes(length);
  }

  static byte[] subkey(byte[] signerKey, String label) {
    return Hkdf.subkey(signerKey, label);
  }

  static byte[] hmacByHand(byte[] key, String value) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Abre o formato v1 por fora do serviço: nonce dos bytes 1 a 12, GCM com a AAD dada. */
  static byte[] openByHand(byte[] key, byte[] aad, byte[] sealed) throws GeneralSecurityException {
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(
        Cipher.DECRYPT_MODE,
        new SecretKeySpec(key, "AES"),
        new GCMParameterSpec(128, Arrays.copyOfRange(sealed, 1, 13)));
    cipher.updateAAD(aad);
    return cipher.doFinal(sealed, 13, sealed.length - 13);
  }

  static boolean allZero(byte[] bytes) {
    for (byte b : bytes) {
      if (b != 0) {
        return false;
      }
    }
    return true;
  }

  static int indexOf(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i <= haystack.length - needle.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }
}
