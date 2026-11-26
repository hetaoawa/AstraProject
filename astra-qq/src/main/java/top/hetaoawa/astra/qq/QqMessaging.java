package top.hetaoawa.astra.qq;

import java.util.*;
import java.util.concurrent.*;
import top.hetaoawa.astra.api.*;

public final class QqMessaging implements Messaging {
  private final String owner;
  private final BotId bot;
  private final OutboundQueue queue;

  public QqMessaging(String owner, BotId bot, OutboundQueue queue) {
    this.owner = owner;
    this.bot = bot;
    this.queue = queue;
  }

  public CompletionStage<ApiResponse> send(ChatRef chat, Map<String, Object> body) {
    try {
      check(chat);
      if (body.containsKey("msg_id") || body.containsKey("event_id"))
        throw new IllegalArgumentException(
            "Use reply(source, body) for passive replies, or raw API with an explicit validity"
                + " deadline policy");
      if ((chat.scene() == Scene.GROUP || chat.scene() == Scene.C2C)
          && !Boolean.parseBoolean(String.valueOf(body.get("is_wakeup"))))
        return queue.submitAutomaticMessage(owner, chat, path(chat, null), body);
      return enqueue(chat, body, 0, "POST", null);
    } catch (Throwable e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  public CompletionStage<ApiResponse> reply(MessageEvent source, Map<String, Object> body) {
    try {
      check(source.chat());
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
            scene == Scene.GROUP ? source.chat() : null);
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
      return queue.submitReply(
          owner,
          target,
          path(target, null),
          Map.of(),
          body,
          queue.claim(source.chat(), messageId),
          source.chat());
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
        deadline);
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
    if (!bot.equals(chat.bot()))
      throw new IllegalArgumentException("Cross-bot messaging is not allowed in this context");
  }
}
