package io.github.okeimind.sealing.protocol;

import java.nio.ByteBuffer;
import java.util.UUID;

/**
 * Codec do pedido, que tem sempre {@value #LENGTH} bytes: versão (1), algoritmo (1), ambiente (1),
 * {@code documentId} (16), {@code jobId} (16) e digest (32), nessa ordem, com os UUIDs em
 * big-endian.
 *
 * <p>A leitura recusa outro tamanho, outra versão, outro algoritmo e outro ambiente com {@link
 * ProtocolException}, sem repetir o conteúdo.
 */
public final class SignRequestCodec {

  /** Tamanho fixo do pedido, em bytes. */
  public static final int LENGTH = 67;

  private SignRequestCodec() {}

  public static byte[] encode(SignRequest request) {
    return ByteBuffer.allocate(LENGTH)
        .put(request.version())
        .put(request.algorithm().wireValue())
        .put(request.environment().wireValue())
        .putLong(request.documentId().getMostSignificantBits())
        .putLong(request.documentId().getLeastSignificantBits())
        .putLong(request.jobId().getMostSignificantBits())
        .putLong(request.jobId().getLeastSignificantBits())
        .put(request.digest())
        .array();
  }

  /**
   * Lê o pedido.
   *
   * @throws ProtocolException se a mensagem não é um pedido válido
   */
  public static SignRequest decode(byte[] message) {
    if (message.length != LENGTH) {
      throw new ProtocolException(ProtocolException.Reason.WRONG_LENGTH);
    }
    ByteBuffer buffer = ByteBuffer.wrap(message);
    byte version = buffer.get();
    if (version != SignRequest.VERSION) {
      throw new ProtocolException(ProtocolException.Reason.UNKNOWN_VERSION);
    }
    SealAlgorithm algorithm = SealAlgorithm.fromWire(buffer.get());
    SealEnvironment environment = SealEnvironment.fromWire(buffer.get());
    UUID documentId = new UUID(buffer.getLong(), buffer.getLong());
    UUID jobId = new UUID(buffer.getLong(), buffer.getLong());
    byte[] digest = new byte[algorithm.digestLength()];
    buffer.get(digest);
    return new SignRequest(version, algorithm, environment, documentId, jobId, digest);
  }
}
