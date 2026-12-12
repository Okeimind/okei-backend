package archfixtures.boundary.envelopes;

import archfixtures.boundary.audit.QueueAnchorAdapter;

/** Isca: usa um adaptador de {@code audit} que está na raiz do pacote. */
public class AdapterShortcut {

  private final QueueAnchorAdapter adapter = new QueueAnchorAdapter();
}
