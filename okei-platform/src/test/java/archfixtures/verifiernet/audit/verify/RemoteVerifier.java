package archfixtures.verifiernet.audit.verify;

import archfixtures.verifiernet.audit.internal.RemoteLookup;

/** Isca: chega à rede em dois saltos. */
public class RemoteVerifier {

  private final RemoteLookup lookup = new RemoteLookup();

  public Object fetch(String url) throws Exception {
    return lookup.fetch(url);
  }
}
