package archfixtures.cryptoboundary.privacy;

/** Porta do KMS da isca. */
public interface KmsPort {
  byte[] unwrapDataKey(byte[] wrapped);
}
