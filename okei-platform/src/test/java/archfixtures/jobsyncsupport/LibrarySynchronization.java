package archfixtures.jobsyncsupport;

import org.springframework.transaction.support.TransactionSynchronization;

/** Fora da raiz das iscas, como uma classe de biblioteca: a busca não entra nela. */
public class LibrarySynchronization implements TransactionSynchronization {}
