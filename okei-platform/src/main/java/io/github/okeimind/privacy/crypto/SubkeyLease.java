package io.github.okeimind.privacy.crypto;

import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.KeyUnwrapException;
import io.github.okeimind.privacy.SignerKeyNotFoundException;
import io.github.okeimind.privacy.SignerSubkeys;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Function;

/**
 * Uma subchave por operação: pede as subchaves ao {@link KeyService}, fica só com a do uso, zera as
 * outras na hora e zera a do uso quando a operação termina, com sucesso ou com falha. Não existe
 * cache de subchave: o único cache é o da chave no {@code KeyService}, com os 60 s dele, e depois
 * da destruição a próxima operação já não acha a chave.
 */
final class SubkeyLease {

  /** Vê a subchave derivada antes do uso; só os testes usam, para conferir que ela é zerada. */
  @FunctionalInterface
  interface Observer {
    Observer NONE = (purpose, subkey) -> {};

    void derived(Purpose purpose, byte[] subkey);
  }

  private final KeyService keys;
  private final Observer observer;

  SubkeyLease(KeyService keys, Observer observer) {
    this.keys = keys;
    this.observer = observer;
  }

  <T> T use(UUID keyRef, Purpose purpose, Function<byte[], T> operation) {
    byte[] subkey = derive(keyRef, purpose);
    try {
      observer.derived(purpose, subkey);
      return operation.apply(subkey);
    } finally {
      Arrays.fill(subkey, (byte) 0);
    }
  }

  private byte[] derive(UUID keyRef, Purpose purpose) {
    SignerSubkeys subkeys;
    try {
      subkeys = keys.subkeys(keyRef);
    } catch (SignerKeyNotFoundException e) {
      throw new SignerKeyUnavailableException(
          SignerKeyUnavailableException.Reason.DESTROYED_OR_ABSENT);
    } catch (KeyUnwrapException e) {
      throw new SignerKeyUnavailableException(SignerKeyUnavailableException.Reason.DOES_NOT_UNWRAP);
    }
    try {
      return purpose.select(subkeys);
    } finally {
      subkeys.destroy();
    }
  }
}
