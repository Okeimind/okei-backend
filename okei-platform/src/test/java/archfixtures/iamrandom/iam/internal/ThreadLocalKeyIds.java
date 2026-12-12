package archfixtures.iamrandom.iam.internal;

import java.util.concurrent.ThreadLocalRandom;

public class ThreadLocalKeyIds {
  long next() {
    return ThreadLocalRandom.current().nextLong();
  }
}
