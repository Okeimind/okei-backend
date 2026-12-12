package archfixtures.iamrandom.iam.internal;

import java.util.SplittableRandom;

public class SplittableKeyIds {
  long next() {
    return new SplittableRandom().nextLong();
  }
}
