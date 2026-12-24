package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SignRequestCodec;
import io.github.okeimind.sealing.protocol.SignResponse;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

/**
 * Servidor do canal: um pedido por conexão, sobre TLS com certificado dos dois lados.
 *
 * <p>De cada conexão são lidos no máximo o tamanho fixo do pedido e mais um byte, que serve para
 * recusar o pedido maior. O handshake e a leitura têm um prazo só, contado da conexão aceita: quem
 * manda um byte de cada vez não o renova. O tratamento roda em threads de plataforma, no máximo uma
 * por conexão permitida; acima do limite a conexão é fechada sem resposta.
 */
final class SealSignerServer implements AutoCloseable {

  /** Espera pelo byte a mais depois de um pedido completo. */
  private static final int TRAILING_BYTE_WAIT_MILLIS = 50;

  private static final int BACKLOG = 50;
  private static final int CLOSE_WAIT_SECONDS = 5;

  /** Sem descritores ou threads livres, a volta seguinte falharia na hora, e o laço giraria. */
  private static final long PAUSE_AFTER_FAILURE_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

  private final ServerSocket listener;
  private final ChannelTls tls;
  private final SignRequestHandler handler;
  private final SignerEvents events;
  private final int readTimeoutMillis;
  private final Semaphore permits;
  private final Set<Socket> open = ConcurrentHashMap.newKeySet();
  private final ExecutorService connections;
  private final CompletableFuture<Void> stoppedAccepting = new CompletableFuture<>();
  private final ScheduledThreadPoolExecutor deadlines =
      new ScheduledThreadPoolExecutor(
          1, Thread.ofPlatform().daemon().name("seal-signer-deadline").factory());

  private volatile boolean closing;

  private SealSignerServer(
      ServerSocket listener,
      ChannelTls tls,
      SignRequestHandler handler,
      SignerEvents events,
      OperationalLimits limits,
      ExecutorService connections) {
    this.listener = listener;
    this.tls = tls;
    this.handler = handler;
    this.events = events;
    this.connections = connections;
    this.readTimeoutMillis = limits.readTimeoutMillis();
    this.permits = new Semaphore(limits.maxConnections());
    this.deadlines.setRemoveOnCancelPolicy(true);
  }

  static SealSignerServer start(
      InetSocketAddress address,
      ChannelTls tls,
      SignRequestHandler handler,
      SignerEvents events,
      OperationalLimits limits,
      ExecutorService connections)
      throws IOException {
    ServerSocket listener = new ServerSocket();
    try {
      listener.bind(address, BACKLOG);
    } catch (IOException e) {
      listener.close();
      throw e;
    }
    SealSignerServer server =
        new SealSignerServer(listener, tls, handler, events, limits, connections);
    Thread.ofPlatform().name("seal-signer-accept").start(server::acceptLoop);
    return server;
  }

  /** Uma thread de plataforma por conexão. */
  static ExecutorService platformThreads() {
    return Executors.newThreadPerTaskExecutor(
        Thread.ofPlatform().name("seal-signer-connection-", 0).factory());
  }

  /** Roda a ação se o laço de aceitação acabar sem {@link #close}, mesmo que já tenha acabado. */
  void whenAcceptingStops(Runnable action) {
    stoppedAccepting.thenRun(action);
  }

  int port() {
    return listener.getLocalPort();
  }

  private void acceptLoop() {
    try {
      while (!listener.isClosed()) {
        try {
          accept(listener.accept());
        } catch (Throwable e) {
          // Também Error, como a falta de threads do sistema: perde-se a conexão, e não o laço.
          if (!listener.isClosed()) {
            report(SignerEvents.Reason.CONNECTION_FAILED);
            LockSupport.parkNanos(PAUSE_AFTER_FAILURE_NANOS);
          }
        }
      }
    } finally {
      if (!closing) {
        stoppedAccepting.complete(null);
      }
    }
  }

  /** O log também pode falhar quando falta memória, e isso não derruba quem chama. */
  private void report(SignerEvents.Reason reason) {
    try {
      events.refused(reason);
    } catch (Throwable e) {
      // Sem onde registrar.
    }
  }

