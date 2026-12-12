package archfixtures.clock.envelopes;

import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;

public class CalendarInstanceInZoneAndLocaleCaller {
  Calendar read() {
    return Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.ROOT);
  }
}
