package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SignRequestCodec;
import io.github.okeimind.sealing.protocol.SignResponse;
import io.github.okeimind.sealing.protocol.SignResponseCodec;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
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
import java.util.function.Function;
import javax.net.ServerSocketFactory;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

/**
 * Servidor do canal: um pedido por conexão, sobre TLS com certificado dos dois lados.
 *
 * <p>O handshake e o pedido têm vagas e prazos separados. Quem ainda não mostrou o certificado
 * disputa só as vagas de {@link HandshakeBudget}; as de pedido são de quem já foi aceito. Acima de
 * qualquer limite a conexão é fechada sem resposta.
 *
 * <p>De cada conexão são lidos no máximo o tamanho fixo do pedido e mais um byte, que serve para
 * recusar o pedido maior. Quem manda um byte de cada vez não renova o prazo. O tratamento roda em
 * threads de plataforma, uma por conexão.
 */
final class SealSignerServer implements AutoCloseable {

  /** Espera pelo byte a mais depois de um pedido completo. */
  private static final int TRAILING_BYTE_WAIT_MILLIS = 50;

  private static final int BACKLOG = 50;
  private static final long CLOSE_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);

  /** Sem descritores ou threads livres, a volta seguinte falharia na hora, e o laço giraria. */
  private static final long PAUSE_AFTER_FAILURE_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

  private final ServerSocket listener;
  private final ChannelTls tls;
  private final SignRequestHandler handler;
  private final SignerEvents events;
  private final int handshakeTimeoutMillis;
  private final int readTimeoutMillis;
  private final HandshakeBudget handshakes;
  private final HandshakeRefusals refusals;
  private final Semaphore requests;
  private final Set<Socket> open = ConcurrentHashMap.newKeySet();
  private final Connector connector;
  private final CompletableFuture<Failure> failure = new CompletableFuture<>();
  private final ScheduledThreadPoolExecutor deadlines =
      new ScheduledThreadPoolExecutor(
          1, Thread.ofPlatform().daemon().name("seal-signer-deadline").factory());

  private final Thread acceptor =
      Thread.ofPlatform().name("seal-signer-accept").unstarted(this::acceptLoop);

  private volatile boolean closing;

  private SealSignerServer(
      ServerSocket listener,
      ChannelTls tls,
      SignRequestHandler handler,
      SignerEvents events,
      OperationalLimits limits,
      SealNetworks seal,
      Connector connector) {
    this.listener = listener;
    this.tls = tls;
    this.handler = handler;
    this.events = events;
    this.connector = connector;
    this.handshakeTimeoutMillis = limits.handshakeTimeoutMillis();
    this.readTimeoutMillis = limits.readTimeoutMillis();
    this.handshakes = new HandshakeBudget(limits, seal);
    this.refusals =
        new HandshakeRefusals(
            events, (interval, task) -> schedule(task, interval.toMillis()), System::nanoTime);
    this.requests = new Semaphore(limits.maxConnections());
    this.deadlines.setRemoveOnCancelPolicy(true);
    // Os prazos não podem depender de o sistema dar uma thread no meio de um ataque.
    this.deadlines.prestartCoreThread();
  }

  static SealSignerServer start(
      InetSocketAddress address,
      ChannelTls tls,
      SignRequestHandler handler,
      SignerEvents events,
      OperationalLimits limits,
      SealNetworks seal,
      Connector connector)
      throws IOException {
    ServerSocket listener = connector.listeners().createServerSocket();
    try {
      listener.bind(address, BACKLOG);
    } catch (IOException e) {
      listener.close();
      throw e;
    }
    SealSignerServer server =
        new SealSignerServer(listener, tls, handler, events, limits, seal, connector);
    server.acceptor.start();
    return server;
  }

  /**
   * De onde vêm as threads, o endereço de origem das conexões e os sockets. O teste troca os três.
   *
   * @param threads uma thread por conexão; é encerrado com o servidor
   */
  record Connector(
      ExecutorService threads,
      Function<Socket, InetAddress> source,
      ServerSocketFactory listeners) {

    /** Threads de plataforma e o endereço que o sistema informa. */
    static Connector standard() {
      return new Connector(
          Executors.newThreadPerTaskExecutor(
              Thread.ofPlatform().name("seal-signer-connection-", 0).factory()),
          Socket::getInetAddress,
          ServerSocketFactory.getDefault());
    }
  }

  /** Por que o servidor não tem mais como atender, sem que alguém o tenha parado. */
  enum Failure {
    /** O laço de aceitação acabou. */
    ACCEPT_LOOP("accept_loop_ended"),
    /** A JVM não carregou uma classe, e ela não tenta de novo. */
    CLASS_LOADING("class_loading_failed");

    private final String event;

    Failure(String event) {
      this.event = event;
    }

    String event() {
      return event;
    }
  }

  boolean failed() {
    return failure.isDone();
  }

  /**
   * Nenhuma thread do servidor roda mais. Só então {@link #failed} é definitivo: {@link #close} tem
   * um teto de espera e pode voltar antes.
   */
  boolean stopped() {
    return !acceptor.isAlive() && connector.threads().isTerminated() && deadlines.isTerminated();
  }

  /**
   * Só volta se o servidor falhar. A parada não conta como falha, mas uma classe perdida durante
   * ela conta.
   */
  Failure awaitFailure() {
    return failure.join();
  }

  void noticeLostClass(Throwable e) {
    if (LostClass.in(e).isPresent()) {
      failure.complete(Failure.CLASS_LOADING);
    }
  }

  InetSocketAddress address() {
    return (InetSocketAddress) listener.getLocalSocketAddress();
  }

  private void acceptLoop() {
    try {
      while (!listener.isClosed()) {
        try {
          accept(listener.accept());
        } catch (Throwable e) {
          // Também Error, como a falta de threads do sistema: perde-se a conexão, e não o laço.
          // Com a porta fechada também: a classe pode ter se perdido na última conexão aceita.
          noticeLostClass(e);
          if (!listener.isClosed()) {
            attempt(() -> refusals.count(HandshakeRefusal.NOT_ATTENDED));
            LockSupport.parkNanos(PAUSE_AFTER_FAILURE_NANOS);
          }
        }
      }
    } finally {
      if (!closing) {
        failure.complete(Failure.ACCEPT_LOOP);
      }
    }
  }

  /**
   * Roda sem derrubar quem chama, para o que não tem quem trate a falha: uma linha de log com a
   * memória no fim, ou o fechamento de um socket. Uma classe perdida ainda é vista.
   */
  private void attempt(Runnable step) {
    try {
      step.run();
    } catch (Throwable e) {
      noticeLostClass(e);
    }
  }

  /** Sem isto, o que a tarefa lança ficaria no {@code ScheduledFuture}, que ninguém lê. */
  private ScheduledFuture<?> schedule(Runnable task, long millis) {
    return deadlines.schedule(() -> attempt(task), millis, TimeUnit.MILLISECONDS);
  }

  private void accept(Socket socket) {
    try {
      InetAddress source = connector.source().apply(socket);
      Optional<HandshakeRefusal> refusal = handshakes.enter(source);
      if (refusal.isPresent()) {
        closeQuietly(socket);
        refusals.count(refusal.get());
        return;
      }
      try {
        open.add(socket);
        connector.threads().execute(new Connection(socket, source));
      } catch (Throwable e) {
        // A conexão não chegou a rodar, então a vaga é devolvida aqui.
        open.remove(socket);
        handshakes.leave(source);
        throw e;
      }
    } catch (Throwable e) {
      closeQuietly(socket);
      throw e;
    }
  }

  /**
   * Uma conexão aceita. Ela ocupa uma vaga de handshake até o certificado do cliente ser aceito, e
   * só então uma de pedido.
   */
  private final class Connection implements Runnable {

    private final Socket socket;
    private final InetAddress source;
    private boolean authenticated;

    Connection(Socket socket, InetAddress source) {
      this.socket = socket;
      this.source = source;
    }

    @Override
    public void run() {
      try {
        Optional<SSLSocket> channel = handshake();
        if (channel.isPresent()) {
          serve(channel.get());
        }
      } catch (Throwable e) {
        noticeLostClass(e);
        attempt(() -> events.refused(SignerEvents.Reason.INTERNAL_ERROR));
      } finally {
        release();
      }
    }

    /** Vazio se a conexão caiu, com o motivo já contado. */
    private Optional<SSLSocket> handshake() {
      try (Deadline deadline = new Deadline(socket, handshakeTimeoutMillis)) {
        try {
          SSLSocket channel = tls.wrap(socket);
          channel.setSoTimeout(handshakeTimeoutMillis);
          channel.startHandshake();
          deadline.cancel();
          return admit(channel);
        } catch (IOException e) {
          noticeLostClass(e);
          // A mensagem da exceção pode trazer o que veio pela conexão; só o motivo é contado.
          refusals.count(reason(e, deadline));
        }
      } catch (Throwable e) {
        noticeLostClass(e);
        attempt(() -> refusals.count(HandshakeRefusal.NOT_ATTENDED));
      }
      return Optional.empty();
    }

    /** Troca a vaga de handshake por uma de pedido, se houver. */
    private Optional<SSLSocket> admit(SSLSocket channel) {
      if (!requests.tryAcquire()) {
        events.refused(SignerEvents.Reason.CONNECTION_LIMIT);
        return Optional.empty();
      }
      authenticated = true;
      handshakes.leave(source);
      return Optional.of(channel);
    }

    private void serve(SSLSocket channel) {
      try (Deadline deadline = new Deadline(socket, readTimeoutMillis)) {
        try (channel) {
          channel.setSoTimeout(readTimeoutMillis);
          byte[] message = readRequest(channel);
          deadline.cancel();
          respond(channel, handler.handle(message));
        } catch (IOException e) {
          noticeLostClass(e);
          events.refused(
              deadline.expired() || e instanceof SocketTimeoutException
                  ? SignerEvents.Reason.READ_TIMEOUT
                  : SignerEvents.Reason.CONNECTION_FAILED);
        }
      }
    }

    private void respond(SSLSocket channel, SignResponse response) throws IOException {
      try (Deadline deadline = new Deadline(socket, readTimeoutMillis)) {
        channel.getOutputStream().write(SignResponseCodec.encode(response));
        channel.close();
      }
    }

    /** A vaga volta mesmo que o fechamento falhe. */
    private void release() {
      try {
        attempt(() -> closeQuietly(socket));
        open.remove(socket);
      } finally {
        if (authenticated) {
          requests.release();
        } else {
          handshakes.leave(source);
        }
      }
    }
  }

  private static HandshakeRefusal reason(IOException e, Deadline deadline) {
    if (deadline.expired() || e instanceof SocketTimeoutException) {
      return HandshakeRefusal.HANDSHAKE_TIMEOUT;
    }
    return e instanceof SSLException
        ? HandshakeRefusal.TLS_REFUSED
        : HandshakeRefusal.CONNECTION_LOST;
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

  private static void closeQuietly(Socket socket) {
    try {
      socket.close();
    } catch (IOException e) {
      // Já não há o que fazer com a conexão.
    }
  }

  private void closeOpen() {
    open.forEach(socket -> attempt(() -> closeQuietly(socket)));
  }

  /**
   * Para de aceitar, espera os pedidos em curso e fecha o que sobrar. Espera também o laço de
   * aceitação e a tarefa de prazo que estiver rodando, que ainda podem avisar uma classe perdida. O
   * teto é um só para as três esperas.
   */
  @Override
  public void close() {
    closing = true;
    try {
      listener.close();
    } catch (IOException e) {
      // O laço de aceitação termina de qualquer forma.
    }
    long end = System.nanoTime() + CLOSE_WAIT_NANOS;
    connector.threads().shutdown();
    try {
      if (!connector.threads().awaitTermination(CLOSE_WAIT_NANOS, TimeUnit.NANOSECONDS)) {
        closeOpen();
      }
      if (Thread.currentThread() != acceptor) {
        acceptor.join(Duration.ofNanos(end - System.nanoTime()));
      }
      deadlines.shutdownNow();
      deadlines.awaitTermination(end - System.nanoTime(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      closeOpen();
      deadlines.shutdownNow();
      Thread.currentThread().interrupt();
    }
    refusals.flush();
  }

  /** Fecha a conexão TCP no fim do prazo, o que solta a thread em qualquer ponto do TLS. */
  private final class Deadline implements AutoCloseable {

    private final AtomicBoolean expired = new AtomicBoolean();
    private final ScheduledFuture<?> task;

    Deadline(Socket socket, int millis) {
      this.task =
          schedule(
              () -> {
                expired.set(true);
                closeQuietly(socket);
              },
              millis);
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
