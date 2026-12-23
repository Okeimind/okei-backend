package archfixtures.boundary.envelopes;

import archfixtures.boundary.api.paging.internal.KeysetCore;

/** Isca: usa um pacote abaixo do subpacote público da paginação. */
public class PagingInternalShortcut {
  public String where() {
    return new KeysetCore().where();
  }
}
