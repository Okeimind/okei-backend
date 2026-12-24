package archfixtures.jobhandler.sealing;

import archfixtures.jobhandler.ops.JobHandler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Isca: a propagação trocada por código. O compilador copia a constante como número. */
public class TemplateSuspensionHandler implements JobHandler {

  private final TransactionTemplate outside;

  public TemplateSuspensionHandler(PlatformTransactionManager transactions) {
    outside = new TransactionTemplate(transactions);
    outside.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
  }

  @Override
  public String type() {
    return "bait.template";
  }

  @Override
  public void handle() {
    outside.executeWithoutResult(status -> {});
  }
}
