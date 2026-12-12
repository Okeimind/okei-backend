package archfixtures.clock.envelopes;

import java.util.GregorianCalendar;
import java.util.TimeZone;

public class GregorianCalendarInZoneCaller {
  GregorianCalendar read() {
    return new GregorianCalendar(TimeZone.getTimeZone("UTC"));
  }
}
