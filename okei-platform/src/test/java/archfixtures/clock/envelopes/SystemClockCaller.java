package archfixtures.clock.envelopes;

import java.time.Clock;

public class SystemClockCaller {
  Clock clock() {
    return Clock.systemDefaultZone();
  }
}
