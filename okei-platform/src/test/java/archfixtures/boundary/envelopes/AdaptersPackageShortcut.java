package archfixtures.boundary.envelopes;

import archfixtures.boundary.audit.adapters.tsa.TsaAnchorAdapter;

/** Isca: usa uma classe de um subpacote de {@code audit}. */
public class AdaptersPackageShortcut {

  private final TsaAnchorAdapter adapter = new TsaAnchorAdapter();
}
