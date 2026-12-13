package archfixtures.clock.envelopes;

import java.time.chrono.ThaiBuddhistChronology;
import java.time.chrono.ThaiBuddhistDate;

public class ThaiBuddhistDateNowCaller {
  ThaiBuddhistDate today() {
    return ThaiBuddhistChronology.INSTANCE.dateNow();
  }
}
