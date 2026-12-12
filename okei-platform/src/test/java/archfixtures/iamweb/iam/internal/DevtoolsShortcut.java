package archfixtures.iamweb.iam.internal;

import archfixtures.iamweb.devtools.TestPki;

public class DevtoolsShortcut {
  Object pki() {
    return new TestPki();
  }
}
