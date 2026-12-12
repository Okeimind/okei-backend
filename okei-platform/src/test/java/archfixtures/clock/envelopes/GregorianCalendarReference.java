package archfixtures.clock.envelopes;

import java.util.GregorianCalendar;
import java.util.function.Supplier;

public class GregorianCalendarReference {
  Supplier<GregorianCalendar> reader() {
    return GregorianCalendar::new;
  }
}
