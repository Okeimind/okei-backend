package io.github.okeimind.spikes.s2.shred;

import io.github.okeimind.spikes.s2.signer.SignerPii;
import java.util.List;
import java.util.OptionalInt;

/**
 * Força bruta sobre o espaço pequeno de telefones: para cada chave de HMAC que o atacante tem e
 * cada telefone do espaço, calcula o HMAC e compara com o valor gravado na trilha. Devolve o índice
 * do telefone que confere, sem imprimir nada.
 */
final class PhoneBruteForce {

  private PhoneBruteForce() {}

  static OptionalInt search(String targetHex, List<byte[]> hmacKeys) {
    for (byte[] key : hmacKeys) {
      for (int i = 0; i < ShredFixture.PHONE_SPACE; i++) {
        if (SignerPii.hmacHex(key, ShredFixture.phone(i)).equals(targetHex)) {
          return OptionalInt.of(i);
        }
      }
    }
    return OptionalInt.empty();
  }
}
