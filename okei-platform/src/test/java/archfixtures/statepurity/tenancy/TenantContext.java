package archfixtures.statepurity.tenancy;

public interface TenantContext {

  void run(Runnable work);
}
