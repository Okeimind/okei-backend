package archfixtures.contextsql.envelopes;

/** Isca: grava variável de contexto na transação, fora do tenancy. */
public class SetLocalCaller {

  static final String SET = "set local app.scope = 'org'";
}
