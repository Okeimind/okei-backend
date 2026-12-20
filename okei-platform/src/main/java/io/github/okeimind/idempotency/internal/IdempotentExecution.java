package io.github.okeimind.idempotency.internal;

import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.idempotency.IdempotentResource;
import io.github.okeimind.idempotency.ReplayReader;
import io.github.okeimind.idempotency.internal.IdempotencyRecordRepository.NewRecord;
import io.github.okeimind.idempotency.internal.IdempotencyRecordRepository.StoredRecord;
import io.github.okeimind.shared.TableAccessException;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionStatus;

/**
 * Executa um pedido com chave numa transação só, com o escopo de tenant do ator: tenta a trava
 * consultiva, lê o registro e, sem registro válido, roda o negócio e grava o registro antes do
 * commit. Qualquer exceção desfaz o negócio e o registro juntos.
 *
 * <ul>
 *   <li>trava ocupada: 409 {@code idempotency_key_in_use} com {@code Retry-After: 1}, sem esperar;
 *   <li>registro válido com o mesmo hash: repetição, com o recurso lido de novo pelo {@link
 *       ReplayReader}; recurso apagado ou invisível ao ator: 409 {@code
 *       idempotency_resource_unavailable};
 *   <li>registro válido com outro hash: 422 {@code idempotency_key_reused};
 *   <li>registro vencido: apagado e substituído na mesma transação;
 *   <li>gravação recusada pelo índice único: 409 quando a linha visível é do mesmo pedido, 422
 *       quando é de outro pedido ou não é visível no escopo (outra conta-alvo da mesma
 *       organização).
 * </ul>
 */
public final class IdempotentExecution {

  /** Validade do registro. */
  public static final Duration VALIDITY = Duration.ofHours(24);

  private final TenantContext tenants;
  private final IdempotencyRecordRepository records;
  private final LockKeyDerivation lockKeys;
  private final Map<String, ReplayReader> readers;
  private final UuidV7Generator ids;
  private final Clock clock;

  public IdempotentExecution(
      TenantContext tenants,
      IdempotencyRecordRepository records,
      LockKeyDerivation lockKeys,
      List<ReplayReader> readers,
      UuidV7Generator ids,
      Clock clock) {
    this.tenants = tenants;
    this.records = records;
    this.lockKeys = lockKeys;
    this.readers = new HashMap<>();
    for (ReplayReader reader : readers) {
      if (this.readers.put(reader.resource(), reader) != null) {
        throw new IllegalStateException("two replay readers for one resource type");
      }
    }
    this.ids = ids;
    this.clock = clock;
  }

  /**
   * @param actor ator da requisição, de onde vêm o dono e o escopo
   * @param key escopo da chave
   * @param requestSha256 hash do pedido
   * @param resourceType tipo do recurso criado pelo negócio
   * @param business o método do controller, que devolve {@code ResponseEntity} 2xx com corpo {@link
   *     IdempotentResource}
   */
  public Object execute(
      RequestActor actor,
      RecordKey key,
      byte[] requestSha256,
      String resourceType,
      Supplier<@Nullable Object> business) {
    TenantScope scope = actor.scope();
    return tenants.call(
        scope, status -> run(scope, key, requestSha256, resourceType, business, status));
  }

  private Object run(
      TenantScope scope,
      RecordKey key,
      byte[] requestSha256,
      String resourceType,
      Supplier<@Nullable Object> business,
      TransactionStatus status) {
    if (!records.tryLock(lockKeys.derive(key))) {
      throw IdempotencyErrors.inUse();
    }
    Instant now = clock.instant();
    Optional<StoredRecord> existing = records.find(key);
    if (existing.isPresent()) {
      StoredRecord stored = existing.get();
      if (now.isBefore(stored.expiresAt())) {
        if (!MessageDigest.isEqual(stored.requestSha256(), requestSha256)) {
          throw IdempotencyErrors.reused();
        }
        return replay(stored);
      }
      records.delete(stored.id());
    }
    Object result = business.get();
    Created created = Created.of(result);
    NewRecord record =
        new NewRecord(
            ids.next(),
            scope.organizationId(),
            scope.accountId(),
            key,
            requestSha256,
            resourceType,
            created.resource().id(),
            created.status(),
            now,
            now.plus(VALIDITY));
    Object savepoint = status.createSavepoint();
    try {
      records.insert(record);
    } catch (TableAccessException e) {
      if (!IdempotencyRecordRepository.UNIQUE_VIOLATION.equals(e.sqlState())) {
        throw e;
      }
      status.rollbackToSavepoint(savepoint);
      throw afterUniqueViolation(key, requestSha256);
    }
    status.releaseSavepoint(savepoint);
    return result;
  }

  /**
   * O índice único recusou a gravação: outra transação gravou a mesma chave depois da leitura. A
   * exceção desfaz o negócio desta transação.
   */
  private RuntimeException afterUniqueViolation(RecordKey key, byte[] requestSha256) {
    Optional<StoredRecord> winner = records.find(key);
    if (winner.isPresent() && MessageDigest.isEqual(winner.get().requestSha256(), requestSha256)) {
      return IdempotencyErrors.inUse();
    }
    return IdempotencyErrors.reused();
  }

  private ResponseEntity<?> replay(StoredRecord stored) {
    ReplayReader reader = readers.get(stored.resourceType());
    if (reader == null) {
      throw new IllegalStateException("no replay reader for the recorded resource type");
    }
    Optional<?> body = reader.read(stored.resourceId());
    if (body.isEmpty()) {
      throw IdempotencyErrors.resourceUnavailable();
    }
    return ResponseEntity.status(stored.statusHttp()).body(body.get());
  }

  /** Resultado do negócio: status 2xx e o recurso. */
  private record Created(int status, IdempotentResource resource) {

    static Created of(@Nullable Object result) {
      if (result instanceof ResponseEntity<?> response
          && response.getStatusCode().is2xxSuccessful()
          && response.getBody() instanceof IdempotentResource resource) {
        return new Created(response.getStatusCode().value(), resource);
      }
      throw new IllegalStateException(
          "an idempotent method must return a 2xx ResponseEntity with an IdempotentResource body");
    }
  }
}
