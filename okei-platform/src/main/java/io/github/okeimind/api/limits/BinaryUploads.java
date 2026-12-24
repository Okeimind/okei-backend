package io.github.okeimind.api.limits;

import java.util.List;

/**
 * Lista única das operações binárias. O {@link RequestBodyLimitFilter}, a regra de build do corpo e
 * a subida do papel {@code api} leem esta mesma lista; a de produção é {@link
 * RequestBodyLimitFilter#BINARY_UPLOADS}.
 */
public record BinaryUploads(List<BinaryUpload> operations) {

  public BinaryUploads {
    operations = List.copyOf(operations);
  }

  /** A rota, no formato de {@link BinaryUpload#route()}, está na lista. */
  public boolean contains(String route) {
    return operations.stream().anyMatch(operation -> operation.route().equals(route));
  }
}
