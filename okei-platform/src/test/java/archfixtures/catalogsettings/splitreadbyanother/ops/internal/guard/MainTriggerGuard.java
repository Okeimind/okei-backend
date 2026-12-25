package archfixtures.catalogsettings.splitreadbyanother.ops.internal.guard;

/** Isca: a classe da conferência entrega o texto permitido, partido em dois, a quem pedir. */
public final class MainTriggerGuard {

  private MainTriggerGuard() {}

  public static String setting() {
    return "SET" + " LOCAL quote_all_identifiers = off";
  }
}
