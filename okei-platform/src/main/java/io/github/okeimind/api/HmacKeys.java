package io.github.okeimind.api;

import io.github.okeimind.shared.LocalEnvironmentGuard;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.core.env.Environment;

/**
 * Chaves de HMAC da API, lidas de propriedade: a do cursor de paginação e a do balde do limite de
 * requisições. Uma chave para cada uso, sem valor padrão e sem rotação com identificador: trocar a
 * chave invalida o que foi assinado com a anterior. Só o papel {@code api} chama esta classe,
 * porque só ele registra a {@code /v1}.
 *
 * <ul>
 *   <li>Propriedade presente: os bytes UTF-8 do texto, com pelo menos {@link #MIN_BYTES}; abaixo
 *       disso a subida é recusada.
 *   <li>Ausente ou em branco, no modo local ({@link LocalEnvironmentGuard#isLocalMode}): uma chave
 *       nova de {@link SecureRandom} a cada chamada, independente das outras.
 *   <li>Ausente ou em branco, fora do modo local: a subida é recusada, em qualquer perfil.
 * </ul>
 *
 * <p>A lista {@link #PROPERTIES} é fechada: pedir uma propriedade fora dela é erro de programação e
 * recusa a subida, para nenhuma chave escapar da comparação. Duas propriedades da lista com a mesma
 * chave também recusam a subida. Nenhuma chave desta classe vem do keystore nem do KMS, e nenhuma
 * mensagem traz o valor da propriedade.
 */
public final class HmacKeys {

  /** Tamanho mínimo da chave, em bytes. */
  public static final int MIN_BYTES = 32;

  /** Chave do HMAC do cursor de paginação. */
  public static final String CURSOR_KEY = "okei.api.paging.cursor-key";

  /** Chave do HMAC que identifica o balde do limite de requisições. */
  public static final String BUCKET_KEY = "okei.api.rate-limit.bucket-key";

  /**
   * Propriedades de chave de HMAC da API. Cada uma precisa ser diferente das outras; a chave nova
   * entra nesta lista, e o {@link #resolve} recusa a que não estiver nela.
   */
  public static final List<String> PROPERTIES = List.of(CURSOR_KEY, BUCKET_KEY);

  private HmacKeys() {}

  /**
   * A chave da propriedade, pelas regras da classe, depois de conferir que a propriedade está em
   * {@link #PROPERTIES} e que as chaves configuradas da lista são diferentes entre si.
   *
   * @throws IllegalStateException quando a subida precisa ser recusada
   */
  public static byte[] resolve(Environment environment, String property) {
    if (!PROPERTIES.contains(property)) {
      throw new IllegalStateException(
          "Refusing to start: " + property + " is not one of the HMAC key properties");
    }
    requireDistinct(environment, PROPERTIES);
    Optional<byte[]> configured = configured(environment, property);
    if (configured.isPresent()) {
      return configured.get();
    }
    if (LocalEnvironmentGuard.isLocalMode(environment)) {
      byte[] generated = new byte[MIN_BYTES];
      new SecureRandom().nextBytes(generated);
      return generated;
    }
    throw new IllegalStateException(
        "Refusing to start: "
            + property
            + " is required outside the local mode, with at least "
            + MIN_BYTES
            + " bytes");
  }

  /**
   * Recusa duas propriedades configuradas com a mesma chave. A comparação é de bytes, em tempo
   * constante, duas a duas.
   *
   * @throws IllegalStateException com os nomes das propriedades, sem os valores
   */
  static void requireDistinct(Environment environment, List<String> properties) {
    Map<String, byte[]> keys = new LinkedHashMap<>();
    for (String property : properties) {
      configured(environment, property).ifPresent(key -> keys.put(property, key));
    }
    List<String> names = List.copyOf(keys.keySet());
    for (int i = 0; i < names.size(); i++) {
      for (int j = i + 1; j < names.size(); j++) {
        if (MessageDigest.isEqual(keys.get(names.get(i)), keys.get(names.get(j)))) {
          throw new IllegalStateException(
              "Refusing to start: "
                  + names.get(i)
                  + " and "
                  + names.get(j)
                  + " must be different keys");
        }
      }
    }
  }

  /** A chave configurada; vazia quando a propriedade não existe ou está em branco. */
  private static Optional<byte[]> configured(Environment environment, String property) {
    String value = environment.getProperty(property);
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    byte[] key = value.getBytes(StandardCharsets.UTF_8);
    if (key.length < MIN_BYTES) {
      throw new IllegalStateException(
          "Refusing to start: " + property + " must have at least " + MIN_BYTES + " bytes");
    }
    return Optional.of(key);
  }
}
