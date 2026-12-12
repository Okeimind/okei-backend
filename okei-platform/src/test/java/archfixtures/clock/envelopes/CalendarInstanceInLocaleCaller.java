package archfixtures.clock.envelopes;

import java.util.Calendar;
import java.util.Locale;

public class CalendarInstanceInLocaleCaller {
  Calendar read() {
    return Calendar.getInstance(Locale.ROOT);
  }
}
