package io.github.okeimind.api.internal.ratelimit;

import java.util.Objects;

/** Resultado de uma requisição no coalescedor por chave. */
public sealed interface StoreResult {

  /**
   * O comando do grupo voltou do banco. A requisição foi a {@code position}-ésima do grupo, na
   * ordem de chegada, e passa se {@code position < batch.approved()}.
   */
  record Measured(int position, Batch batch) implements StoreResult {
    public Measured {
      Objects.requireNonNull(batch, "batch");
    }

    /** Se a requisição foi aprovada pelo balde global. */
    public boolean approved() {
      return position < batch.approved();
    }
  }

  /** O banco não decidiu a tempo, ou decidiu com erro; quem decide é o balde local. */
  record Failed(FailureClass failure) implements StoreResult {
    public Failed {
      Objects.requireNonNull(failure, "failure");
    }
  }

  /** O grupo de espera da chave já tem a capacidade do balde: 429 sem SQL. */
  record QueueFull() implements StoreResult {}

  /** A tabela não tem lugar para um balde novo da classe; a chave não consumiu nem criou linha. */
  record NoRoom() implements StoreResult {}

  /**
   * Um comando do banco para um grupo da mesma chave.
   *
   * @param requested fichas pedidas, uma por requisição do grupo
   * @param approved fichas consumidas, de 0 a {@code requested}
   * @param availableAfter fichas no balde depois do comando
   * @param nanosToNextToken espera até a próxima ficha, a partir do instante do comando; 0 quando
   *     ainda há ficha
   * @param operationNanos instante do comando, pelo relógio do balde
   */
  record Batch(
      long requested,
      long approved,
      long availableAfter,
      long nanosToNextToken,
      long operationNanos) {}

  /** Classe da consulta que não voltou com o balde global. */
  enum FailureClass {
    /** A trava da linha não veio dentro do {@code lock_timeout} (SQLSTATE 55P03). */
    CONTENDED("contended"),
    /** Erro de conexão, de tabela, de privilégio, {@code statement_timeout} ou o prazo vencido. */
    UNAVAILABLE("unavailable"),
    /** Sem vaga no executor do limitador dentro do prazo. */
    SATURATED("saturated");

    private final String label;

    FailureClass(String label) {
      this.label = label;
    }

    /** Rótulo da métrica. */
    public String label() {
      return label;
    }
  }
}
