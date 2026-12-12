package archfixtures.clock.envelopes;

import java.time.LocalDate;
import java.util.function.Supplier;

public class NowReference {
  Supplier<LocalDate> today() {
    return LocalDate::now;
  }
}
