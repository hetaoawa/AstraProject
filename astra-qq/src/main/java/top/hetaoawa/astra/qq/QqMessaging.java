package top.hetaoawa.astra.qq;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import top.hetaoawa.astra.api.*;

public final class QqMessaging implements Messaging {
  private static final Set<String> GROUP_NOTICES =
      Set.of("INTERACTION_CREATE", "GROUP_ADD_ROBOT", "GROUP_BOT_RECV_SCOPE_CHANGE");
  private static final Set<String> C2C_NOTICES =
      Set.of("INTERACTION_CREATE", "C2C_MSG_RECEIVE", "FRIEND_ADD");
  private final String owner;
  private final BotId bot;
  private final OutboundQueue queue;
  private final Runnable active;

  public QqMessaging(String owner, BotId bot, OutboundQueue queue) {
    this(owner, bot, queue, () -> {});
  }

  public QqMessaging(String owner, BotId bot, OutboundQueue queue, Runnable active) {
    this.owner = owner;
    this.bot = bot;
    this.queue = queue;
    this.active = active;
  }

  @Override
  public CompletionStage<ApiResponse> reply(
      NoticeEvent source, Map<String, Object> body, Duration validity) {
    try {
      source = (NoticeEvent) QqEventCodec.normalizeInteraction(source);
      ChatRef chat = source.chat();
      check(chat);
      Set<String> allowed =
          switch (chat.scene()) {
            case GROUP -> GROUP_NOTICES;
            case C2C -> C2C_NOTICES;
            default -> Set.of();
          };
      if (!allowed.contains(source.data().platformType())
          || chat.id().isBlank()
          || chat.id().equals("bot"))
        throw new PlatformException(
            "Notice cannot be used for a passive reply in this scene",
            0,
            "NOTICE_REPLY_UNSUPPORTED",
            "",
            true,
            null);
      String eventId = source.data().platformEventId();
      if (eventId == null || eventId.isBlank())
        throw new PlatformException(
            "Passive reply requires the outer notice event ID",
            0,
            "NOTICE_REPLY_ID_MISSING",
            "",
            true,
            null);
      if (validity.isNegative() || validity.isZero())
        throw new IllegalArgumentException("Notice reply validity must be positive");
      if (body.containsKey("msg_id") || Boolean.parseBoolean(String.valueOf(body.get("is_wakeup"))))
        throw new IllegalArgumentException("Notice replies cannot use msg_id or is_wakeup");
      long deadline = source.data().occurredAt().plus(validity).toEpochMilli();
      var request = new LinkedHashMap<>(body);
      request.put("event_id", eventId);
      return queue.submitNoticeReply(owner, chat, path(chat, null), request, deadline, active);
    } catch (RuntimeException failure) {
      return CompletableFuture.failedFuture(failure);
    }
  }

  public CompletionStage<ApiResponse> send(ChatRef chat, Map<String, Object> body) {
    try {
      check(chat);
      MessageChecks.validate("POST", path(chat, null), body);
      if (body.containsKey("msg_id") || body.containsKey("event_id"))
        throw new IllegalArgumentException(
            "Use reply(source, body) for passive replies, or raw API with an explicit validity"
                + " deadline policy");
      if ((chat.scene() == Scene.GROUP || chat.scene() == Scene.C2C)
          && !Boolean.parseBoolean(String.valueOf(body.get("is_wakeup"))))
        return queue.submitAutomaticMessage(owner, chat, path(chat, null), body, active);
      return enqueue(chat, body, 0, "POST", null);
    } catch (Throwable e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  public CompletionStage<ApiResponse> reply(MessageEvent source, Map<String, Object> body) {
    try {
      check(source.chat());
      MessageChecks.validate("POST", path(source.chat(), null), body);
      Scene scene = source.chat().scene();
      long deadline = requireValidSource(source);
      String messageId = source.message().id();
      if (scene == Scene.GROUP || scene == Scene.C2C) {
        return queue.submitReply(
            owner,
            source.chat(),
            path(source.chat(), null),
            Map.of(),
            body,
            queue.claim(source.chat(), messageId),
            scene == Scene.GROUP ? source.chat() : null,
            active);
      }
      Map<String, Object> request = new LinkedHashMap<>(body);
      request.put("msg_id", messageId);
      request.remove("event_id");
      return enqueue(source.chat(), request, deadline, "POST", null);
    } catch (Throwable e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  @Override
  public CompletionStage<ApiResponse> replyPrivately(
      MessageEvent source, String userOpenid, Map<String, Object> body) {
    try {
      check(source.chat());
      if (source.chat().scene() != Scene.GROUP || userOpenid == null || userOpenid.isBlank())
        throw new IllegalArgumentException("Group message and recipient user_openid are required");
      requireValidSource(source);
      String messageId = source.message().id();
      if (!queue.isGroupSender(source.chat(), messageId, userOpenid))
        throw new PlatformException(
            "Recipient cannot be verified as the group message sender",
            0,
            "REPLY_RECIPIENT_UNVERIFIED",
            "",
            true,
            null);
      var target = new ChatRef(bot, Scene.C2C, userOpenid, "");
      MessageChecks.validate("POST", path(target, null), body);
      queue.checkRelation(target);
      return queue.submitReply(
          owner,
          target,
          path(target, null),
          Map.of(),
          body,
          queue.claim(source.chat(), messageId),
          source.chat(),
          active);
    } catch (Throwable e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  private static long requireValidSource(MessageEvent source) {
    long deadline = OutboundQueue.replyDeadline(source);
    if (System.currentTimeMillis() >= deadline)
      throw new PlatformException("Passive reply expired", 0, "REPLY_EXPIRED", "", true, null);
    return deadline;
  }

  public CompletionStage<ApiResponse> recall(ChatRef chat, String messageId) {
    try {
      check(chat);
      return enqueue(chat, Map.of(), 0, "DELETE", messageId);
    } catch (Throwable e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  private CompletionStage<ApiResponse> enqueue(
      ChatRef chat, Map<String, Object> body, long deadline, String method, String messageId) {
    Map<String, Object> request = new LinkedHashMap<>(body);
    if (chat.scene() == Scene.CHANNEL || chat.scene() == Scene.CHANNEL_DM)
      request.remove("msg_type");
    return queue.submit(
        owner,
        bot,
        method,
        path(chat, messageId),
        Map.of(),
        request,
        null,
        null,
        Map.of(),
        deadline,
        active);
  }

  private static String path(ChatRef chat, String messageId) {
    String root =
        switch (chat.scene()) {
          case GROUP -> "/v2/groups/";
          case C2C -> "/v2/users/";
          case CHANNEL -> "/channels/";
          case CHANNEL_DM -> "/dms/";
          case SYSTEM -> throw new IllegalArgumentException("System events have no message target");
        };
    return root
        + RouteCatalog.encode(chat.id())
        + "/messages"
        + (messageId == null ? "" : "/" + RouteCatalog.encode(messageId));
  }

  private void check(ChatRef chat) {
    active.run();
    if (!bot.equals(chat.bot()))
      throw new IllegalArgumentException("Cross-bot messaging is not allowed in this context");
  }
}
