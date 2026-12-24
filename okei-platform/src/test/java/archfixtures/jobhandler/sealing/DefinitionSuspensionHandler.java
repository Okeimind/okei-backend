package archfixtures.jobhandler.sealing;

import archfixtures.jobhandler.ops.JobHandler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;

/** Isca: a propagação passada ao construtor da definição, direto no gerenciador. */
public class DefinitionSuspensionHandler implements JobHandler {

  private final PlatformTransactionManager transactions;

  public DefinitionSuspensionHandler(PlatformTransactionManager transactions) {
    this.transactions = transactions;
  }

  @Override
  public String type() {
    return "bait.definition";
  }

  @Override
  public void handle() {
    transactions.getTransaction(
        new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NOT_SUPPORTED));
  }
}
