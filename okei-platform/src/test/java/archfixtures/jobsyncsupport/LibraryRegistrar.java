package archfixtures.jobsyncsupport;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Fora da raiz das iscas: registra o que recebe, sem a busca ver o registro. */
public final class LibraryRegistrar {

  private LibraryRegistrar() {}

  public static void accept(TransactionSynchronization synchronization) {
    TransactionSynchronizationManager.registerSynchronization(synchronization);
  }
}
