package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.SecretHash;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Analisa o cabeçalho {@code Authorization} sem consultar o banco.
 *
 * <p>Aceita só um cabeçalho, com o esquema {@code Bearer} (sem distinção de maiúsculas), um espaço
 * e a chave no formato do gerador: {@code ak_live_} ou {@code ak_test_}, 32 caracteres hexadecimais
 * minúsculos, um ponto e 43 caracteres base64url. O tamanho é conferido antes da expressão regular.
 * Qualquer outra coisa (cabeçalho ausente ou repetido, outro esquema, ponto a mais ou a menos,
 * parte vazia, prefixo desconhecido, caractere fora do alfabeto, espaço, quebra de linha, várias
 * credenciais) é recusada com resultado vazio, sem motivo.
 *
 * <p>O segredo não vira objeto de texto: o hash é calculado direto sobre os bytes do cabeçalho, na
 * posição do segredo. A classe não compara texto; quem compara o hash é o {@link SecretComparator}.
 */
final class ApiKeyParser {

  static final String SCHEME = "Bearer ";

  /** Tamanho da chave do gerador: prefixo de 8, {@code key_id} de 32, ponto e segredo de 43. */
  static final int KEY_LENGTH = 84;

  static final int HEADER_LENGTH = SCHEME.length() + KEY_LENGTH;

  private static final Pattern HEADER =
      Pattern.compile("(?i:Bearer) ak_(?:(live)|test)_([0-9a-f]{32})\\.([A-Za-z0-9_-]{43})");

  private static final int LIVE = 1;
  private static final int KEY_ID = 2;
  private static final int SECRET = 3;

  private ApiKeyParser() {}

  /**
   * Chave analisada, ou vazio quando o cabeçalho não traz exatamente uma chave válida.
   *
   * @param authorizationValues todos os valores do cabeçalho {@code Authorization} da requisição
   */
  static Optional<PresentedKey> parse(List<@Nullable String> authorizationValues) {
    if (authorizationValues.size() != 1) {
      return Optional.empty();
    }
    String header = authorizationValues.get(0);
    if (header == null || header.length() != HEADER_LENGTH) {
      return Optional.empty();
    }
    Matcher matcher = HEADER.matcher(header);
    if (!matcher.matches()) {
      return Optional.empty();
    }
    String environment = matcher.start(LIVE) >= 0 ? "production" : "sandbox";
    byte[] ascii = header.getBytes(StandardCharsets.US_ASCII);
    SecretHash hash =
        SecretHash.of(
            sha256(ascii, matcher.start(SECRET), matcher.end(SECRET) - matcher.start(SECRET)));
    return Optional.of(new PresentedKey(environment, matcher.group(KEY_ID), hash));
  }

  private static byte[] sha256(byte[] input, int offset, int length) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(input, offset, length);
      return digest.digest();
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("SHA-256 is not available", error);
    } finally {
      Arrays.fill(input, (byte) 0);
    }
  }
}
