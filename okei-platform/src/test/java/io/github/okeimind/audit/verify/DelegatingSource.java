package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/** Fonte que repassa tudo a outra; os testes sobrescrevem o método que querem observar. */
public class DelegatingSource implements TrailSource {

  private final TrailSource delegate;

  public DelegatingSource(TrailSource delegate) {
    this.delegate = delegate;
  }

  @Override
  public List<AuditScope> headScopes(String environment, @Nullable AuditScope after, int limit) {
    return delegate.headScopes(environment, after, limit);
  }

  @Override
  public List<AuditScope> eventScopes(String environment, @Nullable AuditScope after, int limit) {
    return delegate.eventScopes(environment, after, limit);
  }

  @Override
  public List<AuditScope> leafScopes(String environment, @Nullable AuditScope after, int limit) {
    return delegate.leafScopes(environment, after, limit);
  }

  @Override
  public Optional<Head> head(String environment, AuditScope scope) {
    return delegate.head(environment, scope);
  }

  @Override
  public List<Event> events(String environment, AuditScope scope, long afterSeq, int limit) {
    return delegate.events(environment, scope, afterSeq, limit);
  }

  @Override
  public @Nullable String eventHash(String environment, AuditScope scope, long seq) {
    return delegate.eventHash(environment, scope, seq);
  }

  @Override
  public List<Checkpoint> checkpoints(String environment, long afterId, int limit) {
    return delegate.checkpoints(environment, afterId, limit);
  }

  @Override
  public List<Leaf> checkpointLeaves(
      String environment, long checkpointId, @Nullable Leaf after, int limit) {
    return delegate.checkpointLeaves(environment, checkpointId, after, limit);
  }

  @Override
  public List<Leaf> scopeLeaves(
      String environment, AuditScope scope, @Nullable Leaf after, int limit) {
    return delegate.scopeLeaves(environment, scope, after, limit);
  }
}
