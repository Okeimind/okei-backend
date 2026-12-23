package io.github.okeimind.api.security;

import io.github.okeimind.api.ratelimit.RateLimitHeaders;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Chamadas HTTP reais ao servidor do teste. */
final class ApiHttp {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final int port;
  private final HttpClient client = HttpClient.newHttpClient();

  ApiHttp(int port) {
    this.port = port;
  }

  HttpResponse<String> get(String path, @Nullable String authorization) {
    return send("GET", path, authorization == null ? Map.of() : auth(authorization), null);
  }

  HttpResponse<String> post(String path, @Nullable String authorization, String json) {
    Map<String, String> headers =
        new TreeMap<>(authorization == null ? Map.of() : auth(authorization));
    headers.put("Content-Type", "application/json");
    return send("POST", path, headers, json);
  }

  HttpResponse<String> send(
      String method, String path, Map<String, String> headers, @Nullable String body) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
    headers.forEach(builder::header);
    try {
      return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    } catch (IOException error) {
      throw new IllegalStateException("HTTP call failed", error);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("HTTP call interrupted", error);
    }
  }

  /**
   * Requisição escrita direto no socket, para o que o {@code HttpClient} recusa montar: caminho com
   * {@code ..}, cabeçalho repetido ou quebra de linha. Devolve a resposta inteira, com a linha de
   * status e os cabeçalhos.
   */
  String raw(String method, String target, String... headerLines) {
    StringBuilder request =
        new StringBuilder(method)
            .append(' ')
            .append(target)
            .append(" HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n");
    for (String line : headerLines) {
      request.append(line).append("\r\n");
    }
    if (method.equals("POST")) {
      request.append("Content-Length: 0\r\n");
    }
    request.append("\r\n");
    try (Socket socket = new Socket("localhost", port)) {
      socket.setSoTimeout(10_000);
      OutputStream out = socket.getOutputStream();
      out.write(request.toString().getBytes(StandardCharsets.UTF_8));
      out.flush();
      return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException error) {
      throw new IllegalStateException("Raw HTTP call failed", error);
    }
  }

  static Map<String, String> auth(String authorization) {
    return Map.of("Authorization", authorization);
  }

  static JsonNode json(HttpResponse<String> response) {
    return JSON.readTree(response.body());
  }

  static JsonNode json(String body) {
    return JSON.readTree(body);
  }

  /** Corpo sem o request id, para comparar respostas byte a byte. */
  static String bodyWithoutRequestId(HttpResponse<String> response) {
    String requestId = response.headers().firstValue("X-Request-Id").orElse("");
    return response.body().replace(requestId, "<request-id>");
  }

  /** Cabeçalhos sem o request id, sem a data e sem as fichas restantes do limite. */
  static Map<String, java.util.List<String>> headersWithoutRequestId(
      HttpResponse<String> response) {
    Map<String, java.util.List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    headers.putAll(response.headers().map());
    headers.remove("X-Request-Id");
    headers.remove("Date");
    // Fichas restantes e espera dependem só do que a credencial já consumiu, não do recurso.
    headers.remove(RateLimitHeaders.REMAINING);
    headers.remove(RateLimitHeaders.RESET);
    return headers;
  }
}
