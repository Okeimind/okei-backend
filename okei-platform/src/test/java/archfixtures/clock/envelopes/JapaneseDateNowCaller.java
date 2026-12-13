package archfixtures.clock.envelopes;

import java.time.chrono.JapaneseChronology;
import java.time.chrono.JapaneseDate;

public class JapaneseDateNowCaller {
  JapaneseDate today() {
    return JapaneseChronology.INSTANCE.dateNow();
  }
}
