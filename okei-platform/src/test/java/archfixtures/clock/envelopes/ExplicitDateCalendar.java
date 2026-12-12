package archfixtures.clock.envelopes;

import java.time.Clock;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.TimeZone;

public class ExplicitDateCalendar {
  private final Clock clock;

  public ExplicitDateCalendar(Clock clock) {
    this.clock = clock;
  }

  GregorianCalendar fixedDay() {
    return new GregorianCalendar(2026, Calendar.DECEMBER, 11);
  }

  GregorianCalendar fixedMinute() {
    return new GregorianCalendar(2026, Calendar.DECEMBER, 11, 13, 15);
  }

  GregorianCalendar fixedSecond() {
    return new GregorianCalendar(2026, Calendar.DECEMBER, 11, 13, 15, 30);
  }

  Calendar fromClock() {
    return new Calendar.Builder()
        .setTimeZone(TimeZone.getTimeZone("UTC"))
        .setInstant(clock.millis())
        .build();
  }
}
