package archfixtures.iamrandom.envelopes;

import java.util.Random;

public class EnvelopeSampler {
  int sample() {
    return new Random().nextInt(100);
  }
}
