package io.github.okeimind.sealing.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * Codec da resposta. Uma recusa tem 1 byte, o código. Uma assinatura tem o código (1), o tamanho da
 * assinatura (2, big-endian, de 1 a {@value SignResponse#MAX_SIGNATURE_LENGTH}) e a assinatura.
 *
 * <p>A leitura confere o tamanho declarado antes de reservar memória ou ler a assinatura.
 */
public final class SignResponseCodec {

  /** Maior resposta possível, em bytes. */
  public static final int MAX_LENGTH = 3 + SignResponse.MAX_SIGNATURE_LENGTH;

  private SignResponseCodec() {}

  public static byte[] encode(SignResponse response) {
    if (response.result() != SignResult.SIGNED) {
      return new byte[] {response.result().wireValue()};
    }
    byte[] signature = response.signature();
    return ByteBuffer.allocate(3 + signature.length)
        .put(response.result().wireValue())
        .putShort((short) signature.length)
        .put(signature)
        .array();
  }

  /**
   * Lê uma resposta de uma mensagem completa.
   *
   * @throws ProtocolException se a mensagem não é uma resposta válida ou se sobram bytes
   */
  public static SignResponse decode(byte[] message) {
    ByteBuffer buffer = ByteBuffer.wrap(message);
    if (!buffer.hasRemaining()) {
      throw new ProtocolException(ProtocolException.Reason.WRONG_LENGTH);
    }
    SignResult result = SignResult.fromWire(buffer.get());
    if (result != SignResult.SIGNED) {
      requireRemaining(buffer, 0);
      return SignResponse.refused(result);
    }
    if (buffer.remaining() < Short.BYTES) {
      throw new ProtocolException(ProtocolException.Reason.WRONG_LENGTH);
    }
    int length = requireSignatureLength(Short.toUnsignedInt(buffer.getShort()));
    requireRemaining(buffer, length);
    byte[] signature = new byte[length];
    buffer.get(signature);
    return SignResponse.signed(signature);
  }

  /**
   * Lê uma resposta do fluxo, sem ler além dela.
   *
   * @throws ProtocolException se a resposta não é válida ou se o fluxo acaba antes do fim dela
   */
  public static SignResponse read(InputStream in) throws IOException {
    SignResult result = SignResult.fromWire(readExactly(in, 1)[0]);
    if (result != SignResult.SIGNED) {
      return SignResponse.refused(result);
    }
    int declared = Short.toUnsignedInt(ByteBuffer.wrap(readExactly(in, Short.BYTES)).getShort());
    return SignResponse.signed(readExactly(in, requireSignatureLength(declared)));
  }

  private static byte[] readExactly(InputStream in, int length) throws IOException {
    byte[] bytes = in.readNBytes(length);
    if (bytes.length != length) {
      throw new ProtocolException(ProtocolException.Reason.WRONG_LENGTH);
    }
    return bytes;
  }

  private static int requireSignatureLength(int length) {
    if (length < 1 || length > SignResponse.MAX_SIGNATURE_LENGTH) {
      throw new ProtocolException(ProtocolException.Reason.INVALID_SIGNATURE_LENGTH);
    }
    return length;
  }

  private static void requireRemaining(ByteBuffer buffer, int expected) {
    if (buffer.remaining() != expected) {
      throw new ProtocolException(ProtocolException.Reason.WRONG_LENGTH);
    }
  }
}
