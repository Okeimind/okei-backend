package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.LastUsedWriter;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.tenancy.TenantScope;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Último uso das credenciais, em memória, por instância: o maior instante de cada uma desde a
 * última gravação. A autenticação só anota, sem banco. O {@link #flush()} grava uma vez por
 * credencial, e o que não gravou volta para a rodada seguinte.
 *
 * <p>O instante é truncado à precisão do {@code timestamptz}, porque o driver arredonda e poderia
 * gravar um instante depois do uso.
 *
 * <p>Só credencial autenticada entra no mapa, e cada uma ocupa uma entrada: chave inválida não o
 * faz crescer.
 */
final class LastUsedAccumulator implements CredentialUses {

  static final String WRITES = "okei.iam.last_used.writes";

  private static final Logger LOG = LoggerFactory.getLogger(LastUsedAccumulator.class);

  private final ConcurrentMap<Key, Instant> pending = new ConcurrentHashMap<>();
  private final LastUsedWriter writer;
  private final Counter written;
  private final Counter postponed;
  private final Counter missing;

  LastUsedAccumulator(LastUsedWriter writer, MeterRegistry registry) {
    this.writer = Objects.requireNonNull(writer, "writer");
    this.written = counter(registry, "written");
    this.postponed = counter(registry, "postponed");
    this.missing = counter(registry, "missing");
  }

  /** A credencial e o escopo dela, que não é o da requisição quando ela age numa conta. */
  private record Key(UUID credentialId, TenantScope scope) {

    static Key of(RequestActor actor) {
      TenantScope scope = actor.scope();
      return new Key(
          actor.credentialId(),
          actor.onBehalfOf() == null
              ? scope
              : TenantScope.org(scope.environment(), scope.organizationId()));
    }

    @Override
    public String toString() {
      return "Key[redacted]";
    }
  }

  @Override
  public void authenticated(RequestActor actor, Instant at) {
    keep(Key.of(actor), at.truncatedTo(ChronoUnit.MICROS));
  }

  /** Guarda o maior instante. A leitura antes evita a trava da entrada quando ele não avança. */
  private void keep(Key key, Instant at) {
    Instant known = pending.get(key);
    if (known == null || known.isBefore(at)) {
      pending.merge(key, at, (before, now) -> before.isBefore(now) ? now : before);
    }
  }

  /**
   * Grava o que está pendente, uma transação por credencial. Com o banco sem conexão, a rodada para
   * na primeira falha, em vez de esperar o prazo do pool uma vez por credencial.
   */
  void flush() {
    for (Key key : List.copyOf(pending.keySet())) {
      Instant lastUsed = pending.remove(key);
      if (lastUsed == null) {
        continue;
      }
      try {
        if (writer.write(key.scope(), key.credentialId(), lastUsed)) {
          written.increment();
        } else {
          missing.increment();
          LOG.error("last use of a credential matched no row");
        }
      } catch (RuntimeException e) {
        keep(key, lastUsed);
        postponed.increment();
        // Só a classe: a mensagem do driver pode trazer dado da linha.
        LOG.warn("last use of a credential postponed: {}", e.getClass().getName());
        if (e instanceof CannotCreateTransactionException
            || e instanceof DataAccessResourceFailureException) {
          return;
        }
      }
    }
  }

  private static Counter counter(MeterRegistry registry, String result) {
    return Counter.builder(WRITES)
        .description("Gravações do último uso das credenciais")
        .tag("result", result)
        .register(registry);
  }
}
