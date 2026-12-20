package io.github.okeimind.audit.internal;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.ActorType;
import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.audit.AuditOutsideTransactionException;
import io.github.okeimind.audit.AuditRejectedException;
import io.github.okeimind.audit.AuditRejectedException.Reason;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.shared.Jcs;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@link AuditTrail} sobre o {@link ChainWriter}. Confere o evento e o ator antes de qualquer SQL e
 * traduz a recusa do proxy {@code MANDATORY} para {@link AuditOutsideTransactionException}.
 *
 * <p>Toda recusa vai ao log com no máximo o motivo, o tipo do evento (só quando está no formato) e
 * o escopo opaco. Nunca o payload, o ator nem o texto do banco.
 */
public final class JdbcAuditTrail implements AuditTrail {

  private static final Logger LOG = LoggerFactory.getLogger(JdbcAuditTrail.class);

  /** Tipo de evento: de dois a quatro nomes em minúsculas separados por ponto. */
  static final Pattern EVENT_TYPE =
      Pattern.compile("[a-z][a-z0-9_]{0,31}(\\.[a-z][a-z0-9_]{0,31}){1,3}");

  private final ChainWriter writer;

  public JdbcAuditTrail(ChainWriter writer) {
    this.writer = Objects.requireNonNull(writer, "writer");
  }

  @Override
  public void startChain(AuditScope scope) {
    Objects.requireNonNull(scope, "scope");
    try {
      writer.start(scope);
    } catch (IllegalTransactionStateException e) {
      throw outsideTransaction("start", null, scope, e);
    } catch (AuditRejectedException e) {
      throw refused("start", e.reason().name(), null, scope, e);
    }
  }

  @Override
  public AppendedEvent append(
      AuditScope scope, String type, Map<String, ? extends @Nullable Object> data) {
    Objects.requireNonNull(scope, "scope");
    if (type == null || !EVENT_TYPE.matcher(type).matches() || data == null || !canonical(data)) {
      throw refused(
          "append",
          Reason.INVALID_EVENT.name(),
          type,
          scope,
          new AuditRejectedException(Reason.INVALID_EVENT));
    }
    AuditActor actor =
        ActorContext.current()
            .orElseThrow(() ->
                refused(
                    "append",
                    Reason.NO_ACTOR.name(),
                    type,
                    scope,
                    new AuditRejectedException(Reason.NO_ACTOR)));
    if (actor.type() == ActorType.PLATFORM && !AutomaticEventTypes.contains(type)) {
      throw refused(
          "append",
          Reason.PLATFORM_NOT_AUTOMATIC.name(),
          type,
          scope,
          new AuditRejectedException(Reason.PLATFORM_NOT_AUTOMATIC));
    }
    try {
      return writer.append(scope, type, data, actor);
    } catch (IllegalTransactionStateException e) {
      throw outsideTransaction("append", type, scope, e);
    } catch (AuditRejectedException e) {
      throw refused("append", e.reason().name(), type, scope, e);
    }
  }

  /**
   * Recusa do proxy {@code MANDATORY}: sem transação ativa, vira {@link
   * AuditOutsideTransactionException}. Com transação ativa, o estado ilegal veio de outro ponto e
   * segue como está.
   */
  private static RuntimeException outsideTransaction(
      String operation,
      @Nullable String type,
      AuditScope scope,
      IllegalTransactionStateException failure) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      return failure;
    }
    return refused(
        operation, "outside_transaction", type, scope, new AuditOutsideTransactionException());
  }

  /**
   * Os dados que a JCS aceita, que o {@code Jcs.parse} lê de volta (os limites de {@code Jcs}) e o
   * {@code jsonb} grava: sem o caractere nulo em texto ou nome.
   */
  private static boolean canonical(Map<String, ? extends @Nullable Object> data) {
    try {
      Jcs.canonicalString(data);
      // O verificador relê o payload pelo Jcs.parse: o que ele não lê não é gravado
      Jcs.requireReadable(data);
    } catch (IllegalArgumentException | ClassCastException e) {
      return false;
    }
    return withoutNul(data);
  }

  private static boolean withoutNul(@Nullable Object value) {
    return switch (value) {
      case String text -> text.indexOf('\0') < 0;
      case Map<?, ?> map ->
          map.entrySet().stream()
              .allMatch(entry -> withoutNul(entry.getKey()) && withoutNul(entry.getValue()));
      case List<?> list -> list.stream().allMatch(JdbcAuditTrail::withoutNul);
      case null, default -> true;
    };
  }

  /** Registra a recusa sem dado do evento e devolve a exceção para o chamador lançar. */
  private static <E extends RuntimeException> E refused(
      String operation, String reason, @Nullable String type, AuditScope scope, E failure) {
    String safeType = type != null && EVENT_TYPE.matcher(type).matches() ? type : "invalid";
    LOG.warn(
        "audit {} refused: reason={} type={} scope={}",
        operation,
        reason,
        safeType,
        scope.opaque());
    return failure;
  }
}
