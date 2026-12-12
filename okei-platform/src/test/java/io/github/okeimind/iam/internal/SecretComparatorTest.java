package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.iam.SecretHash;
import java.security.SecureRandom;
import org.junit.jupiter.api.Test;

/** O comparador único aceita só o hash igual, e com hash gravado ausente sempre recusa. */
class SecretComparatorTest {

  private static final SecureRandom RANDOM = new SecureRandom();

  private final SecretComparator comparator = new SecretComparator();

  @Test
  void equalHashesMatch() {
    byte[] bytes = random();

    assertThat(comparator.matches(SecretHash.of(bytes), SecretHash.of(bytes))).isTrue();
  }

  @Test
  void hashesThatDifferInAnyByteDoNotMatch() {
    byte[] stored = random();
    for (int position = 0; position < SecretHash.LENGTH; position++) {
      byte[] presented = stored.clone();
      presented[position] ^= 1;

      assertThat(comparator.matches(SecretHash.of(presented), SecretHash.of(stored)))
          .as("byte %d", position)
          .isFalse();
    }
  }

  @Test
  void missingStoredHashNeverMatches() {
    assertThat(comparator.matches(SecretHash.of(random()), null)).isFalse();
  }

  /**
   * Sem hash gravado, a comparação roda contra o resumo fixo do comparador. Nem o próprio resumo
   * fixo, apresentado como segredo, é aceito.
   */
  @Test
  void placeholderPresentedAsTheSecretStillDoesNotMatch() {
    byte[] fixed = new byte[SecretHash.LENGTH];
    SecureRandom seeded =
        new SecureRandom() {
          private static final long serialVersionUID = 1L;

          @Override
          public void nextBytes(byte[] bytes) {
            java.util.Arrays.fill(bytes, (byte) 7);
            System.arraycopy(bytes, 0, fixed, 0, fixed.length);
          }
        };
    SecretComparator withKnownPlaceholder = new SecretComparator(seeded);

    assertThat(withKnownPlaceholder.matches(SecretHash.of(fixed), null)).isFalse();
  }

  private static byte[] random() {
    byte[] bytes = new byte[SecretHash.LENGTH];
    RANDOM.nextBytes(bytes);
    return bytes;
  }
}