  private void accept(Socket socket) throws IOException {
    if (!permits.tryAcquire()) {
      socket.close();
      events.refused(SignerEvents.Reason.CONNECTION_LIMIT);
      return;
    }
    open.add(socket);
    try {
      connections.execute(() -> serve(socket));
    } catch (Throwable e) {
      release(socket);
      throw e;
    }
  }

  private void serve(Socket socket) {
    try (Deadline deadline = new Deadline(socket)) {
      try (SSLSocket channel = tls.wrap(socket)) {
        channel.setSoTimeout(readTimeoutMillis);
        channel.startHandshake();
        byte[] message = readRequest(channel);
        deadline.cancel();
        respond(socket, channel, handler.handle(message));
      } catch (IOException e) {
        // A mensagem da exceção pode trazer o que veio pela conexão; só o motivo vai ao log.
        events.refused(reason(e, deadline));
      }
    } catch (Throwable e) {
      report(SignerEvents.Reason.INTERNAL_ERROR);
    } finally {
      release(socket);
    }
  }

  private static SignerEvents.Reason reason(IOException e, Deadline deadline) {
    if (deadline.expired() || e instanceof SocketTimeoutException) {
      return SignerEvents.Reason.READ_TIMEOUT;
    }
    return e instanceof SSLException
        ? SignerEvents.Reason.TLS_REFUSED
        : SignerEvents.Reason.CONNECTION_FAILED;
  }

  /** Bytes recebidos, no máximo um além do tamanho fixo. Quem confere o tamanho é o codec. */
  private byte[] readRequest(SSLSocket channel) throws IOException {
    InputStream in = channel.getInputStream();
    byte[] buffer = new byte[SignRequestCodec.LENGTH + 1];
    int count = 0;
    while (count < SignRequestCodec.LENGTH) {
      int read = in.read(buffer, count, buffer.length - count);
      if (read < 0) {
        return Arrays.copyOf(buffer, count);
      }
      count += read;
    }
    if (count == SignRequestCodec.LENGTH) {
      channel.setSoTimeout(Math.min(TRAILING_BYTE_WAIT_MILLIS, readTimeoutMillis));
      try {
        count += Math.max(0, in.read(buffer, count, 1));
      } catch (SocketTimeoutException e) {
        // Nada a mais: o pedido tem o tamanho fixo.
      }
      channel.setSoTimeout(readTimeoutMillis);
    }
    return Arrays.copyOf(buffer, count);
  }

  private void respond(Socket socket, SSLSocket channel, SignResponse response) throws IOException {
    try (Deadline deadline = new Deadline(socket)) {
      channel.getOutputStream().write(SignResponseCodec.encode(response));
      channel.close();
    }
  }

  private void release(Socket socket) {
    closeQuietly(socket);
    open.remove(socket);
    permits.release();
  }

  private static void closeQuietly(Socket socket) {
    try {
      socket.close();
    } catch (IOException e) {
      // Já não há o que fazer com a conexão.
    }
  }

  /** Para de aceitar, espera os pedidos em curso e fecha o que sobrar. */
  @Override
  public void close() {
    closing = true;
    try {
      listener.close();
    } catch (IOException e) {
      // O laço de aceitação termina de qualquer forma.
    }
    connections.shutdown();
    try {
      if (!connections.awaitTermination(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS)) {
        open.forEach(SealSignerServer::closeQuietly);
      }
    } catch (InterruptedException e) {
      open.forEach(SealSignerServer::closeQuietly);
      Thread.currentThread().interrupt();
    }
    deadlines.shutdownNow();
  }

  /** Fecha a conexão TCP no fim do prazo, o que solta a thread em qualquer ponto do TLS. */
  private final class Deadline implements AutoCloseable {

    private final AtomicBoolean expired = new AtomicBoolean();
    private final ScheduledFuture<?> task;

    Deadline(Socket socket) {
      this.task =
          deadlines.schedule(
              () -> {
                expired.set(true);
                closeQuietly(socket);
              },
              readTimeoutMillis,
              TimeUnit.MILLISECONDS);
    }

    boolean expired() {
      return expired.get();
    }

    void cancel() {
      task.cancel(false);
    }

    @Override
    public void close() {
      cancel();
    }
  }
}
