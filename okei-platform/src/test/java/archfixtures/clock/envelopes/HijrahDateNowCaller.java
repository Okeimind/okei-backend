package archfixtures.clock.envelopes;

import java.time.chrono.HijrahChronology;
import java.time.chrono.HijrahDate;

public class HijrahDateNowCaller {
  HijrahDate today() {
    return HijrahChronology.INSTANCE.dateNow();
  }
}
