package archfixtures.contextsql.envelopes;

/** Isca: chama a função de contexto fora do tenancy. */
public class OpenFunctionCaller {

  static final String OPEN = "SELECT public.open_tenant_context('org', ?, ?, NULL)";
}
