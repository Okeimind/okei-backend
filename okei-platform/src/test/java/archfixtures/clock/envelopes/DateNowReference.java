package archfixtures.clock.envelopes;

import java.time.LocalDate;
import java.time.chrono.IsoChronology;
import java.util.function.Supplier;

public class DateNowReference {
  Supplier<LocalDate> reader() {
    return IsoChronology.INSTANCE::dateNow;
  }
}
