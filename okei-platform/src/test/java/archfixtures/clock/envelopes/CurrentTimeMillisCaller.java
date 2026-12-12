package archfixtures.clock.envelopes;

public class CurrentTimeMillisCaller {
  long read() {
    return System.currentTimeMillis();
  }
}
