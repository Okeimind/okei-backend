package archfixtures.placement.audit;

/** Isca: outra porta da WORM, fora de shared. */
public interface WormPort {
  String putIfAbsent(String key, byte[] content);
}
