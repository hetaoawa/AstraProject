package top.hetaoawa.astra.qq;

import java.net.URI;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import top.hetaoawa.astra.api.*;

abstract class QqPlatformWorkflows implements PlatformApi {
  private static final String INTERACTION_PREFIX = "INTERACTION_CREATE:";
  private final BotId bot;
  // Shared by the bot's direct client and its plugin views.
  final Acknowledgements acknowledged;
  private final Runnable active;

  QqPlatformWorkflows(BotId bot, Acknowledgements acknowledged, Runnable active) {
    this.bot = bot;
    this.acknowledged = acknowledged;
    this.active = active;
  }

  final void checkActive() {
    active.run();
  }

  @Override
  public CompletionStage<InteractionAckResult> ackInteraction(
      NoticeEvent event, InteractionAckResult.Code code) {
    return checked(
        () -> {
          if (!bot.equals(event.bot()) || !"INTERACTION_CREATE".equals(event.data().platformType()))
            throw new IllegalArgumentException("Interaction event must belong to this bot");
          int wireCode = code.value();
          String id = QqJson.string(event.data().raw().get("id"));
          if (event.details() instanceof NoticePayload.Interaction interaction
              && interaction.id() != null) id = interaction.id();
          if (id.startsWith(INTERACTION_PREFIX)) id = id.substring(INTERACTION_PREFIX.length());
          if (id.isBlank()) throw new IllegalArgumentException("Interaction ID required");
          var reservation = acknowledged.reserve(id);
          if (reservation == Acknowledgements.Reservation.DUPLICATE)
            return CompletableFuture.completedFuture(
                new InteractionAckResult(InteractionAckResult.Status.DUPLICATE, null, null));
          if (reservation == Acknowledgements.Reservation.FULL)
            return CompletableFuture.completedFuture(
                failedAck(
                    new IllegalStateException("Interaction acknowledgement deduplication is at capacity")));
          String interactionId = id;
          try {
            return call(
                    QqEndpoints.INTERACTIONS_INTERACTION_ID_PUT,
                    Map.of("interaction_id", interactionId),
                    Map.of(),
                    Map.of("code", wireCode))
                .handle(
                    (response, failure) -> {
                      Throwable cause = unwrap(failure);
                      acknowledged.finish(interactionId, definitelyNotSent(cause));
                      return cause == null
                          ? new InteractionAckResult(
                              InteractionAckResult.Status.CONFIRMED, response, null)
                          : failedAck(cause);
                    })
                .toCompletableFuture()
                .minimalCompletionStage();
          } catch (RuntimeException failure) {
            acknowledged.finish(interactionId, definitelyNotSent(failure));
            return CompletableFuture.completedFuture(failedAck(failure));
          }
        });
  }

  private static boolean definitelyNotSent(Throwable failure) {
    if (failure instanceof DirectQqApi.TokenUnavailable) return true;
    if (failure instanceof OutboundQueue.PluginCancelled cancelled)
      return cancelled.beforeTransmission;
    if (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException)
      return true;
    return failure instanceof PlatformException platform
        && platform.status() == 0
        && platform.outcomeKnown()
        && !"NOT_REPLAYED".equals(platform.code());
  }

  static final class Acknowledgements {
    enum Reservation {
      ACQUIRED,
      DUPLICATE,
      FULL
    }

    private final Clock clock;
    private final int capacity;
    private final Duration ttl;
    private final Set<String> inFlight = new HashSet<>();
    private final SequencedMap<String, Instant> settled = new LinkedHashMap<>();

    Acknowledgements(Clock clock, int capacity, Duration ttl) {
      this.clock = clock;
      this.capacity = capacity;
      this.ttl = ttl;
    }

    synchronized Reservation reserve(String id) {
      Instant now = clock.instant();
      while (!settled.isEmpty() && !settled.firstEntry().getValue().isAfter(now))
        settled.pollFirstEntry();
      if (inFlight.contains(id) || settled.containsKey(id)) return Reservation.DUPLICATE;
      if (inFlight.size() + settled.size() >= capacity) return Reservation.FULL;
      inFlight.add(id);
      return Reservation.ACQUIRED;
    }

    synchronized void finish(String id, boolean definitelyNotSent) {
      inFlight.remove(id);
      if (!definitelyNotSent) settled.put(id, clock.instant().plus(ttl));
    }
  }

  private static InteractionAckResult failedAck(Throwable failure) {
    return new InteractionAckResult(InteractionAckResult.Status.FAILED, null, failure);
  }

  private static Throwable unwrap(Throwable failure) {
    while (failure instanceof CompletionException && failure.getCause() != null)
      failure = failure.getCause();
    return failure;
  }

  @Override
  public CompletionStage<InboundMediaResult> downloadInbound(
      InboundAttachment attachment, boolean preferWav, int maxBytes, Duration timeout) {
    return checked(() -> QqInboundMedia.download(attachment, preferWav, maxBytes, timeout));
  }

  @Override
  public CompletionStage<MediaImageResult> uploadMarkdownImage(
      String filename, String contentType, byte[] bytes) {
    return checked(() -> QqMediaUploads.image(this, filename, contentType, bytes));
  }

  void checkUploadPartSize(String url, int size, Map<String, String> headers) {}

  @Override
  public CompletionStage<MediaUploadResult> uploadMedia(
      ChatRef target, MediaUploadResult.Type type, String filename, byte[] bytes) {
    return checked(
        () -> {
          checkTarget(target);
          return QqMediaUploads.bytes(this, target, type, filename, bytes);
        });
  }

  @Override
  public CompletionStage<MediaUploadResult> uploadMedia(
      ChatRef target, MediaUploadResult.Type type, URI url) {
    return checked(
        () -> {
          checkTarget(target);
          return QqMediaUploads.url(this, target, type, url);
        });
  }

  private void checkTarget(ChatRef target) {
    if (!bot.equals(target.bot())
        || (target.scene() != Scene.GROUP && target.scene() != Scene.C2C)
        || target.id().isBlank())
      throw new IllegalArgumentException("Media target must be a group or C2C chat for this bot");
  }

  private <T> CompletionStage<T> checked(Supplier<CompletionStage<T>> action) {
    try {
      checkActive();
      return action.get();
    } catch (RuntimeException failure) {
      return CompletableFuture.failedFuture(failure);
    }
  }
}
