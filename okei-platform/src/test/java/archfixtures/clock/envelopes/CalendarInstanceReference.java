package archfixtures.clock.envelopes;

import java.util.Calendar;
import java.util.function.Supplier;

public class CalendarInstanceReference {
  Supplier<Calendar> reader() {
    return Calendar::getInstance;
  }
}
