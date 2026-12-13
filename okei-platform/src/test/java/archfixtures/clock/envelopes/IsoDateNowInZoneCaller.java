package archfixtures.clock.envelopes;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.chrono.IsoChronology;

public class IsoDateNowInZoneCaller {
  LocalDate today() {
    return IsoChronology.INSTANCE.dateNow(ZoneOffset.UTC);
  }
}
