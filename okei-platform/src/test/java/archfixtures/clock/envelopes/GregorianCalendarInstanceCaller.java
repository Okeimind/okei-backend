package archfixtures.clock.envelopes;

import java.util.Calendar;
import java.util.GregorianCalendar;

public class GregorianCalendarInstanceCaller {
  @SuppressWarnings("static-access")
  Calendar read() {
    return GregorianCalendar.getInstance();
  }
}
