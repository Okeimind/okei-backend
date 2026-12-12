package archfixtures.iamrandom.iam.internal;

import java.util.random.RandomGenerator;

public class DefaultGeneratorKeyIds {
  long next() {
    return RandomGenerator.getDefault().nextLong();
  }
}
