package io.github.okeimind.api.paging;

import io.github.okeimind.tenancy.TenantScope;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Ligação do cursor: o SHA-256 do ambiente, do tipo e do id do dono (a conta do escopo {@code
 * account} ou a organização do escopo {@code org}), do recurso listado, da direção, dos filtros
 * normalizados (por nome, e os valores de filtro repetível em ordem) e das variáveis de caminho da
 * rota (por nome), como o id do pai numa listagem aninhada. Cada campo entra com o tamanho na
 * frente, para dois conjuntos diferentes nunca darem a mesma sequência de bytes. A ligação não vai
 * no cursor: ela entra no HMAC, e o servidor a recalcula a cada página com a requisição corrente. O
 * {@code limit} fica de fora, e pode mudar entre páginas.
 */
final class CursorBinding {

  private static final String DOMAIN = "okei.paging.cursor-binding.v1";

  private CursorBinding() {}

  static byte[] of(
      TenantScope scope,
      ListingDeclaration listing,
      Direction direction,
      Map<String, List<String>> filters) {
    return of(scope, listing, direction, filters, Map.of());
  }

  static byte[] of(
      TenantScope scope,
      ListingDeclaration listing,
      Direction direction,
      Map<String, List<String>> filters,
      Map<String, String> pathVariables) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    field(out, DOMAIN);
    field(out, scope.environment());
    UUID owner;
    if (scope.level() == TenantScope.Level.ACCOUNT) {
      field(out, "account");
      owner = java.util.Objects.requireNonNull(scope.accountId());
    } else {
      field(out, "organization");
      owner = scope.organizationId();
    }
    field(out, owner.toString());
    field(out, listing.resource());
    field(out, direction.name());
    Map<String, List<String>> sorted = new TreeMap<>(filters);
    field(out, Integer.toString(sorted.size()));
    sorted.forEach((name, values) -> {
      List<String> normalized = new ArrayList<>(values);
      if (listing
          .filter(name)
          .map(ListingDeclaration.FilterDeclaration::repeatable)
          .orElse(false)) {
        normalized.sort(null);
      }
      field(out, name);
      field(out, Integer.toString(normalized.size()));
      normalized.forEach(value -> field(out, value));
    });
    Map<String, String> path = new TreeMap<>(pathVariables);
    field(out, Integer.toString(path.size()));
    path.forEach((name, value) -> {
      field(out, name);
      field(out, value);
    });
    return sha256(out.toByteArray());
  }

  private static void field(ByteArrayOutputStream out, String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    out.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
    out.writeBytes(bytes);
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException missing) {
      throw new IllegalStateException("SHA-256 is not available", missing);
    }
  }
}
