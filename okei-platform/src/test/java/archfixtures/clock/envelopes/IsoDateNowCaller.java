package archfixtures.clock.envelopes;

import java.time.LocalDate;
import java.time.chrono.IsoChronology;

public class IsoDateNowCaller {
  LocalDate today() {
    return IsoChronology.INSTANCE.dateNow();
  }
}
