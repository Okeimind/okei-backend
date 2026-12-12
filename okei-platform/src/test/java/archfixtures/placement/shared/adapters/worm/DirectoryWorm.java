package archfixtures.placement.shared.adapters.worm;

import archfixtures.placement.shared.WormPort;

/** Cumpre a regra: o adaptador em shared.adapters.worm. */
public class DirectoryWorm implements WormPort {
  @Override
  public String putIfAbsent(String key, byte[] content) {
    return "1";
  }
}
