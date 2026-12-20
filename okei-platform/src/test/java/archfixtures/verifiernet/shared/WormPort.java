package archfixtures.verifiernet.shared;

/** Imita a porta da WORM, que o verificador não pode alcançar. */
public interface WormPort {
  byte[] read(String key, String versionId);
}
