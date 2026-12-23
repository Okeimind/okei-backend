package io.github.okeimind.webhooks;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Canários gerados por código a cada execução: nome, e-mail, telefone, CPF, link de assinatura,
 * token, hash de token, chave de API e OTP. Domínios {@code example.com} e {@code .test}, CPF e
 * telefone fictícios.
 */
final class OutboxCanaries {

  private static final SecureRandom RANDOM = new SecureRandom();

  private final Map<String, String> text = new LinkedHashMap<>();
  private final String hmac;

  OutboxCanaries() {
    String tag = Integer.toString(10_000 + RANDOM.nextInt(90_000));
    text.put("name", "Canario Teste" + tag);
    text.put("email", "canario" + tag + "@example.com");
    text.put("phone", "+5571" + "9" + digits(8));
    text.put("cpf", digits(11));
    String token = hex(32);
    text.put("signing_url", "https://sign.example.test/s/" + token);
    text.put("token", token);
    text.put("token hash", hex(32));
    text.put("api key", "okei_test_" + hex(24));
    text.put("otp", digits(6));
    hmac = hex(32);
  }

  /** Os canários em texto. */
  List<String> values() {
    return List.copyOf(text.values());
  }

  /** Um HMAC de 64 hexadecimais, válido para a trilha. */
  String hmac() {
    return hmac;
  }

  private static String digits(int count) {
    StringBuilder value = new StringBuilder();
    for (int i = 0; i < count; i++) {
      value.append(RANDOM.nextInt(10));
    }
    return value.toString();
  }

  private static String hex(int bytes) {
    byte[] value = new byte[bytes];
    RANDOM.nextBytes(value);
    return HexFormat.of().formatHex(value);
  }
}
