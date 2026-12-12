package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.ops.JobTenant;
import io.github.okeimind.ops.internal.jobs.JobStore.ClaimedJob;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ClaimedJobTest {

  @Test
  void textOfAClaimedJobLeavesTheLeaseTokenAndTheTenantOut() {
    JobTenant tenant = new JobTenant(UUID.randomUUID(), UUID.randomUUID(), "production");
    UUID token = UUID.randomUUID();
    ClaimedJob job =
        new ClaimedJob(
            UUID.randomUUID(),
            "notifications.send",
            tenant.organizationId(),
            tenant.accountId(),
            tenant.environment(),
            2,
            token);

    assertThat(job.toString())
        .contains(job.id().toString())
        .contains("attempt=2")
        .doesNotContain(token.toString())
        .doesNotContain(tenant.organizationId().toString())
        .doesNotContain(tenant.accountId().toString());
  }
}
