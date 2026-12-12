package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.iam.GeneratedApiKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** O analisador aceita só uma chave bem formada, no esquema {@code Bearer}, sem banco. */
class ApiKeyParserTest {

  private static final SecureApiKeyGenerator KEYS = new SecureApiKeyGenerator();

  private static final GeneratedApiKey LIVE = KEYS.generate("production");
  private static final GeneratedApiKey TEST = KEYS.generate("sandbox");

  @Test
  void productionKeyGivesTheEnvironmentTheKeyIdAndTheHashOfTheSecret() throws Exception {
    PresentedKey parsed =
        ApiKeyParser.parse(List.of("Bearer " + LIVE.key().reveal())).orElseThrow();

    assertThat(parsed.environment()).isEqualTo("production");
    assertThat(parsed.keyId()).isEqualTo(LIVE.keyId());
    assertThat(MessageDigest.isEqual(parsed.secretHash().bytes(), LIVE.secretHash().bytes()))
        .isTrue();
  }

  @Test
  void sandboxKeyGivesTheSandboxEnvironment() {
    PresentedKey parsed =
        ApiKeyParser.parse(List.of("Bearer " + TEST.key().reveal())).orElseThrow();

    assertThat(parsed.environment()).isEqualTo("sandbox");
    assertThat(parsed.keyId()).isEqualTo(TEST.keyId());
  }

  @Test
  void schemeIsCaseInsensitive() {
    assertThat(ApiKeyParser.parse(List.of("bearer " + LIVE.key().reveal()))).isPresent();
    assertThat(ApiKeyParser.parse(List.of("BEARER " + LIVE.key().reveal()))).isPresent();
  }

  @Test
  void hashIsTheSha256OfTheSecretText() throws Exception {
    String key = LIVE.key().reveal();
    byte[] expected =
        MessageDigest.getInstance("SHA-256")
            .digest(key.substring(key.indexOf('.') + 1).getBytes(StandardCharsets.US_ASCII));

    PresentedKey parsed = ApiKeyParser.parse(List.of("Bearer " + key)).orElseThrow();

    assertThat(Arrays.equals(parsed.secretHash().bytes(), expected)).isTrue();
  }

  static Stream<List<String>> malformedHeaders() {
    String key = LIVE.key().reveal();
    String keyId = LIVE.keyId();
    String secret = key.substring(key.indexOf('.') + 1);
    List<List<String>> headers = new ArrayList<>();
    headers.add(List.of());
    headers.add(List.of(""));
    headers.add(List.of("Bearer"));
    headers.add(List.of("Bearer "));
    headers.add(List.of(key));
    headers.add(List.of("Basic " + key));
    headers.add(List.of("Token " + key));
    headers.add(List.of("Bearer  " + key));
    headers.add(List.of("Bearer " + key + " "));
    headers.add(List.of(" Bearer " + key));
    headers.add(List.of("Bearer\t" + key));
    headers.add(List.of("Bearer " + key + "\n"));
    headers.add(List.of("Bearer " + key.substring(0, 40) + "\n" + key.substring(41)));
    headers.add(List.of("Bearer " + key + "x"));
    headers.add(List.of("Bearer " + key.substring(0, key.length() - 1)));
    headers.add(List.of("Bearer " + key + "." + secret));
    headers.add(List.of("Bearer ak_live_" + keyId + secret));
    headers.add(List.of("Bearer ak_live_" + keyId + "."));
    headers.add(List.of("Bearer ak_live_." + secret));
    headers.add(List.of("Bearer ak_prod_" + keyId + "." + secret));
    headers.add(List.of("Bearer AK_LIVE_" + keyId + "." + secret));
    headers.add(List.of("Bearer ak_live_" + keyId.toUpperCase() + "." + secret));
    headers.add(List.of("Bearer ak_live_" + keyId.substring(1) + "g." + secret));
    headers.add(List.of("Bearer ak_live_" + keyId + "." + secret.substring(1) + "="));
    headers.add(List.of("Bearer ak_live_" + keyId + "." + secret.substring(1) + "+"));
    headers.add(List.of("Bearer ak_live_" + keyId + "." + secret.substring(1) + "/"));
    headers.add(List.of("Bearer ak_live_" + keyId + "." + secret.substring(1) + " "));
    headers.add(List.of("Bearer ak_live_" + keyId + "." + secret.substring(1) + "é"));
    headers.add(List.of("Bearer " + key + ", Bearer " + key));
    headers.add(List.of("Bearer " + key + "," + key));
    headers.add(List.of("Bearer " + key, "Bearer " + key));
    headers.add(List.of("Bearer " + key, "Bearer " + TEST.key().reveal()));
    headers.add(List.of("Bearer " + key + "a".repeat(10_000)));
    return headers.stream();
  }

  @ParameterizedTest
  @MethodSource("malformedHeaders")
  void malformedHeaderIsRefusedWithoutAReason(List<String> header) {
    assertThat(ApiKeyParser.parse(header)).isEmpty();
  }

  @Test
  void presentedKeyTextLeavesTheKeyIdAndTheHashOut() {
    PresentedKey parsed =
        ApiKeyParser.parse(List.of("Bearer " + LIVE.key().reveal())).orElseThrow();

    assertThat(parsed).hasToString("PresentedKey[redacted]");
    assertThat("" + parsed).doesNotContain(LIVE.keyId());
  }
}
