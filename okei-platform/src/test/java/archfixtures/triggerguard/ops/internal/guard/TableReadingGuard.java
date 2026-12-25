package archfixtures.triggerguard.ops.internal.guard;

/** Isca: SQL próprio sobre uma tabela da aplicação, junto com o catálogo. */
public class TableReadingGuard {

  static final String SQL =
      "SELECT c.control FROM pg_catalog.pg_trigger t JOIN public.control_run c ON true";

  public String verify() {
    return SQL;
  }
}
