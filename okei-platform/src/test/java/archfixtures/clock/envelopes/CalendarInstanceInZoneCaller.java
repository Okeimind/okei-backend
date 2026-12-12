package archfixtures.clock.envelopes;

import java.util.Calendar;
import java.util.TimeZone;

public class CalendarInstanceInZoneCaller {
  Calendar read() {
    return Calendar.getInstance(TimeZone.getTimeZone("UTC"));
  }
}
