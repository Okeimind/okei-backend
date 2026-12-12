package archfixtures.clock.shared;

import java.time.Clock;

public class ServerClock {
  Clock clock() {
    return Clock.systemUTC();
  }
}
