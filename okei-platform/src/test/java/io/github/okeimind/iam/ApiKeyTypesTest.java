package io.github.okeimind.iam;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.iam.internal.SecureApiKeyGenerator;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * O texto de todo tipo que carrega chave, segredo ou hash fica sem o conteúdo, por qualquer caminho
 * que chega ao {@code toString()}: chamada direta, concatenação e formatação.
 */
class ApiKeyTypesTest {

  private final GeneratedApiKey generated = new SecureApiKeyGenerator().generate("production");

  /** Pedaços que não podem aparecer no texto: chave, segredo, key_id e hash em hex e base64. */
  private List<String> sensitiveValues() {
    String key = generated.key().reveal();
    String secret = key.substring(key.indexOf('.') + 1);
    byte[] hash = generated.secretHash().bytes();
    return List.of(
        key,
        secret,
        secret.substring(0, 12),
        generated.keyId(),
        generated.keyId().substring(0, 12),
        HexFormat.of().formatHex(hash).substring(0, 16),
        Base64.getEncoder().encodeToString(hash).substring(0, 12),
        Base64.getUrlEncoder().withoutPadding().encodeToString(hash).substring(0, 12));
  }

  private void assertRedacted(Object value) {
    for (String text :
        List.of(value.toString(), "" + value, String.format("%s", value), String.valueOf(value))) {
      for (String sensitive : sensitiveValues()) {
        assertThat(text).doesNotContain(sensitive);
      }
    }
  }

  @Test
  void apiKeyTextLeavesTheKeyOut() {
    assertRedacted(generated.key());
    assertThat(generated.key()).hasToString("ApiKey[redacted]");
  }

  @Test
  void secretHashTextLeavesTheHashOut() {
    assertRedacted(generated.secretHash());
    assertThat(generated.secretHash()).hasToString("SecretHash[redacted]");
  }

  @Test
  void generatedKeyTextShowsOnlyTheEnvironment() {
    assertRedacted(generated);
    assertThat(generated).hasToString("GeneratedApiKey[environment=production, key=redacted]");
  }

  @Test
  void secretHashKeepsACopyOfExactly32Bytes() {
    byte[] bytes = new byte[32];
    SecretHash hash = SecretHash.of(bytes);
    bytes[0] = 1;
    hash.bytes()[1] = 1;

    assertThat(hash.bytes()).containsOnly(0);
    assertThatThrownBy(() -> SecretHash.of(new byte[31]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> SecretHash.of(new byte[33]))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void apiKeyIsNeverEmpty() {
    assertThatThrownBy(() -> ApiKey.of("")).isInstanceOf(IllegalArgumentException.class);
  }
}
