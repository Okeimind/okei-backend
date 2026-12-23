package io.github.okeimind.audit.internal;

import io.github.okeimind.audit.ActorContext;
import io.github.okeimind.audit.ActorType;
import io.github.okeimind.audit.AppendedEvent;
import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.audit.AuditCatalog;
import io.github.okeimind.audit.AuditOutsideTransactionException;
import io.github.okeimind.audit.AuditRejectedException;
import io.github.okeimind.audit.AuditRejectedException.Reason;
import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.shared.Jcs;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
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
 * {@link AuditTrail} sobre o {@link ChainWriter}. Confere o evento contra o {@link AuditCatalog} e
 * o ator antes de qualquer SQL e traduz a recusa do proxy {@code MANDATORY} para {@link
 * AuditOutsideTransactionException}.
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
  private final AuditEventCatalog catalog;

  /** A trilha com o catálogo da aplicação; não há como trocá-lo por bean nem por parâmetro. */
  public JdbcAuditTrail(ChainWriter writer) {
    this(writer, StandardEventCatalog.INSTANCE);
  }

  /** Só para os testes da mecânica da cadeia, no mesmo pacote. */
  JdbcAuditTrail(ChainWriter writer, AuditEventCatalog catalog) {
    this.writer = Objects.requireNonNull(writer, "writer");
    this.catalog = Objects.requireNonNull(catalog, "catalog");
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
      AuditScope scope, String type, Map<String, ? extends @Nullable Object> given) {
    Objects.requireNonNull(scope, "scope");
    if (type == null || !EVENT_TYPE.matcher(type).matches() || given == null) {
      throw rejected(type, scope, Reason.INVALID_EVENT);
    }
    // Uma leitura só do que veio: a conferência e a gravação usam a mesma cópia imutável.
    Map<String, @Nullable Object> data;
    try {
      data = copyOf(given);
    } catch (IllegalArgumentException | ClassCastException e) {
      throw rejected(type, scope, Reason.INVALID_EVENT);
    }
    if (!catalog.known(type)) {
      throw rejected(type, scope, Reason.UNKNOWN_TYPE);
    }
    if (!canonical(data)) {
      throw rejected(type, scope, Reason.INVALID_EVENT);
    }
    AuditActor actor =
        ActorContext.current().orElseThrow(() -> rejected(type, scope, Reason.NO_ACTOR));
    if (actor.type() == ActorType.PLATFORM && !catalog.automatic(type)) {
      throw rejected(type, scope, Reason.PLATFORM_NOT_AUTOMATIC);
    }
    try {
      catalog.check(type, data);
    } catch (AuditRejectedException e) {
      throw refused("append", e.reason().name(), type, scope, e);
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
   * Teto da cópia, acima do teto de leitura do {@code Jcs}: quem decide a profundidade aceita é a
   * conferência dos limites; a cópia só não desce sem fim.
   */
  private static final int COPY_DEPTH = Jcs.MAX_NESTING_DEPTH + 2;

  /** Cópia profunda e imutável do mapa, lido uma vez, com listas e mapas aninhados copiados. */
  @SuppressWarnings("unchecked")
  static Map<String, @Nullable Object> copyOf(Map<String, ? extends @Nullable Object> data) {
    return (Map<String, @Nullable Object>) copy(data, 1);
  }

  private static @Nullable Object copy(@Nullable Object value, int depth) {
    if (depth > COPY_DEPTH) {
      throw new IllegalArgumentException("nesting deeper than the copy limit");
    }
    return switch (value) {
      case Map<?, ?> map -> {
        Map<@Nullable Object, @Nullable Object> copied = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
          copied.put(entry.getKey(), copy(entry.getValue(), depth + 1));
        }
        yield Collections.unmodifiableMap(copied);
      }
      case List<?> list -> {
        List<@Nullable Object> copied = new ArrayList<>(list.size());
        for (Object item : list) {
          copied.add(copy(item, depth + 1));
        }
        yield Collections.unmodifiableList(copied);
      }
      case null, default -> value;
    };
  }

  private static AuditRejectedException rejected(
      @Nullable String type, AuditScope scope, Reason reason) {
    return refused("append", reason.name(), type, scope, new AuditRejectedException(reason));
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
   * Os dados que o {@code Jcs.parse} lê de volta (os limites de {@code Jcs}), que a JCS aceita e
   * que o {@code jsonb} grava: sem o caractere nulo em texto ou nome. A conferência dos limites vem
   * antes da canonicalização, que percorre o mapa sem limite de profundidade.
   */
  private static boolean canonical(Map<String, ? extends @Nullable Object> data) {
    try {
      // O verificador relê o payload pelo Jcs.parse: o que ele não lê não é gravado
      Jcs.requireReadable(data);
      Jcs.canonicalString(data);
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
