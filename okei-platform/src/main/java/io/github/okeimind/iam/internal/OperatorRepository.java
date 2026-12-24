package io.github.okeimind.iam.internal;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Acesso à tabela {@code operator}, que não tem tenant nem RLS. Todo método roda na transação de
 * quem chama.
 */
public interface OperatorRepository {

  /** Estado do operador ({@code active} ou {@code inactive}), com trava compartilhada da linha. */
  Optional<String> lockStatus(UUID id);

  /** Estado do operador, com trava exclusiva da linha, para mudá-lo. */
  Optional<String> lockStatusForUpdate(UUID id);

  /**
   * Tenta a trava consultiva do cadastro, de transação e sem esperar; devolve se conseguiu. A trava
   * cai no fim da transação.
   */
  boolean tryLockRegistry();

  /** Se a tabela não tem nenhum operador, ativo ou inativo. */
  boolean isEmpty();

  /** Quantos operadores estão ativos. */
  long countActive();

  /** Grava um operador ativo; {@code createdBy} é nulo só no primeiro. */
  void insert(UUID id, String displayName, Instant createdAt, @Nullable UUID createdBy);

  /** Inativa o operador ativo e grava quem mudou e quando; devolve as linhas mudadas. */
  int deactivate(UUID id, Instant changedAt, UUID changedBy);
}
