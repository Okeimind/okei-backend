package archfixtures.iamrandom.iam.internal;

import java.util.Random;

public class RandomKeyIds {
  private final Random random = new Random();

  long next() {
    return random.nextLong();
  }
}
