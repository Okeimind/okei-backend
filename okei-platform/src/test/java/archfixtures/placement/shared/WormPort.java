package archfixtures.placement.shared;

/** Cumpre a regra: a porta na raiz de shared. */
public interface WormPort {
  String putIfAbsent(String key, byte[] content);
}
