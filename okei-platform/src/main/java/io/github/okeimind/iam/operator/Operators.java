package io.github.okeimind.iam.operator;

import io.github.okeimind.iam.internal.OperatorRepository;
import io.github.okeimind.iam.operator.OperatorRegistryException.Reason;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Cadastro dos operadores. Cada método roda numa transação própria, sem contexto de tenant, porque
 * {@code operator} não pertence a organização nenhuma, e não grava evento de trilha: quem criou e
 * quem mudou o estado ficam na própria linha.
 *
 * <p>O cadastro e a inativação tomam a trava consultiva do cadastro, de transação, antes de
 * qualquer outra leitura. A trava não espera ({@code pg_try_advisory_xact_lock}, a única variante
 * aceita no código de produção): a execução que não a consegue é recusada com {@link
 * Reason#REGISTRY_BUSY}. Com ela, duas execuções de {@code --bootstrap} ao mesmo tempo criam um
 * operador só, e duas inativações cruzadas não deixam o cadastro sem operador ativo.
 */
public final class Operators {

  /** Maior nome de exibição aceito. */
  public static final int MAX_NAME_LENGTH = 200;

  private final OperatorRepository operators;
  private final OperatorIdentity identity;
  private final TransactionTemplate transactions;
  private final Clock clock;

  public Operators(
      OperatorRepository operators,
      OperatorIdentity identity,
      PlatformTransactionManager transactions,
      Clock clock) {
    this.operators = Objects.requireNonNull(operators, "operators");
    this.identity = Objects.requireNonNull(identity, "identity");
    this.transactions = new TransactionTemplate(Objects.requireNonNull(transactions));
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Se o nome de exibição é aceito: de 1 a 200 caracteres, sem ser só espaço. */
  public static boolean validName(@Nullable String name) {
    return name != null
        && !name.isBlank()
        && name.codePointCount(0, name.length()) <= MAX_NAME_LENGTH;
  }

  /**
   * Cria o primeiro operador, sem {@code created_by}. Aceito só com a tabela vazia, conferida sob a
   * trava consultiva na mesma transação.
   *
   * @param id id do operador novo, um UUIDv7 gerado por quem chama
   * @throws OperatorRegistryException com {@link Reason#BOOTSTRAP_REFUSED} se já existe operador
   */
  public UUID bootstrap(UUID id, String displayName) {
    Objects.requireNonNull(id, "id");
    requireName(displayName);
    return transactions.execute(status -> {
      lockRegistry();
      if (!operators.isEmpty()) {
        throw new OperatorRegistryException(Reason.BOOTSTRAP_REFUSED);
      }
      return insert(id, displayName, null);
    });
  }

  /**
   * Cadastra um operador, com {@code created_by} igual ao operador que age.
   *
   * @param id id do operador novo, um UUIDv7 gerado por quem chama
   * @throws OperatorRefusedException se o operador que age não é aceito
   */
  public UUID register(UUID id, String displayName, @Nullable String operatorArgument) {
    Objects.requireNonNull(id, "id");
    requireName(displayName);
    return transactions.execute(status -> {
      lockRegistry();
      UUID actor = identity.check(operatorArgument);
      return insert(id, displayName, actor);
    });
  }

  /**
   * Inativa o operador e grava {@code status_changed_at} e {@code status_changed_by}. Recusa
   * inativar o último operador ativo.
   *
   * @throws OperatorRefusedException se o operador que age não é aceito
   * @throws OperatorRegistryException se o alvo não existe, já está inativo ou é o último ativo
   */
  public void deactivate(UUID target, @Nullable String operatorArgument) {
    Objects.requireNonNull(target, "target");
    transactions.executeWithoutResult(status -> {
      lockRegistry();
      UUID actor = identity.check(operatorArgument);
      String state =
          operators
              .lockStatusForUpdate(target)
              .orElseThrow(() -> new OperatorRegistryException(Reason.TARGET_NOT_FOUND));
      if (!"active".equals(state)) {
        throw new OperatorRegistryException(Reason.TARGET_NOT_ACTIVE);
      }
      if (operators.countActive() <= 1) {
        throw new OperatorRegistryException(Reason.LAST_ACTIVE_OPERATOR);
      }
      if (operators.deactivate(target, clock.instant(), actor) != 1) {
        throw new OperatorRegistryException(Reason.TARGET_NOT_ACTIVE);
      }
    });
  }

  private void lockRegistry() {
    if (!operators.tryLockRegistry()) {
      throw new OperatorRegistryException(Reason.REGISTRY_BUSY);
    }
  }

  private UUID insert(UUID id, String displayName, @Nullable UUID createdBy) {
    Instant now = clock.instant();
    operators.insert(id, displayName, now, createdBy);
    return id;
  }

  private static void requireName(@Nullable String name) {
    if (!validName(name)) {
      throw new OperatorRegistryException(Reason.INVALID_NAME);
    }
  }
}
