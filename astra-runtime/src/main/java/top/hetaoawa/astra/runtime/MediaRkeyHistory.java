package top.hetaoawa.astra.runtime;

import java.util.*;
import top.hetaoawa.astra.api.*;

record MediaRkeyHistory(History delegate, MediaRkeyCache cache) implements History {
  public boolean enabled() {
    return delegate.enabled();
  }

  private Optional<MessageRecord> project(Optional<MessageRecord> result) {
    var snapshot = cache.snapshot();
    return snapshot.empty() ? result : result.map(new MediaRkeyProjector(snapshot)::project);
  }

  public Optional<MessageRecord> find(ChatRef chat, String id, String index) {
    return project(delegate.find(chat, id, index));
  }

  public Optional<MessageRecord> findByIndex(ChatRef chat, String index) {
    return project(delegate.findByIndex(chat, index));
  }

  public Optional<MessageRecord> findReference(ChatRef chat, MessageContent.Reference reference) {
    return project(delegate.findReference(chat, reference));
  }

  public Optional<Context> context(ContextQuery query) {
    var result = delegate.context(query);
    var snapshot = cache.snapshot();
    if (snapshot.empty()) return result;
    var p = new MediaRkeyProjector(snapshot);
    return result.map(
        c ->
            new Context(
                p.project(c.anchor()),
                MediaRkeyProjector.map(c.before(), p::project),
                MediaRkeyProjector.map(c.after(), p::project)));
  }

  public Page<MessageRecord> search(Query query) {
    var page = delegate.search(query);
    var snapshot = cache.snapshot();
    if (snapshot.empty()) return page;
    var items = MediaRkeyProjector.map(page.items(), new MediaRkeyProjector(snapshot)::project);
    return items == page.items()
        ? page
        : new Page<>(items, page.offset(), page.limit(), page.hasMore());
  }
}
