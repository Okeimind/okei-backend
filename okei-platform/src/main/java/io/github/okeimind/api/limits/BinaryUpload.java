package io.github.okeimind.api.limits;

import org.springframework.util.unit.DataSize;

/**
 * Operação da {@code /v1} que recebe corpo binário.
 *
 * @param method método HTTP, em maiúsculas
 * @param path padrão do caminho como o controller o registra, por exemplo {@code /v1/caminho/{id}}
 * @param limit teto do corpo da operação
 */
public record BinaryUpload(String method, String path, DataSize limit) {

  public BinaryUpload {
    if (!method.matches("[A-Z]+")) {
      throw new IllegalArgumentException("method must be an upper case HTTP method: " + method);
    }
    if (!path.startsWith("/")) {
      throw new IllegalArgumentException("path must start with a slash: " + path);
    }
    if (limit.toBytes() < 1) {
      throw new IllegalArgumentException("limit must be positive: " + method + " " + path);
    }
  }

  /** Método e caminho, como {@code POST /v1/caminho/{id}}. */
  public String route() {
    return method + " " + path;
  }
}
