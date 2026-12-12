package archfixtures.clock.envelopes;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

public class ZoneNowCaller {
  OffsetDateTime read() {
    return OffsetDateTime.now(ZoneOffset.UTC);
  }
}
