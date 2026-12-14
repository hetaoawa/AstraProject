package top.hetaoawa.astra.api;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** Global and group-scoped identities for one bot, with independently observed evidence. */
public record BotSelfIdentity(
    BotId bot, UserProfile ready, UserProfile api, Map<String, BotGroupState> groups) {
  public BotSelfIdentity {
    groups = groups == null ? Map.of() : Map.copyOf(groups);
  }

  public record UserProfile(PlatformMember user, Instant observedAt, Source source) {
    public UserProfile {
      Objects.requireNonNull(user);
    }
  }

  public enum Source {
    READY,
    USERS_ME
  }

  public String userId() {
    return preferred(
        api == null ? null : api.user().id(), ready == null ? null : ready.user().id());
  }

  public String username() {
    return preferred(
        api == null ? null : api.user().username(), ready == null ? null : ready.user().username());
  }

  public String avatar() {
    return preferred(
        api == null ? null : api.user().avatar(), ready == null ? null : ready.user().avatar());
  }

  public String unionOpenid() {
    return preferred(
        api == null ? null : api.user().unionOpenid(),
        ready == null ? null : ready.user().unionOpenid());
  }

  private static String preferred(String queried, String gateway) {
    return queried == null || queried.isBlank() ? gateway : queried;
  }
}
