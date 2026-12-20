package archfixtures.keymaterial.privacy;

/** Porta do KMS da isca. */
public interface KmsPort {
  GeneratedDataKey generateDataKey(byte[] context);
}
