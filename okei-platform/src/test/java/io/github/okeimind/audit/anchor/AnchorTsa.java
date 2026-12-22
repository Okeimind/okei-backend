package io.github.okeimind.audit.anchor;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.okeimind.devtools.DevPkiHttpServer;
import io.github.okeimind.devtools.DevTsa;
import io.github.okeimind.devtools.TestPki;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * TSA dos testes da âncora: servidor HTTP no loopback, numa porta livre, que responde com a {@code
 * DevTsa} do {@code okei-devtools} pelo relógio dado, e que pode ficar fora do ar, recusar, assinar
 * com a AC de fora ou demorar até o teste liberar. Conta os pedidos.
 */
final class AnchorTsa implements AutoCloseable {

  enum Mode {
    /** Carimbo da TSA do ambiente. */
    NORMAL,
    /** HTTP 503: indisponível, repetível. */
    UNAVAILABLE,
    /** HTTP 400: recusa, não repetível. */
    REJECTED,
    /** Carimbo assinado pela AC de fora: a conferência da porta recusa. */
    FOREIGN,
    /** Segura a resposta até {@link #release()}, depois carimba normalmente. */
    SLOW
  }

  private final HttpServer server;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final DevTsa tsa;
  private final DevTsa foreign;
  private final AtomicInteger requests = new AtomicInteger();
  private volatile Mode mode = Mode.NORMAL;
  private volatile CountDownLatch release = new CountDownLatch(0);
  private volatile CountDownLatch arrived = new CountDownLatch(0);

  AnchorTsa(TestPki pki, TestPki foreignPki, Clock clock) {
    this.tsa = new DevTsa(pki.tsa(), pki.chainOf(pki.tsa()), clock);
    this.foreign = new DevTsa(foreignPki.tsa(), foreignPki.chainOf(foreignPki.tsa()), clock);
    try {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 100);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    server.setExecutor(executor);
    server.createContext("/", this::handle);
    server.start();
  }

  URI uri() {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/tsa");
  }

  void mode(Mode next) {
    mode = next;
  }

  /**
   * Passa a segurar as respostas até {@link #release()}.
   *
   * @param expected pedidos que {@link #awaitArrived} espera
   */
  void slow(int expected) {
    release = new CountDownLatch(1);
    arrived = new CountDownLatch(expected);
    mode = Mode.SLOW;
  }

  /** Espera os pedidos segurados chegarem, com teto de 30 segundos. */
  boolean awaitArrived() throws InterruptedException {
    return arrived.await(30, TimeUnit.SECONDS);
  }

  void release() {
    mode = Mode.NORMAL;
    release.countDown();
  }

  int requests() {
    return requests.get();
  }

  void reset() {
    release();
    requests.set(0);
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      byte[] body = exchange.getRequestBody().readAllBytes();
      requests.incrementAndGet();
      switch (mode) {
        case NORMAL -> send(exchange, 200, respond(tsa, body));
        case UNAVAILABLE -> send(exchange, 503, new byte[0]);
        case REJECTED -> send(exchange, 400, new byte[0]);
        case FOREIGN -> send(exchange, 200, respond(foreign, body));
        case SLOW -> {
          CountDownLatch waiting = release;
          arrived.countDown();
          try {
            waiting.await(60, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          send(exchange, 200, respond(tsa, body));
        }
      }
    }
  }

  /**
   * Uma resposta por vez: o gerador de carimbo do Bouncy Castle dentro da {@code DevTsa} guarda o
   * assinador e não é seguro para uso concorrente; dois pedidos liberados juntos saíam com a
   * assinatura corrompida.
   */
  private synchronized byte[] respond(DevTsa signer, byte[] body) {
    return signer.respond(body);
  }

  private static void send(HttpExchange exchange, int status, byte[] body) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", DevPkiHttpServer.TIMESTAMP_REPLY);
    exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    if (body.length > 0) {
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
    }
  }

  @Override
  public void close() {
    release();
    server.stop(0);
    executor.close();
  }
}
