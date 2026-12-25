package io.github.okeimind.sealing.signer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketImpl;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.net.ServerSocketFactory;

/** Servidores cujas conexões usam o {@link Socket} do teste, criado sem implementação. */
final class TestListeners extends ServerSocketFactory {

  private final Supplier<Socket> sockets;
  private final CountDownLatch closed = new CountDownLatch(1);

  TestListeners(Supplier<Socket> sockets) {
    this.sockets = sockets;
  }

  /** Conexões comuns; serve para saber quando a porta fechou. */
  TestListeners() {
    this(TestListeners::plain);
  }

  private static Socket plain() {
    try {
      return new Socket((SocketImpl) null) {};
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Espera a porta fechar. */
  void awaitClosed() {
    try {
      if (!closed.await(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("the listener was not closed");
      }
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public ServerSocket createServerSocket() throws IOException {
    return new ServerSocket() {
      @Override
      public Socket accept() throws IOException {
        Socket socket = sockets.get();
        implAccept(socket);
        return socket;
      }

      @Override
      public void close() throws IOException {
        super.close();
        closed.countDown();
      }
    };
  }

  @Override
  public ServerSocket createServerSocket(int port) {
    throw new UnsupportedOperationException();
  }

  @Override
  public ServerSocket createServerSocket(int port, int backlog) {
    throw new UnsupportedOperationException();
  }

  @Override
  public ServerSocket createServerSocket(int port, int backlog, InetAddress address) {
    throw new UnsupportedOperationException();
  }
}
