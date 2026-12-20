package io.github.okeimind.privacy.crypto;

import io.github.okeimind.privacy.KeyService;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Cifra de campo do banco principal: AES-256-GCM com a subchave {@code field-enc-v1} do signatário,
 * formato v1 e AAD v1 com uso de campo ({@link FieldBinding}). A cifra não é determinística e não
 * serve a busca por igualdade.
 *
 * <p>Valor com mais de {@link #maxBytes()} bytes em UTF-8 é recusado antes de cifrar, sem buscar a
 * chave. O limite vale só para cifrar: um limite menor depois não impede ler o que já foi gravado.
 */
public final class FieldCrypto {

  /** Limite padrão do valor em claro: 64 KiB. */
  public static final int DEFAULT_MAX_BYTES = 64 * 1024;

  private final SubkeyLease subkeys;
  private final int maxBytes;

  public FieldCrypto(KeyService keys, int maxBytes) {
    this(new SubkeyLease(keys, SubkeyLease.Observer.NONE), maxBytes);
  }

  FieldCrypto(SubkeyLease subkeys, int maxBytes) {
    if (maxBytes < 1 || maxBytes > Integer.MAX_VALUE - CiphertextV1.OVERHEAD) {
      throw new IllegalArgumentException("field limit out of range");
    }
    this.subkeys = subkeys;
    this.maxBytes = maxBytes;
  }

  public int maxBytes() {
    return maxBytes;
  }

  /**
   * Cifra o valor no vínculo dado.
   *
   * @throws CryptoInputRejectedException acima do limite ou com surrogate sem par
   * @throws SignerKeyUnavailableException se a chave foi destruída ou não desembrulha
   */
  public byte[] encrypt(FieldBinding binding, String value) {
    Objects.requireNonNull(binding, "binding");
    Objects.requireNonNull(value, "value");
    if (value.length() > maxBytes) {
      throw new CryptoInputRejectedException(CryptoInputRejectedException.Reason.TOO_LARGE);
    }
    byte[] plaintext = utf8(value);
    try {
      if (plaintext.length > maxBytes) {
        throw new CryptoInputRejectedException(CryptoInputRejectedException.Reason.TOO_LARGE);
      }
      byte[] aad = binding.aad();
      return subkeys.use(
          binding.keyRef(), Purpose.FIELD, subkey -> CiphertextV1.seal(subkey, aad, plaintext));
    } finally {
      Arrays.fill(plaintext, (byte) 0);
    }
  }

  /**
   * Decifra o texto cifrado no vínculo dado e devolve exatamente o texto de entrada.
   *
   * @throws CiphertextAuthenticationException se não abre com esse vínculo e essa chave
   * @throws CiphertextFormatException se a versão não é {@code 0x01}
   * @throws SignerKeyUnavailableException se a chave foi destruída ou não desembrulha
   */
  public String decrypt(FieldBinding binding, byte[] ciphertext) {
    Objects.requireNonNull(binding, "binding");
    Objects.requireNonNull(ciphertext, "ciphertext");
    CiphertextV1.checkStructure(ciphertext);
    byte[] aad = binding.aad();
    byte[] plaintext =
        subkeys.use(
            binding.keyRef(), Purpose.FIELD, subkey -> CiphertextV1.open(subkey, aad, ciphertext));
    try {
      return new String(plaintext, StandardCharsets.UTF_8);
    } finally {
      Arrays.fill(plaintext, (byte) 0);
    }
  }

  private static byte[] utf8(String value) {
    try {
      ByteBuffer encoded =
          StandardCharsets.UTF_8
              .newEncoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .encode(CharBuffer.wrap(value));
      byte[] bytes = new byte[encoded.remaining()];
      encoded.get(bytes);
      if (encoded.hasArray()) {
        Arrays.fill(encoded.array(), (byte) 0);
      }
      return bytes;
    } catch (CharacterCodingException e) {
      throw new CryptoInputRejectedException(CryptoInputRejectedException.Reason.INVALID_TEXT);
    }
  }
}
