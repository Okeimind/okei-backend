package archfixtures.jobhandler.privacy;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Isca que divide a base com um tratador que passa. */
public class SuspendedSibling extends SharedHandlerBase {

  @Override
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void handle() {}
}
