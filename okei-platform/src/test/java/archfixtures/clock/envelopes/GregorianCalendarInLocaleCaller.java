package archfixtures.clock.envelopes;

import java.util.GregorianCalendar;
import java.util.Locale;

public class GregorianCalendarInLocaleCaller {
  GregorianCalendar read() {
    return new GregorianCalendar(Locale.ROOT);
  }
}
