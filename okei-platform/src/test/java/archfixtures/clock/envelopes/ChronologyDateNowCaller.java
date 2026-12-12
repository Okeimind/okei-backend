package archfixtures.clock.envelopes;

import java.time.chrono.ChronoLocalDate;
import java.time.chrono.Chronology;

public class ChronologyDateNowCaller {
  ChronoLocalDate today(Chronology chronology) {
    return chronology.dateNow();
  }
}
