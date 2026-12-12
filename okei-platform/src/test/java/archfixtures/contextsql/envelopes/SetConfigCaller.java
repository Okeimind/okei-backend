package archfixtures.contextsql.envelopes;

/** Isca: grava variável de contexto fora do tenancy. */
public class SetConfigCaller {

  static final String SET = "SELECT set_config ('app.scope', 'org', true)";
}
