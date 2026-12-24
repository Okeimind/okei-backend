package io.github.okeimind.iam.operator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.ActorType;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.iam.internal.OperatorRepository;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Identidade de operador sem banco: a recusa é a mesma para argumento ausente, malformado,
 * inexistente e inativo; o malformado não chega ao repositório; o estado é lido a cada execução; e
 * o ator {@code operator} vale só durante o trabalho.
 */
class OperatorIdentityTest {

  private final UUID active = UUID.fromString("0190a1b2-c3d4-7e5f-8a6b-1c2d3e4f5a6b");
  private final UUID inactive = UUID.fromString("0190a1b2-c3d4-7e5f-8a6b-1c2d3e4f5a6c");
  private final StubOperators operators = new StubOperators();
  private final OperatorIdentity identity = new OperatorIdentity(operators);

  @BeforeEach
  void inTransaction() {
    operators.statuses.put(active, "active");
    operators.statuses.put(inactive, "inactive");
    TransactionSynchronizationManager.setActualTransactionActive(true);
  }

  @AfterEach
  void outOfTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  @Test
  void activeOperatorRunsTheWorkAsTheOperatorActor() {
    AuditActor actor = identity.call(active.toString(), () -> ActorContext.current().orElseThrow());

    assertThat(actor.type()).isEqualTo(ActorType.OPERATOR);
    assertThat(actor.id()).isEqualTo(active.toString());
    assertThat(actor.homeAccountId()).isNull();
    assertThat(ActorContext.current()).isEmpty();
  }

  @Test
  void upperCaseFormOfTheIdIsTheSameOperator() {
    assertThat(identity.check(active.toString().toUpperCase(java.util.Locale.ROOT)))
        .isEqualTo(active);
  }

  @Test
  void refusalIsTheSameForAbsentMalformedUnknownAndInactiveOperators() {
    for (String argument :
        new String[] {
          null,
          "",
          "operadora",
          "1-1-1-1-1",
          active + " ",
          active.toString().replace("-", ""),
          UUID.randomUUID().toString(),
          inactive.toString()
        }) {
      assertThatThrownBy(() -> identity.call(argument, () -> "ran"))
          .as(String.valueOf(argument))
          .isInstanceOf(OperatorRefusedException.class)
          .hasMessage(OperatorRefusedException.MESSAGE)
          .hasNoCause();
    }
  }

  @Test
  void malformedArgumentIsRefusedBeforeTheRepository() {
    for (String argument : new String[] {null, "", "operadora", "1-1-1-1-1"}) {
      assertThatThrownBy(() -> identity.check(argument))
          .isInstanceOf(OperatorRefusedException.class);
    }
    assertThat(operators.reads).isZero();
  }

  @Test
  void stateIsReadAgainInEveryRunWithoutCache() {
    assertThat(identity.check(active.toString())).isEqualTo(active);
    operators.statuses.put(active, "inactive");

    assertThatThrownBy(() -> identity.check(active.toString()))
        .isInstanceOf(OperatorRefusedException.class);
    assertThat(operators.reads).isEqualTo(2);
  }

  @Test
  void actorEndsWithTheWorkAlsoAfterAnExceptionAndDoesNotReachTheNextRun() {
    assertThatThrownBy(() ->
            identity.run(
                active.toString(),
                () -> {
                  throw new IllegalStateException("failure inside the tool");
                }))
        .hasMessage("failure inside the tool");
    assertThat(ActorContext.current()).isEmpty();

    identity.run(active.toString(), () -> {});
    assertThat(ActorContext.current()).isEmpty();
  }

  @Test
  void identityIsCheckedOnlyInsideATransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(false);

    assertThatThrownBy(() -> identity.call(active.toString(), () -> "ran"))
        .isInstanceOf(IllegalStateException.class);
    assertThat(operators.reads).isZero();
  }

  /** Repositório em memória que conta as leituras de estado. */
  private static final class StubOperators implements OperatorRepository {

    private final Map<UUID, String> statuses = new HashMap<>();
    private int reads;

    @Override
    public Optional<String> lockStatus(UUID id) {
      reads++;
      return Optional.ofNullable(statuses.get(id));
    }

    @Override
    public Optional<String> lockStatusForUpdate(UUID id) {
      return lockStatus(id);
    }

    @Override
    public boolean tryLockRegistry() {
      return true;
    }

    @Override
    public boolean isEmpty() {
      return statuses.isEmpty();
    }

    @Override
    public long countActive() {
      return statuses.values().stream().filter("active"::equals).count();
    }

    @Override
    public void insert(UUID id, String displayName, Instant createdAt, @Nullable UUID createdBy) {
      statuses.put(id, "active");
    }

    @Override
    public int deactivate(UUID id, Instant changedAt, UUID changedBy) {
      return statuses.replace(id, "active", "inactive") ? 1 : 0;
    }
  }
}
