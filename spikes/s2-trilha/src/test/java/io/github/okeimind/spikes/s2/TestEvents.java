package io.github.okeimind.spikes.s2;

import io.github.okeimind.spikes.s2.trail.TenantRef;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Dados de teste gerados por código: tenants, escopos e conteúdo de evento sem dado pessoal. */
public final class TestEvents {

  private TestEvents() {}

  public static TenantRef newTenant() {
    return TenantRef.production(UUID.randomUUID(), UUID.randomUUID());
  }

  /** Outra conta da mesma organização. */
  public static TenantRef siblingOf(TenantRef tenant) {
    return TenantRef.production(tenant.organizationId(), UUID.randomUUID());
  }

  public static String newEnvelopeScope() {
    return "envelope:" + UUID.randomUUID();
  }

  /** Conteúdo ilustrativo de um evento de assinatura, com um número de ordem do teste. */
  public static Map<String, @Nullable Object> signedData(long n) {
    Map<String, @Nullable Object> data = new LinkedHashMap<>();
    data.put("n", n);
    data.put("geo", "not_required");
    data.put("evidence", List.of(Map.of("type", "otp", "verified", true)));
    data.put("consent_version", "2026-12-01");
    data.put("on_behalf_of", null);
    return data;
  }
}
