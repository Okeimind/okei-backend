package archfixtures.locktimezone.readbyanother.ops.internal.jobs;

/** Isca: a classe da trava entrega o texto permitido a quem pedir. */
public final class SchedulerLocks {

  private SchedulerLocks() {}

  public static String zone() {
    return UtcTransactions.zone();
  }

  static final class UtcTransactions {

    static String zone() {
      return "SET LOCAL TIME ZONE 'UTC'";
    }
  }
}
