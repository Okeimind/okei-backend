package io.github.okeimind.api;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Cliente HTTP por soquete cru, para o que o cliente comum não manda: corpo em pedaços, {@code
 * Content-Length} sem o corpo, {@code Content-Length} que mente. O corpo é escrito numa thread à
 * parte enquanto a resposta é lida, porque o servidor pode responder antes de o corpo terminar; a
 * resposta é lida até o fim do {@code Content-Length} dela, sem esperar o fechamento da conexão.
 */
public final class RawHttp {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final int port;

  public RawHttp(int port) {
    this.port = port;
  }

  /** Escreve o corpo no fluxo da conexão. */
  @FunctionalInterface
  public interface Body {
    void writeTo(OutputStream out) throws IOException;

    /** Sem corpo. */
    static Body none() {
      return out -> {};
    }

    /** Bytes fixos. */
    static Body of(byte[] bytes) {
      return out -> out.write(bytes);
    }

    /** Corpo em pedaços com o conteúdo dado. */
    static Body chunked(byte[] content, int chunkSize) {
      return out -> {
        for (int offset = 0; offset < content.length; offset += chunkSize) {
          int size = Math.min(chunkSize, content.length - offset);
          out.write((Integer.toHexString(size) + "\r\n").getBytes(StandardCharsets.US_ASCII));
          out.write(content, offset, size);
          out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      };
    }

    /** Corpo em pedaços ({@code Transfer-Encoding: chunked}), gerado sem montar o todo. */
    static Body chunked(long total, int chunkSize, byte fill) {
      return out -> {
        byte[] chunk = new byte[chunkSize];
        java.util.Arrays.fill(chunk, fill);
        long left = total;
        while (left > 0) {
          int size = (int) Math.min(chunkSize, left);
          out.write((Integer.toHexString(size) + "\r\n").getBytes(StandardCharsets.US_ASCII));
          out.write(chunk, 0, size);
          out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
          left -= size;
        }
        out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      };
    }
  }

  /**
   * Manda a linha, os cabeçalhos e o corpo e lê a resposta.
   *
   * @param head linha da requisição e cabeçalhos, sem a linha em branco final
   */
  public Response exchange(String head, Body body) {
    return exchange(head, body, false);
  }

  /**
   * Como {@link #exchange(String, Body)}, mas fecha o lado de escrita da conexão depois do corpo,
   * para o servidor ver o fim dos dados antes do que o {@code Content-Length} promete.
   */
  public Response exchangeAndHalfClose(String head, byte[] body) {
    return exchange(head, Body.of(body), true);
  }

  private Response exchange(String head, Body body, boolean halfClose) {
    AtomicReference<@Nullable Throwable> writeFailure = new AtomicReference<>();
    try (Socket socket = new Socket("localhost", port)) {
      socket.setSoTimeout(30_000);
      OutputStream out = socket.getOutputStream();
      out.write((head + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      Thread writer =
          Thread.ofPlatform()
              .daemon()
              .start(() -> {
                try {
                  body.writeTo(out);
                  out.flush();
                  if (halfClose) {
                    socket.shutdownOutput();
                  }
                } catch (IOException | RuntimeException error) {
                  writeFailure.set(error);
                }
              });
      Response response = read(socket.getInputStream());
      socket.close();
      writer.join(30_000);
      return response.withWriteFailure(writeFailure.get());
    } catch (IOException error) {
      throw new IllegalStateException("Raw HTTP call failed", error);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Raw HTTP call interrupted", error);
    }
  }

  private static Response read(InputStream in) throws IOException {
    ByteArrayOutputStream head = new ByteArrayOutputStream();
    int matched = 0;
    while (matched < 4) {
      int value = in.read();
      if (value < 0) {
        throw new IOException("connection closed before the end of the headers: " + head);
      }
      head.write(value);
      matched = (value == "\r\n\r\n".charAt(matched)) ? matched + 1 : (value == '\r' ? 1 : 0);
    }
    String text = head.toString(StandardCharsets.ISO_8859_1);
    Map<String, String> headers = new LinkedHashMap<>();
    String[] lines = text.split("\r\n");
    for (int index = 1; index < lines.length; index++) {
      int colon = lines[index].indexOf(':');
      if (colon > 0) {
        headers.put(
            lines[index].substring(0, colon).toLowerCase(),
            lines[index].substring(colon + 1).strip());
      }
    }
    byte[] body;
    if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
      body = readChunks(in);
    } else {
      body = in.readNBytes(Integer.parseInt(headers.getOrDefault("content-length", "0")));
    }
    return new Response(
        Integer.parseInt(lines[0].substring(9, 12)),
        headers,
        new String(body, StandardCharsets.UTF_8),
        text,
        null);
  }

  private static byte[] readChunks(InputStream in) throws IOException {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    while (true) {
      String size = readLine(in);
      int length = Integer.parseInt(size.split(";")[0].strip(), 16);
      if (length == 0) {
        readLine(in);
        return body.toByteArray();
      }
      body.write(in.readNBytes(length));
      readLine(in);
    }
  }

  private static String readLine(InputStream in) throws IOException {
    StringBuilder line = new StringBuilder();
    int value;
    while ((value = in.read()) >= 0 && value != '\n') {
      if (value != '\r') {
        line.append((char) value);
      }
    }
    return line.toString();
  }

  /** Resposta lida, e a falha da escrita do corpo, se houve. */
  public record Response(
      int status,
      Map<String, String> headers,
      String body,
      String head,
      @Nullable Throwable writeFailure) {

    Response withWriteFailure(@Nullable Throwable failure) {
      return new Response(status, headers, body, head, failure);
    }

    public @Nullable String header(String name) {
      return headers.get(name.toLowerCase());
    }

    public JsonNode json() {
      return JSON.readTree(body);
    }

    /** Corpo sem o valor do request id, para comparar respostas byte a byte. */
    public String bodyWithoutRequestId() {
      String id = header("X-Request-Id");
      return id == null ? body : body.replace(id, "<request-id>");
    }

    /** Cabeçalhos sem o request id e sem a data. */
    public Map<String, String> headersWithoutVaryingOnes() {
      Map<String, String> copy = new LinkedHashMap<>(headers);
      copy.remove("x-request-id");
      copy.remove("date");
      return copy;
    }
  }
}
