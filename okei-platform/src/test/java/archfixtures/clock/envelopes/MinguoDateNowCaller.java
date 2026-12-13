package archfixtures.clock.envelopes;

import java.time.chrono.MinguoChronology;
import java.time.chrono.MinguoDate;

public class MinguoDateNowCaller {
  MinguoDate today() {
    return MinguoChronology.INSTANCE.dateNow();
  }
}
