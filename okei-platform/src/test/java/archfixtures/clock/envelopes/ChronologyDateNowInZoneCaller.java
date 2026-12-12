package archfixtures.clock.envelopes;

import java.time.ZoneId;
import java.time.chrono.ChronoLocalDate;
import java.time.chrono.Chronology;

public class ChronologyDateNowInZoneCaller {
  ChronoLocalDate today(Chronology chronology, ZoneId zone) {
    return chronology.dateNow(zone);
  }
}
