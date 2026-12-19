package top.hetaoawa.astra.runtime;

import java.time.*;
import java.util.*;
import top.hetaoawa.astra.api.*;
import top.hetaoawa.astra.api.MessageContent.*;
import top.hetaoawa.astra.runtime.MediaRkey.Scope;

@SuppressWarnings("removal")
final class MediaRkeyCache {
  static final Duration TTL = Duration.ofHours(1);

  record Entry(String rkey, Instant effectiveTime) {
    @Override
    public String toString() {
      return "Entry[redacted]";
    }
  }

  record Snapshot(Entry privateEntry, Entry groupEntry) {
    static final Snapshot EMPTY = new Snapshot(null, null);

    boolean empty() {
      return privateEntry == null && groupEntry == null;
    }

    Snapshot at(Instant time) {
      if (time == null) return this;
      return filter(privateEntry != null && !time.isAfter(privateEntry.effectiveTime()),
          groupEntry != null && !time.isAfter(groupEntry.effectiveTime()));
    }

    Snapshot filter(boolean keepPrivate, boolean keepGroup) {
      if (!keepPrivate && !keepGroup) return EMPTY;
      if ((keepPrivate || privateEntry == null) && (keepGroup || groupEntry == null)) return this;
      return new Snapshot(keepPrivate ? privateEntry : null, keepGroup ? groupEntry : null);
    }
  }

  private final Clock clock;
  private Snapshot current = Snapshot.EMPTY;

  MediaRkeyCache() {
    this(Clock.systemUTC());
  }

  MediaRkeyCache(Clock clock) {
    this.clock = clock;
  }

  synchronized Snapshot snapshot() {
    var cutoff = clock.instant().minus(TTL);
    current = current.filter(
        current.privateEntry != null && current.privateEntry.effectiveTime.isAfter(cutoff),
        current.groupEntry != null && current.groupEntry.effectiveTime.isAfter(cutoff));
    return current;
  }

  String latestPrivate() {
    var entry = snapshot().privateEntry;
    return entry == null ? null : entry.rkey;
  }

  String latestGroup() {
    var entry = snapshot().groupEntry;
    return entry == null ? null : entry.rkey;
  }

  void warm(History history, Collection<BotId> bots) {
    if (!history.enabled()) return;
    Instant now = clock.instant();
    nextBot:
    for (var bot : bots) {
      var seen = EnumSet.noneOf(Scope.class);
      try {
        for (int offset = 0; offset < 500; offset += 50) {
          var rows =
              history.search(
                  new History.Query(
                      bot,
                      null,
                      null,
                      now.minus(TTL),
                      now,
                      null,
                      History.Direction.INBOUND,
                      offset,
                      50));
          for (var row : rows.items()) {
            if (row.occurredAt() == null) continue;
            collect(row.message(), row.occurredAt(), seen);
            if (seen.size() == 2) continue nextBot;
          }
          if (!rows.hasMore()) break;
        }
      } catch (RuntimeException ignored) {
        // Optional warm-up must not prevent startup or expose stored URLs.
      }
    }
  }

  void observe(MessageEvent event) {
    observeHistorical(event.message(), event.data().occurredAt());
  }

  void observeHistorical(Message message, Instant time) {
    collect(message, time, EnumSet.noneOf(Scope.class));
  }

  private void collect(Message message, Instant time, Set<Scope> seen) {
    if (message == null || message.content() == null) return;
    Instant now = clock.instant();
    Instant effective = time == null || time.isAfter(now) ? now : time;
    if (!effective.isAfter(now.minus(TTL))) return;
    var candidates = new Candidates();
    candidates.scan(message.content());
    if (candidates.keys.isEmpty()) return;
    synchronized (this) {
      current = new Snapshot(
          candidates.update(Scope.PRIVATE, current.privateEntry, effective, seen),
          candidates.update(Scope.GROUP, current.groupEntry, effective, seen));
    }
  }

  private static final class Candidates {
    final EnumMap<Scope, String> keys = new EnumMap<>(Scope.class);
    final Set<Element> quoted = Collections.newSetFromMap(new IdentityHashMap<>());

    Entry update(Scope scope, Entry prior, Instant time, Set<Scope> seen) {
      String key = keys.get(scope);
      if (key == null || !seen.add(scope) || prior != null && time.isBefore(prior.effectiveTime))
        return prior;
      return new Entry(key, time);
    }

    void accept(String url) {
      var key = MediaRkey.extract(url);
      if (key != null) keys.putIfAbsent(key.scope(), key.rkey());
    }

    void scan(MessageContent c) {
      attachments(c.attachments());
      if (keys.size() == 2) return;
      // msg_elements may also back parallel.msgNodes when a quote has no parallel_message.
      if (c.reference() != null) quoted.addAll(c.reference().elements());
      elements(c.elements(), 0);
      if (c.parallel() != null) elements(c.parallel().msgNodes(), 0);
      if (c.merged() != null) {
        elements(c.merged().elements(), 0);
        if (c.merged().formatted() != null) entries(c.merged().formatted().entries(), 0);
      }
    }

    void attachments(List<Attachment> list) {
      for (var a : list) {
        if (keys.size() == 2) return;
        accept(a.url());
        accept(a.voiceWavUrl());
      }
    }

    void elements(List<Element> list, int depth) {
      if (depth > 64) return;
      for (var e : list) {
        if (keys.size() == 2) return;
        if (quoted.contains(e) || Objects.equals(e.messageType(), 103)) continue;
        attachments(e.attachments());
        elements(e.elements(), depth + 1);
        if (e.formatted() != null) entries(e.formatted().entries(), 0);
      }
    }

    void entries(List<FormattedEntry> list, int depth) {
      if (depth > 64) return;
      for (var e : list) {
        if (keys.size() == 2) return;
        for (var a : e.attachments()) {
          accept(a.url());
          if (keys.size() == 2) return;
        }
        entries(e.related(), depth + 1);
      }
    }
  }
}
