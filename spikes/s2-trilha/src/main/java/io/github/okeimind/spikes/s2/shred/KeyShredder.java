package io.github.okeimind.spikes.s2.shred;

import io.github.okeimind.spikes.s2.keystore.Keystore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Destruição da chave de um signatário, em três passos, nesta ordem:
 *
 * <ol>
 *   <li>objeto de lápide no WORM;
 *   <li>{@code signer_key_tombstone} no banco principal;
 *   <li>no keystore, numa transação: apaga a linha de {@code signer_key} e grava em {@code
 *       tombstone_log}.
 * </ol>
 *
 * <p>Os três lugares estão em sistemas diferentes e não cabem numa transação. Com as lápides antes
 * da destruição, uma queda entre os passos deixa no máximo lápide com a chave ainda no keystore,
 * que a verificação de invariante aponta e que repetir a destruição ou aplicar a união das lápides
 * resolve. Nunca fica chave destruída sem o objeto no WORM, a fonte que sobrevive a uma restauração
 * combinada dos dois bancos. O WORM vem antes do banco principal porque é a única das três fontes
 * que nenhuma restauração desfaz.
 *
 * <p>Cada passo é idempotente: repetir a destruição de uma chave já destruída, inteira ou pela
 * metade, completa o que falta e mantém a primeira lápide de cada fonte.
 */
public final class KeyShredder {

  /** Ponto logo depois de cada passo, para os testes de queda. */
  public enum Step {
    WORM_TOMBSTONE_WRITTEN,
    MAIN_TOMBSTONE_WRITTEN,
    KEYSTORE_BEFORE_COMMIT,
    KEYSTORE_COMMITTED
  }

  /** Chamado depois de cada passo. Os testes lançam uma exceção aqui para simular a queda. */
  @FunctionalInterface
  public interface StepListener {
    StepListener NONE = step -> {};

    void after(Step step);
  }

  private final Clock clock;
  private final WormTombstones worm;
  private final ConnectionSource main;
  private final ConnectionSource keystore;
  private final Keystore keys;
  private final StepListener listener;

  public KeyShredder(
      Clock clock,
      WormTombstones worm,
      ConnectionSource main,
      ConnectionSource keystore,
      Keystore keys,
      StepListener listener) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.worm = Objects.requireNonNull(worm, "worm");
    this.main = Objects.requireNonNull(main, "main");
    this.keystore = Objects.requireNonNull(keystore, "keystore");
    this.keys = Objects.requireNonNull(keys, "keys");
    this.listener = Objects.requireNonNull(listener, "listener");
  }

  /** Destrói a chave agora, com o instante do relógio injetado. */
  public Tombstone destroy(UUID keyRef, Tombstone.Reason reason) throws SQLException {
    Tombstone tombstone = new Tombstone(keyRef, clock.instant(), reason);
    apply(tombstone);
    return tombstone;
  }

  /** Aplica uma lápide já decidida: os três passos, na ordem. */
  public void apply(Tombstone tombstone) throws SQLException {
    worm.write(tombstone);
    listener.after(Step.WORM_TOMBSTONE_WRITTEN);

    try (Connection connection = main.open()) {
      MainTombstones.insert(connection, tombstone);
    }
    listener.after(Step.MAIN_TOMBSTONE_WRITTEN);

    destroyInKeystore(tombstone);
    listener.after(Step.KEYSTORE_COMMITTED);
  }

  private void destroyInKeystore(Tombstone tombstone) throws SQLException {
    try (Connection connection = keystore.open()) {
      connection.setAutoCommit(false);
      try {
        deleteAndLog(connection, tombstone.keyRef(), tombstone.destroyedAt());
        listener.after(Step.KEYSTORE_BEFORE_COMMIT);
        connection.commit();
      } catch (SQLException | RuntimeException e) {
        connection.rollback();
        throw e;
      }
    } finally {
      keys.evict(tombstone.keyRef());
    }
  }

  /**
   * Apaga a linha da chave e grava a lápide no {@code tombstone_log}, na transação do chamador. Se
   * a lápide já existe, mantém a primeira. Devolve quantas linhas de {@code signer_key} apagou.
   */
  static int deleteAndLog(Connection keystore, UUID keyRef, Instant destroyedAt)
      throws SQLException {
    int deleted;
    try (PreparedStatement statement =
        keystore.prepareStatement("DELETE FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      deleted = statement.executeUpdate();
    }
    try (PreparedStatement statement =
        keystore.prepareStatement(
            "INSERT INTO tombstone_log (key_ref, destroyed_at) VALUES (?, ?)"
                + " ON CONFLICT (key_ref) DO NOTHING")) {
      statement.setObject(1, keyRef);
      statement.setTimestamp(2, Timestamp.from(destroyedAt));
      statement.executeUpdate();
    }
    return deleted;
  }
}
