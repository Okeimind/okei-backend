package io.github.okeimind.api.paging;

import java.nio.ByteBuffer;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Formato do cursor, versão 1, em base64url sem preenchimento (76 caracteres):
 *
 * <pre>
 * versão (1 byte) | created_at em microssegundos desde a época (8 bytes) | id (16 bytes)
 *   | HMAC-SHA256(chave, versão | created_at | id | ligação) (32 bytes)
 * </pre>
 *
 * <p>A ligação ({@link CursorBinding}) não vai no cursor: o servidor a recalcula com a requisição
 * corrente, e um cursor de outro dono, de outra listagem, de outro filtro ou de outra direção não
 * confere. A marca é comparada em tempo constante ({@link MessageDigest#isEqual}). Texto com mais
 * de {@link #MAX_LENGTH} caracteres é recusado antes de decodificar. Toda recusa é a mesma {@link
 * InvalidCursorException}, sem o cursor recebido.
 */
final class CursorCodec {

  static final byte VERSION = 1;

  /** Tamanho máximo do texto do cursor, conferido antes de qualquer decodificação. */
  static final int MAX_LENGTH = 512;

  private static final String ALGORITHM = "HmacSHA256";
  private static final int CONTENT_LENGTH = 1 + Long.BYTES + 16;
  private static final int TAG_LENGTH = 32;
  private static final int LENGTH = CONTENT_LENGTH + TAG_LENGTH;
  private static final Pattern BASE64URL = Pattern.compile("[A-Za-z0-9_-]+");

  private final SecretKeySpec key;
  private final Function<String, byte[]> base64;

  CursorCodec(byte[] key) {
    this(key, Base64.getUrlDecoder()::decode);
  }

  /** Com o decodificador de base64url dado; o teste usa um que conta as chamadas. */
  CursorCodec(byte[] key, Function<String, byte[]> base64) {
    this.key = new SecretKeySpec(key.clone(), ALGORITHM);
    this.base64 = base64;
  }

  String encode(PagePosition position, byte[] binding) {
    byte[] content = content(VERSION, position);
    byte[] cursor = ByteBuffer.allocate(LENGTH).put(content).put(tag(content, binding)).array();
    return Base64.getUrlEncoder().withoutPadding().encodeToString(cursor);
  }

  PagePosition decode(String text, byte[] binding) {
    if (text.isEmpty() || text.length() > MAX_LENGTH || !BASE64URL.matcher(text).matches()) {
      throw new InvalidCursorException();
    }
    byte[] cursor;
    try {
      cursor = base64.apply(text);
    } catch (IllegalArgumentException invalid) {
      throw new InvalidCursorException();
    }
    if (cursor.length != LENGTH) {
      throw new InvalidCursorException();
    }
    byte[] content = Arrays.copyOfRange(cursor, 0, CONTENT_LENGTH);
    byte[] presented = Arrays.copyOfRange(cursor, CONTENT_LENGTH, LENGTH);
    if (!MessageDigest.isEqual(tag(content, binding), presented) || content[0] != VERSION) {
      throw new InvalidCursorException();
    }
    ByteBuffer buffer = ByteBuffer.wrap(content, 1, CONTENT_LENGTH - 1);
    long micros = buffer.getLong();
    UUID id = new UUID(buffer.getLong(), buffer.getLong());
    try {
      return new PagePosition(
          Instant.ofEpochSecond(
              Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1_000L),
          id);
    } catch (RuntimeException outOfRange) {
      throw new InvalidCursorException();
    }
  }

  private static byte[] content(byte version, PagePosition position) {
    Instant at = position.createdAt();
    long micros =
        Math.addExact(Math.multiplyExact(at.getEpochSecond(), 1_000_000L), at.getNano() / 1_000L);
    return ByteBuffer.allocate(CONTENT_LENGTH)
        .put(version)
        .putLong(micros)
        .putLong(position.id().getMostSignificantBits())
        .putLong(position.id().getLeastSignificantBits())
        .array();
  }

  private byte[] tag(byte[] content, byte[] binding) {
    try {
      Mac mac = Mac.getInstance(ALGORITHM);
      mac.init(key);
      mac.update(content);
      mac.update(binding);
      return mac.doFinal();
    } catch (NoSuchAlgorithmException | InvalidKeyException unavailable) {
      throw new IllegalStateException("HMAC-SHA256 is not available", unavailable);
    }
  }
}
