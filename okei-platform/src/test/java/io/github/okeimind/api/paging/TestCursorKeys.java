package io.github.okeimind.api.paging;

import io.github.okeimind.api.HmacKeys;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Chave do HMAC do cursor para os testes, gerada por código a cada chamada: 32 bytes aleatórios em
 * base64url, 43 caracteres. Nenhum fonte nem recurso traz uma chave literal.
 */
public final class TestCursorKeys {

  private static final SecureRandom RANDOM = new SecureRandom();

  private TestCursorKeys() {}

  /** Texto de uma chave nova, para a propriedade {@link HmacKeys#CURSOR_KEY}. */
  public static String generated() {
    byte[] bytes = new byte[HmacKeys.MIN_BYTES];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** A propriedade com uma chave nova, no formato {@code nome=valor}. */
  public static String property() {
    return HmacKeys.CURSOR_KEY + "=" + generated();
  }

  /** Os bytes que a aplicação usa para o texto da chave. */
  static byte[] bytesOf(String key) {
    return key.getBytes(StandardCharsets.UTF_8);
  }
}
