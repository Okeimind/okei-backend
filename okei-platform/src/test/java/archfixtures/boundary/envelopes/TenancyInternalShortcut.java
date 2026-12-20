package archfixtures.boundary.envelopes;

import archfixtures.boundary.tenancy.internal.ScopeOpener;

public class TenancyInternalShortcut {

  public void open(ScopeOpener opener) {
    opener.open();
  }
}
