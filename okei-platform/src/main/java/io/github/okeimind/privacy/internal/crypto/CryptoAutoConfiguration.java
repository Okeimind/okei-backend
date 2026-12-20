package io.github.okeimind.privacy.internal.crypto;

import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.crypto.FieldCrypto;
import io.github.okeimind.privacy.crypto.ImageCrypto;
import io.github.okeimind.privacy.crypto.TrailHmac;
import io.github.okeimind.privacy.internal.keys.KeysAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.util.unit.DataSize;

/**
 * {@link TrailHmac}, {@link FieldCrypto} e {@link ImageCrypto}, só nos perfis {@code api}, {@code
 * worker} e {@code seal}, sobre o {@link KeyService}. No {@code validator} não há bean.
 *
 * <p>Limites do valor em claro: {@code okei.crypto.field.max-size} (padrão 64 KiB) e {@code
 * okei.crypto.image.max-size} (padrão 20 MiB), em {@link DataSize}.
 */
@AutoConfiguration(after = KeysAutoConfiguration.class)
@Profile({"api", "worker", "seal"})
public class CryptoAutoConfiguration {

  static final String FIELD_MAX_SIZE = "okei.crypto.field.max-size";
  static final String IMAGE_MAX_SIZE = "okei.crypto.image.max-size";

  /** Teto dos dois limites: 1 GiB, inclusive. */
  static final long MAX_LIMIT_BYTES = 1L << 30;

  @Bean
  TrailHmac trailHmac(KeyService keys) {
    return new TrailHmac(keys);
  }

  @Bean
  FieldCrypto fieldCrypto(KeyService keys, Environment environment) {
    return new FieldCrypto(
        keys, bytes(environment, FIELD_MAX_SIZE, DataSize.ofBytes(FieldCrypto.DEFAULT_MAX_BYTES)));
  }

  @Bean
  ImageCrypto imageCrypto(KeyService keys, Environment environment) {
    return new ImageCrypto(
        keys, bytes(environment, IMAGE_MAX_SIZE, DataSize.ofBytes(ImageCrypto.DEFAULT_MAX_BYTES)));
  }

  private static int bytes(Environment environment, String name, DataSize fallback) {
    DataSize size = environment.getProperty(name, DataSize.class, fallback);
    long bytes = size.toBytes();
    if (bytes < 1 || bytes > MAX_LIMIT_BYTES) {
      throw new IllegalStateException(name + " must be between 1 byte and 1 GiB");
    }
    return (int) bytes;
  }
}
