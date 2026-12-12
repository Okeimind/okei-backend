package archfixtures.clock.envelopes;

import java.time.Instant;

public class InstantNowCaller {
  Instant read() {
    return Instant.now();
  }
}
