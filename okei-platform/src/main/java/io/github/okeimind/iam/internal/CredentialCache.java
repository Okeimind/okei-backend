package io.github.okeimind.iam.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Cache do resultado da {@code resolve_credential}, por {@code key_id}, por no máximo 15 segundos.
 *
 * <p>Guarda só a linha da função e o instante da carga, nunca o segredo apresentado nem o resultado
 * de uma comparação: cada requisição compara o segredo de novo. Não guarda resultado negativo,
 * então {@code key_id} desconhecido ou revogado não ocupa espaço. Tem teto de entradas e descarta a
 * menos usada quando passa dele. A hora vem do {@link Clock} injetado; uma entrada com instante de
 * carga no futuro, depois de o relógio voltar, também é tratada como vencida.
 *
 * <p>A revogação mais lenta a valer é o TTL mais o intervalo até a próxima requisição com o mesmo
 * {@code key_id}: uma credencial revogada no banco deixa de ser aceita em até 15 segundos.
 */
final class CredentialCache {

  /** Validade de uma entrada. */
  static final Duration TTL = Duration.ofSeconds(15);

  private final Clock clock;
  private final int maxEntries;
  private final Map<String, Cached> entries;

  CredentialCache(Clock clock, int maxEntries) {
    this.clock = Objects.requireNonNull(clock, "clock");
    if (maxEntries < 1) {
      throw new IllegalArgumentException("the credential cache needs at least one entry");
    }
    this.maxEntries = maxEntries;
    this.entries =
        new LinkedHashMap<>(16, 0.75f, true) {
          private static final long serialVersionUID = 1L;

          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > CredentialCache.this.maxEntries;
          }
        };
  }

  /**
   * Linha da credencial: a do cache, se ainda vale, ou a do carregador. O carregador roda fora da
   * trava; só o resultado encontrado entra no cache.
   */
  Optional<ResolvedCredential> get(
      String keyId, Function<String, Optional<ResolvedCredential>> loader) {
    Instant now = clock.instant();
    synchronized (entries) {
      Cached entry = entries.get(keyId);
      if (entry != null) {
        if (entry.isValidAt(now)) {
          return Optional.of(entry.credential());
        }
        entries.remove(keyId);
      }
    }
    Optional<ResolvedCredential> loaded = loader.apply(keyId);
    loaded.ifPresent(credential -> {
      synchronized (entries) {
        entries.put(keyId, new Cached(credential, now));
      }
    });
    return loaded;
  }

  /** Número de entradas guardadas. */
  int size() {
    synchronized (entries) {
      return entries.size();
    }
  }

  int maxEntries() {
    return maxEntries;
  }

  /** Linha carregada e o instante da carga. O {@link #toString()} não mostra a linha. */
  private record Cached(ResolvedCredential credential, Instant loadedAt) {

    boolean isValidAt(Instant now) {
      return !now.isBefore(loadedAt) && now.isBefore(loadedAt.plus(TTL));
    }

    @Override
    public String toString() {
      return "Cached[redacted]";
    }
  }
}
