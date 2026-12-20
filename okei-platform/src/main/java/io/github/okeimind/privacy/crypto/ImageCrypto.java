package io.github.okeimind.privacy.crypto;

import io.github.okeimind.privacy.KeyService;
import java.util.Objects;

/**
 * Cifra das imagens de evidência antes do upload: AES-256-GCM com a subchave {@code image-enc-v1}
 * do signatário, formato v1 e AAD v1 com uso de imagem ({@link ImageBinding}).
 *
 * <p>Recebe e devolve {@code byte[]}: o arquivo inteiro fica em memória. Imagem vazia ou com mais
 * de {@link #maxBytes()} bytes é recusada antes de buscar a chave e de alocar o buffer de saída; o
 * limite protege a memória. O SHA-256 do arquivo em claro, que a trilha guarda, é de quem chama.
 */
public final class ImageCrypto {

  /** Limite padrão da imagem em claro: 20 MiB. */
  public static final int DEFAULT_MAX_BYTES = 20 * 1024 * 1024;

  private final SubkeyLease subkeys;
  private final int maxBytes;

  public ImageCrypto(KeyService keys, int maxBytes) {
    this(new SubkeyLease(keys, SubkeyLease.Observer.NONE), maxBytes);
  }

  ImageCrypto(SubkeyLease subkeys, int maxBytes) {
    if (maxBytes < 1 || maxBytes > Integer.MAX_VALUE - CiphertextV1.OVERHEAD) {
      throw new IllegalArgumentException("image limit out of range");
    }
    this.subkeys = subkeys;
    this.maxBytes = maxBytes;
  }

  public int maxBytes() {
    return maxBytes;
  }

  /**
   * Cifra a imagem no vínculo dado.
   *
   * @throws CryptoInputRejectedException vazia ou acima do limite
   * @throws SignerKeyUnavailableException se a chave foi destruída ou não desembrulha
   */
  public byte[] encrypt(ImageBinding binding, byte[] image) {
    Objects.requireNonNull(binding, "binding");
    Objects.requireNonNull(image, "image");
    if (image.length == 0) {
      throw new CryptoInputRejectedException(CryptoInputRejectedException.Reason.EMPTY);
    }
    if (image.length > maxBytes) {
      throw new CryptoInputRejectedException(CryptoInputRejectedException.Reason.TOO_LARGE);
    }
    byte[] aad = binding.aad();
    return subkeys.use(
        binding.keyRef(), Purpose.IMAGE, subkey -> CiphertextV1.seal(subkey, aad, image));
  }

  /**
   * Decifra a imagem no vínculo dado.
   *
   * @throws CiphertextAuthenticationException se não abre com esse vínculo e essa chave
   * @throws CiphertextFormatException se a versão não é {@code 0x01}
   * @throws SignerKeyUnavailableException se a chave foi destruída ou não desembrulha
   */
  public byte[] decrypt(ImageBinding binding, byte[] ciphertext) {
    Objects.requireNonNull(binding, "binding");
    Objects.requireNonNull(ciphertext, "ciphertext");
    CiphertextV1.checkStructure(ciphertext);
    byte[] aad = binding.aad();
    return subkeys.use(
        binding.keyRef(), Purpose.IMAGE, subkey -> CiphertextV1.open(subkey, aad, ciphertext));
  }
}
