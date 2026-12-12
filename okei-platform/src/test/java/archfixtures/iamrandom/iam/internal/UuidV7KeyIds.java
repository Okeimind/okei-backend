package archfixtures.iamrandom.iam.internal;

import archfixtures.iamrandom.shared.UuidV7Generator;

public class UuidV7KeyIds {
  private final UuidV7Generator ids = new UuidV7Generator();

  String next() {
    return ids.next().toString();
  }
}
