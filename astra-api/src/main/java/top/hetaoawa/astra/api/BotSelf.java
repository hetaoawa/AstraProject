package top.hetaoawa.astra.api;

import java.util.concurrent.CompletionStage;

/** Bot-scoped service available from Services.find(BotSelf.class). */
public interface BotSelf {
  BotSelfIdentity cached();

  /** Uses the cached global identity or queries /users/@me when it is missing. */
  CompletionStage<BotSelfIdentity> identity();

  /** Queries /users/@me and returns the updated aggregate. */
  CompletionStage<BotSelfIdentity> refresh();

  /** Uses the cached group snapshot or queries the group's bot_state endpoint. */
  CompletionStage<BotGroupState> groupState(String groupOpenid);

  CompletionStage<BotGroupState> refreshGroupState(String groupOpenid);
}
