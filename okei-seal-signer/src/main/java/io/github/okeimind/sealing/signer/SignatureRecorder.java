package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Grava o objeto de cada pedido em {@code signer/{ambiente}/{AAAA-MM-DD}/{id}}, com id novo por
 * pedido e a data do {@link Clock} em UTC. Volta só depois da gravação confirmada.
 *
 * <p>A espera tem prazo. A gravação roda em outra thread, porque a porta pode não responder à
 * interrupção; o número de threads é o de conexões, e uma porta travada esgota o conjunto e faz os
 * pedidos seguintes vencerem o prazo, sem assinatura. Uma gravação que termine depois do prazo
 * deixa no registro um pedido sem assinatura.
 */
final class SignatureRecorder implements AutoCloseable {

  private final SignatureLogPort log;
  private final SealEnvironment environment;
  private final CertificateId certificate;
  private final Clock clock;
  private final int timeoutMillis;
  private final ExecutorService writers;

  SignatureRecorder(
      SignatureLogPort log,
      SealEnvironment environment,
      CertificateId certificate,
      Clock clock,
      OperationalLimits limits) {
    this.log = log;
    this.environment = environment;
    this.certificate = certificate;
    this.clock = clock;
    this.timeoutMillis = limits.logTimeoutMillis();
    this.writers =
        Executors.newFixedThreadPool(
            limits.maxConnections(),
            Thread.ofPlatform().daemon().name("seal-signer-log-", 0).factory());
  }

  /**
   * Registra o pedido e devolve o id dele.
   *
   * @throws SignatureLogException se a gravação falha ou não termina no prazo
   * @throws LinkageError se a gravação falhou porque a JVM não carregou uma classe
   */
  UUID record(SignRequest request) {
    Instant receivedAt = clock.instant();
    UUID requestId = UuidV7.at(receivedAt);
    String key =
        "signer/"
            + environment.id()
            + "/"
            + LocalDate.ofInstant(receivedAt, ZoneOffset.UTC)
            + "/"
            + requestId;
    byte[] content =
        SignatureLogEntry.of(environment, receivedAt, requestId, certificate, request)
            .canonicalBytes();
    Future<?> write = writers.submit(() -> log.putNew(key, content));
    try {
      write.get(timeoutMillis, TimeUnit.MILLISECONDS);
      return requestId;
    } catch (ExecutionException | TimeoutException e) {
      write.cancel(true);
      LostClass.rethrow(e);
      throw new SignatureLogException();
    } catch (InterruptedException e) {
      write.cancel(true);
      Thread.currentThread().interrupt();
      throw new SignatureLogException();
    }
  }

  @Override
  public void close() {
    writers.shutdownNow();
  }
}
