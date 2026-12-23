package io.github.okeimind.iam.operator;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.iam.internal.OperatorRepository;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Único mecanismo de identidade das ferramentas internas. Recebe o argumento {@code --operator},
 * confere na transação da ação que o operador existe e está ativo e roda o trabalho com o ator
 * {@code operator} declarado no {@link ActorContext}. O ator vale só durante o trabalho e some com
 * ele, com sucesso ou com exceção.
 *
 * <p>A conferência lê a linha com {@code FOR SHARE}: enquanto a ação roda, ninguém inativa o
 * operador. Não há cache: cada execução lê o estado de novo, e o operador inativado deixa de valer
 * na execução seguinte.
 *
 * <p>Argumento ausente, malformado, de operador inexistente ou inativo é recusado da mesma forma,
 * com {@link OperatorRefusedException}. O argumento malformado é recusado antes de qualquer SQL.
 *
 * <p>O operador é identificado, não autenticado: quem tem a credencial do banco da ferramenta pode
 * declarar outro operador ativo. O controle é a custódia dessa credencial.
 */
public final class OperatorIdentity {

  private final OperatorRepository operators;

  public OperatorIdentity(OperatorRepository operators) {
    this.operators = Objects.requireNonNull(operators, "operators");
  }

  /**
   * Confere o operador e roda o trabalho com ele como ator.
   *
   * @throws OperatorRefusedException se o argumento não identifica um operador ativo
   * @throws IllegalStateException sem transação ativa
   */
  public <T extends @Nullable Object> T call(@Nullable String operatorArgument, Supplier<T> work) {
    Objects.requireNonNull(work, "work");
    UUID operator = check(operatorArgument);
    return ActorContext.call(AuditActor.operator(operator), work);
  }

  /** Roda o trabalho com o operador como ator, como {@link #call}. */
  public void run(@Nullable String operatorArgument, Runnable work) {
    Objects.requireNonNull(work, "work");
    call(
        operatorArgument,
        () -> {
          work.run();
          return null;
        });
  }

  /**
   * Confere o operador na transação corrente e devolve o id dele, sem declarar o ator. É o que o
   * cadastro de operadores usa, porque ele não grava evento de trilha.
   */
  public UUID check(@Nullable String operatorArgument) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("the operator identity is checked inside the transaction");
    }
    UUID operator = parse(operatorArgument).orElseThrow(OperatorRefusedException::new);
    if (!operators.lockStatus(operator).filter("active"::equals).isPresent()) {
      throw new OperatorRefusedException();
    }
    return operator;
  }

  /** UUID na forma canônica de 36 caracteres, sem distinguir maiúsculas. */
  static Optional<UUID> parse(@Nullable String argument) {
    if (argument == null || argument.length() != 36) {
      return Optional.empty();
    }
    try {
      UUID parsed = UUID.fromString(argument);
      return parsed.toString().equalsIgnoreCase(argument) ? Optional.of(parsed) : Optional.empty();
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }
}
