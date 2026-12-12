package io.github.okeimind.shared.adapters.tsa;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Servidor TCP cru no loopback, para respostas que um servidor HTTP comum não produz: cabeçalho sem
 * corpo, corpo cortado, um byte de cada vez, corpo sem fim.
 */
final class RawServer implements AutoCloseable {

  /** O que fazer com cada conexão, depois de lido o cabeçalho do pedido. */
  @FunctionalInterface
  interface Script {
    void run(OutputStream out, AtomicLong written) throws Exception;
  }

  private final ServerSocket socket;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  final AtomicLong written = new AtomicLong();
  private volatile boolean closed;

  RawServer(Script script) {
    try {
      socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    executor.submit(() -> {
      while (!closed) {
        Socket connection;
        try {
          connection = socket.accept();
        } catch (IOException e) {
          return null;
        }
        executor.submit(() -> {
          try (connection) {
            skipRequest(connection.getInputStream());
            script.run(connection.getOutputStream(), written);
          } catch (Exception e) {
            // o cliente desistiu da conexão
          }
          return null;
        });
      }
      return null;
    });
  }

  URI uri() {
    return URI.create("http://127.0.0.1:" + socket.getLocalPort() + "/tsa");
  }

  static void writeAscii(OutputStream out, String text) throws IOException {
    out.write(text.getBytes(StandardCharsets.US_ASCII));
    out.flush();
  }

  /** Lê o cabeçalho e o corpo do pedido (pelo Content-Length) antes de responder. */
  private static void skipRequest(InputStream in) throws IOException {
    StringBuilder header = new StringBuilder();
    while (!header.toString().endsWith("\r\n\r\n")) {
      int next = in.read();
      if (next < 0) {
        return;
      }
      header.append((char) next);
    }
    for (String line : header.toString().split("\r\n")) {
      if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
        int length = Integer.parseInt(line.substring("content-length:".length()).strip());
        in.readNBytes(length);
      }
    }
  }

  @Override
  public void close() {
    closed = true;
    try {
      socket.close();
    } catch (IOException e) {
      // nada
    }
    executor.shutdownNow();
  }
}
