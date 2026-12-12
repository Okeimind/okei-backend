package archfixtures.clock.envelopes;

import java.time.Clock;
import java.time.LocalDate;
import java.time.chrono.ChronoLocalDate;
import java.time.chrono.Chronology;
import java.time.chrono.HijrahChronology;
import java.time.chrono.IsoChronology;
import java.time.chrono.JapaneseChronology;
import java.time.chrono.MinguoChronology;
import java.time.chrono.ThaiBuddhistChronology;
import java.util.List;
import java.util.function.Function;

public class ChronologyClockInjectedService {
  private final Clock clock;

  public ChronologyClockInjectedService(Clock clock) {
    this.clock = clock;
  }

  LocalDate iso() {
    return IsoChronology.INSTANCE.dateNow(clock);
  }

  ChronoLocalDate any(Chronology chronology) {
    return chronology.dateNow(clock);
  }

  List<ChronoLocalDate> others() {
    return List.of(
        HijrahChronology.INSTANCE.dateNow(clock),
        JapaneseChronology.INSTANCE.dateNow(clock),
        MinguoChronology.INSTANCE.dateNow(clock),
        ThaiBuddhistChronology.INSTANCE.dateNow(clock));
  }

  Function<Clock, LocalDate> reader() {
    return IsoChronology.INSTANCE::dateNow;
  }
}
