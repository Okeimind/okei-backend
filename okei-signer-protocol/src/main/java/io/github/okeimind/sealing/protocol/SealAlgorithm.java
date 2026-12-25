package io.github.okeimind.sealing.protocol;

/** Algoritmo pedido ao assinante. Cada valor fixa o tamanho do digest. */
public enum SealAlgorithm {
  /** RSA PKCS#1 v1.5 com SHA-256. */
  RSA_PKCS1_SHA256((byte) 1, 32);

  private final byte wireValue;
  private final int digestLength;

  SealAlgorithm(byte wireValue, int digestLength) {
    this.wireValue = wireValue;
    this.digestLength = digestLength;
  }

  /** Byte do campo de algoritmo no pedido. */
  public byte wireValue() {
    return wireValue;
  }

  /** Tamanho exato do digest, em bytes. */
  public int digestLength() {
    return digestLength;
  }

  static SealAlgorithm fromWire(byte value) {
    for (SealAlgorithm algorithm : values()) {
      if (algorithm.wireValue == value) {
        return algorithm;
      }
    }
    throw new ProtocolException(ProtocolException.Reason.UNKNOWN_ALGORITHM);
  }
}
