package io.github.okeimind.spikes.s2.trail;

import io.github.okeimind.spikes.s2.jcs.Jcs;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Evento da trilha, como gravado.
 *
 * <p>O hash é {@code SHA-256(JCS(evento sem o campo hash))}, em hexadecimal minúsculo. O evento sem
 * o hash é o objeto JSON
 *
 * <pre>{@code
 * {"data": {...}, "occurred_at": "2026-12-07T17:03:22.418Z", "prev_hash": "<hex>" | null,
 *  "scope": "envelope:<id>", "seq": 7, "type": "signer.signed"}
 * }</pre>
 *
 * <p>{@code prev_hash} é {@code null} no primeiro evento do escopo. {@code occurred_at} sai em UTC
 * com milissegundos; o instante é truncado em milissegundos na criação, para o texto ser função do
 * valor gravado no banco.
 *
 * @param prevHash hash do evento anterior do escopo, {@code null} quando {@code seq} é 1
 * @param data conteúdo do evento, nos tipos aceitos por {@link Jcs}
 * @param hash hash gravado; para conferir, compare com {@link #recomputeHash()}
 */
public record AuditEvent(
    String scope,
    long seq,
    @Nullable String prevHash,
    String type,
    Instant occurredAt,
    Map<String, @Nullable Object> data,
    String hash) {

  private static final DateTimeFormatter OCCURRED_AT =
      DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  public AuditEvent {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(occurredAt, "occurredAt");
    Objects.requireNonNull(data, "data");
    Objects.requireNonNull(hash, "hash");
  }

  /** Monta o próximo evento do escopo e calcula o hash. */
  public static AuditEvent create(
      String scope,
      long seq,
      @Nullable String prevHash,
      String type,
      Instant occurredAt,
      Map<String, @Nullable Object> data) {
    if (seq < 1 || seq > Jcs.MAX_SAFE_INTEGER) {
      throw new IllegalArgumentException("seq out of range");
    }
    if ((seq == 1) != (prevHash == null)) {
      throw new IllegalArgumentException("prev_hash must be null exactly on the first event");
    }
    Instant truncated = occurredAt.truncatedTo(ChronoUnit.MILLIS);
    String hash = hashOf(scope, seq, prevHash, type, truncated, data);
    return new AuditEvent(scope, seq, prevHash, type, truncated, data, hash);
  }

  /** O evento sem o campo {@code hash}, como objeto JSON. */
  public Map<String, @Nullable Object> withoutHash() {
    return bodyOf(scope, seq, prevHash, type, occurredAt, data);
  }

  /** Forma canônica JCS do evento sem o hash, em UTF-8. */
  public byte[] canonicalBody() {
    return Jcs.canonicalize(withoutHash());
  }

  /** Hash recalculado a partir dos campos, independente do hash gravado. */
  public String recomputeHash() {
    return Sha256.hex(canonicalBody());
  }

  public static String formatInstant(Instant instant) {
    return OCCURRED_AT.format(instant);
  }

  private static String hashOf(
      String scope,
      long seq,
      @Nullable String prevHash,
      String type,
      Instant occurredAt,
      Map<String, @Nullable Object> data) {
    return Sha256.hex(Jcs.canonicalize(bodyOf(scope, seq, prevHash, type, occurredAt, data)));
  }

  private static Map<String, @Nullable Object> bodyOf(
      String scope,
      long seq,
      @Nullable String prevHash,
      String type,
      Instant occurredAt,
      Map<String, @Nullable Object> data) {
    Map<String, @Nullable Object> body = new LinkedHashMap<>();
    body.put("scope", scope);
    body.put("seq", seq);
    body.put("prev_hash", prevHash);
    body.put("type", type);
    body.put("occurred_at", formatInstant(occurredAt));
    body.put("data", data);
    return body;
  }
}
