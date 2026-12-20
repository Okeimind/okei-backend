package io.github.okeimind.audit.internal;

import io.github.okeimind.shared.Jcs;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Cálculo único do hash do evento da trilha, usado pelo {@code append} e pelo verificador.
 *
 * <p>{@code hash = SHA-256(JCS(evento sem o campo hash))}, em hexadecimal minúsculo. O evento
 * hasheado é o objeto
 *
 * <pre>{@code
 * {"organization_id": "<uuid>", "account_id": "<uuid>" | null, "environment": "production",
 *  "scope": "envelope:<uuid>", "seq": 7, "prev_hash": "<hex>" | null, "type": "signer.signed",
 *  "occurred_at": "2026-12-07T17:03:22.418Z", "actor": {"type": "signer", "id": "<id>"},
 *  "on_behalf_of": "<uuid>" | null, "data": {...}}
 * }</pre>
 *
 * <p>O tenant (organização, conta e ambiente) fica no nível de cima, sempre presente, com {@code
 * null} só onde a linha guarda nulo: o mesmo conteúdo em duas contas ou em dois ambientes dá hashes
 * diferentes, e um escopo movido para outra conta deixa de recalcular. {@code occurred_at} sai em
 * UTC com milissegundos.
 */
public final class EventHash {

  private static final DateTimeFormatter OCCURRED_AT =
      DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private EventHash() {}

  /** Hash do evento em hexadecimal minúsculo. */
  public static String of(HashedEvent event) {
    return sha256Hex(Jcs.canonicalize(body(event)));
  }

  /** O evento sem o hash, como objeto JSON pronto para a JCS. */
  public static Map<String, @Nullable Object> body(HashedEvent event) {
    Map<String, @Nullable Object> actor = new LinkedHashMap<>();
    actor.put("type", event.actorType().value());
    actor.put("id", event.actorId());

    Map<String, @Nullable Object> body = new LinkedHashMap<>();
    body.put("organization_id", event.organizationId().toString());
    body.put("account_id", text(event.accountId()));
    body.put("environment", event.environment());
    body.put("scope", event.scope().opaque());
    body.put("seq", event.seq());
    body.put("prev_hash", event.prevHash());
    body.put("type", event.type());
    body.put("occurred_at", formatInstant(event.occurredAt()));
    body.put("actor", actor);
    body.put("on_behalf_of", text(event.onBehalfOf()));
    body.put("data", event.data());
    return body;
  }

  /** Instante em UTC com milissegundos, como entra no hash. */
  public static String formatInstant(Instant instant) {
    return OCCURRED_AT.format(instant);
  }

  static String sha256Hex(byte[] bytes) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
      return java.util.HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  private static @Nullable String text(@Nullable UUID value) {
    return value == null ? null : value.toString();
  }

  /** Texto UTF-8 da forma canônica, para conferência externa. */
  public static String canonicalText(HashedEvent event) {
    return new String(Jcs.canonicalize(body(event)), StandardCharsets.UTF_8);
  }
}
