package archfixtures.validatordeps.shared;

/** Imita a porta da WORM, que o validator não pode alcançar. */
public interface WormPort {
  String putIfAbsent(String key, byte[] content);
}
