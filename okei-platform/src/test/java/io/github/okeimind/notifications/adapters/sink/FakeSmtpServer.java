package io.github.okeimind.notifications.adapters.sink;

import io.github.okeimind.notifications.adapters.sink.SmtpSink.SmtpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Servidor SMTP mínimo em {@code 127.0.0.1}, que guarda cada linha recebida. A resposta ao
 * destinatário é a do teste e repete o endereço, como fazem os servidores reais. O servidor de
 * {@link #startSilentOnQuit()} aceita a mensagem e não responde ao {@code QUIT}.
 */
public final class FakeSmtpServer implements AutoCloseable {

  /** O que o servidor responde a {@code RCPT}. */
  public enum Recipient {
    ACCEPTED("250 2.1.5 %s ok"),
    REFUSED("550 5.1.1 %s unknown user"),
    BUSY("450 4.2.1 %s try again later");

    private final String reply;

    Recipient(String reply) {
      this.reply = reply;
    }
  }

  private final ServerSocket server;
  private final Recipient recipient;
  private final boolean answersQuit;
  private final List<String> received = new CopyOnWriteArrayList<>();
  private final List<String> replies = new CopyOnWriteArrayList<>();

  private FakeSmtpServer(Recipient recipient, boolean answersQuit) throws IOException {
    this.recipient = recipient;
    this.answersQuit = answersQuit;
    this.server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
    Thread.ofVirtual().start(this::accept);
  }

  public static FakeSmtpServer start(Recipient recipient) throws IOException {
    return new FakeSmtpServer(recipient, true);
  }

  static FakeSmtpServer startSilentOnQuit() throws IOException {
    return new FakeSmtpServer(Recipient.ACCEPTED, false);
  }

  /** Porta em que nada escuta: acabou de ser fechada. */
  public static int closedPort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      return socket.getLocalPort();
    }
  }

  public int port() {
    return server.getLocalPort();
  }

  SmtpServer address() {
    return new SmtpServer("127.0.0.1", port());
  }

  /** Tudo o que o cliente mandou, comandos e texto. */
  public String received() {
    return String.join("\n", received);
  }

  /** Tudo o que o servidor respondeu. */
  public String replies() {
    return String.join("\n", replies);
  }

  private void accept() {
    while (!server.isClosed()) {
      try (Socket client = server.accept()) {
        serve(client);
      } catch (IOException e) {
        // O cliente saiu ou o teste fechou o servidor.
      }
    }
  }

  private void serve(Socket client) throws IOException {
    var in =
        new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
    OutputStream out = client.getOutputStream();
    reply(out, "220 fake.test ready");
    boolean inText = false;
    for (String line = in.readLine(); line != null; line = in.readLine()) {
      received.add(line);
      String command = line.toUpperCase(Locale.ROOT);
      if (inText) {
        if (line.equals(".")) {
          inText = false;
          reply(out, "250 2.0.0 queued");
        }
      } else if (command.startsWith("RCPT TO:")) {
        reply(out, recipient.reply.formatted(line.substring("RCPT TO:".length())));
      } else if (command.equals("DATA")) {
        inText = true;
        reply(out, "354 go ahead");
      } else if (command.equals("QUIT")) {
        if (answersQuit) {
          reply(out, "221 bye");
          return;
        }
        // Calado, com a conexão aberta: só o cliente a fecha.
      } else {
        reply(out, "250 ok");
      }
    }
  }

  private void reply(OutputStream out, String line) throws IOException {
    replies.add(line);
    out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
    out.flush();
  }

  @Override
  public void close() throws IOException {
    server.close();
  }
}
