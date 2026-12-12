package archfixtures.placement.audit.adapters.worm;

import archfixtures.placement.shared.WormPort;

/** Isca: adaptador da porta de shared fora de shared.adapters.worm. */
public class AuditWorm implements WormPort {
  @Override
  public String putIfAbsent(String key, byte[] content) {
    return "1";
  }
}
