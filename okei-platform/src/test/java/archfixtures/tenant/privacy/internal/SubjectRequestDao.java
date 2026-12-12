package archfixtures.tenant.privacy.internal;

import jakarta.persistence.EntityManager;

/** Isca: DAO com {@code EntityManager} sem {@code TenantScoped}. */
public class SubjectRequestDao {

  private final EntityManager entityManager;

  public SubjectRequestDao(EntityManager entityManager) {
    this.entityManager = entityManager;
  }
}
