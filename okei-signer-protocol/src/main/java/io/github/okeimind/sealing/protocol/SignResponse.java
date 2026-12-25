package io.github.okeimind.sealing.protocol;

import java.util.Arrays;
import java.util.Objects;

/**
 * Resposta do assinante: o código de resultado e, só em {@link SignResult#SIGNED}, a assinatura.
 * Nos outros resultados a assinatura é vazia. Não há texto livre nem repetição do pedido.
 */
public record SignResponse(SignResult result, byte[] signature) {

  /** Maior assinatura aceita, em bytes. Cobre RSA até 8192 bits. */
  public static final int MAX_SIGNATURE_LENGTH = 1024;

  public SignResponse {
    Objects.requireNonNull(result, "result");
    boolean signed = result == SignResult.SIGNED;
    if (signed
        ? signature.length < 1 || signature.length > MAX_SIGNATURE_LENGTH
        : signature.length != 0) {
      throw new ProtocolException(ProtocolException.Reason.INVALID_SIGNATURE_LENGTH);
    }
    signature = signature.clone();
  }

  public static SignResponse signed(byte[] signature) {
    return new SignResponse(SignResult.SIGNED, signature);
  }

  /** Resposta sem assinatura. */
  public static SignResponse refused(SignResult result) {
    return new SignResponse(result, new byte[0]);
  }

  /** Cópia da assinatura; vazia fora de {@link SignResult#SIGNED}. */
  @Override
  public byte[] signature() {
    return signature.clone();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof SignResponse that
        && result == that.result
        && Arrays.equals(signature, that.signature);
  }

  @Override
  public int hashCode() {
    return Objects.hash(result, Arrays.hashCode(signature));
  }

  @Override
  public String toString() {
    return "SignResponse[result=" + result + "]";
  }
}
