package io.github.okeimind.webhooks;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Proxy TCP entre a aplicação e o PostgreSQL que, quando armado, age sobre o primeiro pacote do
 * cliente com o comando {@code COMMIT}: ou não o repassa e fecha a conexão (o servidor nunca recebe
 * o {@code COMMIT}), ou o repassa, descarta a resposta do servidor e fecha a conexão (o {@code
 * COMMIT} foi executado e o cliente não sabe). Sem sono nem tempo: a ação acontece no pacote.
 */
final class CommitProxy implements AutoCloseable {

  /** O que fazer com o próximo {@code COMMIT}. */
  enum Mode {
    PASS,
    DROP_COMMIT,
    LOSE_REPLY
  }

  private static final byte[] COMMIT = "COMMIT".getBytes(StandardCharsets.US_ASCII);

  private final ServerSocket server;
  private final String targetHost;
  private final int targetPort;
  private final AtomicReference<Mode> armed = new AtomicReference<>(Mode.PASS);
  private final List<Socket> sockets = new CopyOnWriteArrayList<>();
  private final Thread acceptor;

  CommitProxy(String targetHost, int targetPort) throws IOException {
    this.targetHost = targetHost;
    this.targetPort = targetPort;
    this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    this.acceptor = Thread.ofPlatform().daemon().name("commit-proxy").start(this::accept);
  }

  int port() {
    return server.getLocalPort();
  }

  /** Arma o proxy para o próximo {@code COMMIT} de qualquer conexão. */
  void arm(Mode mode) {
    armed.set(mode);
  }

  private void accept() {
    while (!server.isClosed()) {
      try {
        Socket client = server.accept();
        Socket backend = new Socket(targetHost, targetPort);
        sockets.add(client);
        sockets.add(backend);
        Pair pair = new Pair(client, backend);
        Thread.ofPlatform().daemon().start(pair::clientToServer);
        Thread.ofPlatform().daemon().start(pair::serverToClient);
      } catch (IOException e) {
        return;
      }
    }
  }

  /** Uma conexão da aplicação e a do servidor. */
  private final class Pair {
    private final Socket client;
    private final Socket backend;
    private volatile boolean swallowReply;

    Pair(Socket client, Socket backend) {
      this.client = client;
      this.backend = backend;
    }

    void clientToServer() {
      byte[] buffer = new byte[65_536];
      try (InputStream in = client.getInputStream();
          OutputStream out = backend.getOutputStream()) {
        int read;
        while ((read = in.read(buffer)) >= 0) {
          if (contains(buffer, read, COMMIT)) {
            Mode mode = armed.getAndSet(Mode.PASS);
            if (mode == Mode.DROP_COMMIT) {
              closeBoth();
              return;
            }
            if (mode == Mode.LOSE_REPLY) {
              swallowReply = true;
            }
          }
          out.write(buffer, 0, read);
          out.flush();
        }
      } catch (IOException e) {
        closeBoth();
      }
    }

    void serverToClient() {
      byte[] buffer = new byte[65_536];
      try (InputStream in = backend.getInputStream();
          OutputStream out = client.getOutputStream()) {
        int read;
        while ((read = in.read(buffer)) >= 0) {
          if (swallowReply) {
            // A resposta do COMMIT chegou: o servidor já confirmou, e o cliente não a recebe.
            closeBoth();
            return;
          }
          out.write(buffer, 0, read);
          out.flush();
        }
      } catch (IOException e) {
        closeBoth();
      }
    }

    private void closeBoth() {
      closeQuietly(client);
      closeQuietly(backend);
    }
  }

  private static boolean contains(byte[] buffer, int length, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (buffer[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }

  private static void closeQuietly(Socket socket) {
    try {
      socket.close();
    } catch (IOException e) {
      // a conexão já caiu
    }
  }

  @Override
  public void close() throws IOException {
    server.close();
    for (Socket socket : sockets) {
      closeQuietly(socket);
    }
    acceptor.interrupt();
  }
}
