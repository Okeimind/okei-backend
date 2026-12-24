package archfixtures.jobhandler.sealing;

import archfixtures.jobhandler.ops.JobHandler;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Isca: o próprio tratador suspende a transação do job. */
public class DirectSuspensionHandler implements JobHandler {

  @Override
  public String type() {
    return "bait.direct";
  }

  @Override
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void handle() {}
}
