package archfixtures.clock.envelopes;

import java.util.GregorianCalendar;
import java.util.Locale;
import java.util.TimeZone;

public class GregorianCalendarInZoneAndLocaleCaller {
  GregorianCalendar read() {
    return new GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.ROOT);
  }
}
