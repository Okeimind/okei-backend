package archfixtures.opstool.privacy.internal;

import archfixtures.opstool.audit.ActorContext;
import archfixtures.opstool.audit.AuditActor;
import archfixtures.opstool.privacy.Cleaner;

public class PlatformCleaner implements Cleaner {

  @Override
  public void clean(String envelope) {
    ActorContext.run(AuditActor.platform("cleanup-job"), () -> {});
  }
}
