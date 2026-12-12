package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.SecretHash;
import java.security.MessageDigest;
import java.security.SecureRandom;
import org.jspecify.annotations.Nullable;

/**
 * Único comparador do segredo da chave de API. Compara o SHA-256 do segredo apresentado com o do
 * banco por {@link MessageDigest#isEqual}, que leva o mesmo tempo qualquer que seja a posição da
 * primeira diferença.
 *
 * <p>Quando o {@code key_id} não existe (ou a credencial foi revogada), a comparação roda do mesmo
 * jeito, contra um resumo fixo sorteado na criação do comparador, e o resultado é sempre falso. A
 * regra do {@code ArchitectureTest} recusa outra comparação de bytes ou de texto do segredo no
 * {@code iam}.
 */
final class SecretComparator {

  private final byte[] placeholder;

  SecretComparator() {
    this(new SecureRandom());
  }

  SecretComparator(SecureRandom random) {
    placeholder = new byte[SecretHash.LENGTH];
    random.nextBytes(placeholder);
  }

  /**
   * Diz se o hash apresentado é igual ao gravado. Faz sempre uma comparação, também sem hash
   * gravado.
   *
   * @param stored o hash do banco, ou nulo quando a credencial não foi encontrada
   */
  boolean matches(SecretHash presented, @Nullable SecretHash stored) {
    byte[] expected = stored == null ? placeholder : stored.bytes();
    boolean equal = MessageDigest.isEqual(presented.bytes(), expected);
    return equal & stored != null;
  }
}
