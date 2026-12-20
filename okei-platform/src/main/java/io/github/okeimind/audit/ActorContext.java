package io.github.okeimind.audit;

import io.github.okeimind.audit.AuditRejectedException.Reason;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Ator da execução corrente, no estilo do contexto de tenant: declarado para um trabalho, válido só
 * enquanto ele roda e só na thread que o declarou, e limpo ao fim, com sucesso ou com exceção.
 *
 * <p>O valor fica num {@link ScopedValue} do JDK. Uma execução seguinte da mesma thread, uma tarefa
 * de executor, uma thread nova ou uma thread virtual começam sem ator. Quem declara o ator é o
 * ponto que autentica ou dispara o trabalho: o filtro de autenticação, a ferramenta de operação, a
 * sessão do signatário e o tratador de job. O {@code JobRunner} não declara ator; o tratador
 * declara {@link AuditActor#platform} só nos tipos de evento automáticos.
 *
 * <p>Dentro de um trabalho, uma segunda declaração com o mesmo ator é aceita, e com outro ator é
 * recusada com {@link Reason#ACTOR_CHANGED}.
 */
public final class ActorContext {

  private static final ScopedValue<AuditActor> ACTOR = ScopedValue.newInstance();

  private ActorContext() {}

  /** Roda o trabalho com o ator declarado e devolve o resultado. */
  public static <T> T call(AuditActor actor, Supplier<T> work) {
    Objects.requireNonNull(actor, "actor");
    Objects.requireNonNull(work, "work");
    if (ACTOR.isBound() && !ACTOR.get().equals(actor)) {
      throw new AuditRejectedException(Reason.ACTOR_CHANGED);
    }
    return ScopedValue.where(ACTOR, actor).call(work::get);
  }

  /** Roda o trabalho com o ator declarado. */
  public static void run(AuditActor actor, Runnable work) {
    Objects.requireNonNull(work, "work");
    call(
        actor,
        () -> {
          work.run();
          return null;
        });
  }

  /** Ator declarado na execução corrente, se houver. */
  public static Optional<AuditActor> current() {
    return ACTOR.isBound() ? Optional.of(ACTOR.get()) : Optional.empty();
  }
}
