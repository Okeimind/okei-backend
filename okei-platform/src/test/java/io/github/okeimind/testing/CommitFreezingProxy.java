package io.github.okeimind.testing;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Proxy de TCP entre a aplicação e o PostgreSQL que congela uma conexão no {@code COMMIT}. Congelar
 * o contêiner não acerta esse instante; aqui o teste escolhe se o servidor recebe o comando.
 *
 * <p>Depois de armado, o primeiro {@code COMMIT} que passa congela a conexão dele: nada mais anda
 * nela, em nenhum sentido, até alguém fechar. As outras conexões, também as novas, seguem normais,
 * para o teste ver se a aplicação volta ao banco. Só serve a conexões sem TLS.
 */
public final class CommitFreezingProxy implements AutoCloseable {

  /** O que acontece com o {@code COMMIT} que congela a conexão. */
  public enum Commit {
    /** O servidor recebe, executa e responde; a resposta se perde. */
    DELIVERED,
    /** O servidor nunca recebe. */
    LOST
  }

  /** O driver manda o comando como texto terminado em zero. */
  private static final String COMMAND = "COMMIT\0";

  private final ServerSocket server;
  private final String targetHost;
  private final int targetPort;
  private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
  private final AtomicReference<@Nullable Commit> armed = new AtomicReference<>();
  private final AtomicInteger opened = new AtomicInteger();
  private volatile CountDownLatch frozen = new CountDownLatch(1);

  public CommitFreezingProxy(String targetHost, int targetPort) throws IOException {
    this.targetHost = targetHost;
    this.targetPort = targetPort;
    this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    Thread.ofVirtual().name("commit-proxy").start(this::accept);
  }

  /**
   * URL de {@code database} pelo proxy. Sem {@code prepareThreshold=0}, o driver prepara o {@code
   * COMMIT} no primeiro uso e depois manda só o nome dele, que o proxy não reconheceria.
   */
  public String jdbcUrl(String database) {
    return "jdbc:postgresql://127.0.0.1:"
        + server.getLocalPort()
        + "/"
        + database
        + "?sslmode=disable&prepareThreshold=0";
  }

  /** O próximo {@code COMMIT} congela a conexão dele. */
  public void freezeNext(Commit commit) {
    frozen = new CountDownLatch(1);
    armed.set(commit);
  }

  /**
   * Espera o congelamento acontecer. Com {@link Commit#DELIVERED}, só depois de o servidor
   * responder que confirmou.
   */
  public boolean awaitFrozen(long seconds) throws InterruptedException {
    return frozen.await(seconds, TimeUnit.SECONDS);
  }

  /** Conexões abertas desde o começo. */
  public int connectionsOpened() {
    return opened.get();
  }

  private void accept() {
    while (!server.isClosed()) {
      try {
        Socket client = server.accept();
        opened.incrementAndGet();
        Socket target = new Socket(targetHost, targetPort);
        sockets.add(client);
        sockets.add(target);
        Link link = new Link(client, target);
        Thread.ofVirtual().start(link::fromClient);
        Thread.ofVirtual().start(link::fromServer);
      } catch (IOException closed) {
        // O proxy fechou, ou o banco não está ouvindo: a conexão do cliente cai.
      }
    }
  }

  /** As duas direções de uma conexão. */
  private final class Link {
    private final Socket client;
    private final Socket target;
    private volatile @Nullable Commit frozenBy;

    Link(Socket client, Socket target) {
      this.client = client;
      this.target = target;
    }

    void fromClient() {
      pump(
          client,
          target,
          (bytes, length) -> {
            if (frozenBy != null) {
              return false;
            }
            Commit commit = armed.get();
            if (commit != null
                && new String(bytes, 0, length, StandardCharsets.ISO_8859_1).contains(COMMAND)
                && armed.compareAndSet(commit, null)) {
              frozenBy = commit;
              if (commit == Commit.LOST) {
                frozen.countDown();
              }
              return commit == Commit.DELIVERED;
            }
            return true;
          });
    }

    void fromServer() {
      pump(
          target,
          client,
          (bytes, length) -> {
            if (frozenBy == null) {
              return true;
            }
            frozen.countDown();
            return false;
          });
    }

    private void pump(Socket from, Socket to, Gate gate) {
      byte[] buffer = new byte[16 * 1024];
      try (from;
          to) {
        InputStream in = from.getInputStream();
        OutputStream out = to.getOutputStream();
        for (int length = in.read(buffer); length >= 0; length = in.read(buffer)) {
          if (gate.passes(buffer, length)) {
            out.write(buffer, 0, length);
            out.flush();
          }
        }
      } catch (IOException closed) {
        // Um dos lados fechou: os dois fecham, e o servidor desfaz o que estava aberto.
      } finally {
        sockets.remove(from);
        sockets.remove(to);
      }
    }
  }

  @FunctionalInterface
  private interface Gate {
    boolean passes(byte[] bytes, int length);
  }

  @Override
  public void close() throws IOException {
    server.close();
    for (Socket socket : sockets) {
      socket.close();
    }
  }
}
