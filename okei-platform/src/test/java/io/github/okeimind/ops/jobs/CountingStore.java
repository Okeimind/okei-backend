package io.github.okeimind.ops.jobs;

import io.github.okeimind.ops.internal.jobs.JobStore;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;

/** O {@link JobStore} real, com a lista dos jobs para os quais a devolução foi chamada. */
final class CountingStore extends JobStore {

  private final List<UUID> releases = new CopyOnWriteArrayList<>();

  CountingStore(DataSource worker) {
    super(worker);
  }

  @Override
  public boolean release(ClaimedJob job) {
    releases.add(job.id());
    return super.release(job);
  }

  List<UUID> releases() {
    return releases;
  }
}
