package top.hetaoawa.astra.qq;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.Flow;
import top.hetaoawa.astra.api.*;

final class QqInboundMedia {
  private static final int MAX_REDIRECTS = 5;
  private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
  // Keep downloads independent of the authenticated QQ API transport.
  private static final HttpClient CLIENT =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(5))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  private QqInboundMedia() {}

  static CompletionStage<InboundMediaResult> download(
      InboundAttachment attachment, boolean preferWav, int maxBytes, Duration timeout) {
    var result = new CompletableFuture<InboundMediaResult>();
    Thread worker =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    if (maxBytes <= 0 || timeout.isNegative() || timeout.isZero())
                      throw error(
                          "Inbound media requires a positive byte limit and timeout",
                          0,
                          "MEDIA_OPTIONS");
                    var variant = attachment.preferredVariant(preferWav);
                    var uri =
                        variant == InboundAttachment.Variant.VOICE_WAV
                            ? attachment.voiceWavUrl()
                            : attachment.url();
                    long budget = timeout.toNanos();
                    long started = System.nanoTime();
                    for (int hop = 0; ; hop++) {
                      long remaining = budget - (System.nanoTime() - started);
                      if (remaining <= 0) throw new TimeoutException();
                      var response = get(uri, maxBytes, remaining);
                      int status = response.statusCode();
                      if (status / 100 == 2) {
                        result.complete(
                            new InboundMediaResult(
                                response.body(),
                                response.headers().firstValue("Content-Type").orElse(null),
                                status,
                                variant));
                        return;
                      }
                      if (!REDIRECTS.contains(status))
                        throw error("Inbound media HTTP request failed", status, "MEDIA_HTTP");
                      if (hop == MAX_REDIRECTS)
                        throw error(
                            "Inbound media redirect limit exceeded", status, "MEDIA_REDIRECT");
                      uri =
                          redirect(
                              uri,
                              response
                                  .headers()
                                  .firstValue("Location")
                                  .orElseThrow(
                                      () ->
                                          error(
                                              "Inbound media redirect has no Location",
                                              status,
                                              "MEDIA_REDIRECT")));
                    }
                  } catch (PlatformException failure) {
                    result.completeExceptionally(failure);
                  } catch (TimeoutException failure) {
                    result.completeExceptionally(
                        error("Inbound media download timed out", 0, "MEDIA_TIMEOUT"));
                  } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    result.completeExceptionally(
                        error("Inbound media download interrupted", 0, "MEDIA_INTERRUPTED"));
                  } catch (Exception failure) {
                    // Transport exceptions and redirect Locations can contain the full signed URL.
                    result.completeExceptionally(
                        error("Inbound media download failed", 0, "MEDIA_DOWNLOAD"));
                  }
                });
    result.whenComplete(
        (value, failure) -> {
          if (result.isCancelled()) worker.interrupt();
        });
    return result;
  }

  private static URI redirect(URI current, String location) {
    URI relative = URI.create(location);
    if (location.startsWith("?") && relative.getRawPath().isEmpty()) {
      return URI.create(
          current.getScheme()
              + "://"
              + current.getRawAuthority()
              + current.getRawPath()
              + location);
    }
    return current.resolve(relative);
  }

  private static HttpResponse<byte[]> get(URI uri, int maxBytes, long remaining)
      throws InterruptedException, TimeoutException {
    if (uri == null
        || uri.getHost() == null
        || uri.getUserInfo() != null
        || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())))
      throw error("Invalid inbound media URL", 0, "MEDIA_URL");
    var request = HttpRequest.newBuilder(uri).timeout(Duration.ofNanos(remaining)).GET().build();
    var exchange =
        CLIENT.sendAsync(
            request,
            info ->
                new BoundedBody(
                    info.statusCode(),
                    maxBytes,
                    info.headers().firstValueAsLong("Content-Length").orElse(-1)));
    try {
      return exchange.get(remaining, TimeUnit.NANOSECONDS);
    } catch (TimeoutException | InterruptedException failure) {
      exchange.cancel(true);
      throw failure;
    } catch (ExecutionException failure) {
      if (failure.getCause() instanceof PlatformException mediaFailure) throw mediaFailure;
      if (failure.getCause() instanceof java.net.http.HttpTimeoutException)
        throw new TimeoutException();
      throw error("Inbound media download failed", 0, "MEDIA_DOWNLOAD");
    }
  }

  private static PlatformException error(String message, int status, String code) {
    return new PlatformException(message, status, code, "", true, null);
  }

  private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final int status;
    private final int limit;
    private final long length;
    private Flow.Subscription subscription;

    BoundedBody(int status, int limit, long length) {
      this.status = status;
      this.limit = limit;
      this.length = length;
    }

    @Override
    public CompletionStage<byte[]> getBody() {
      return result;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      this.subscription = subscription;
      if (status / 100 != 2) {
        subscription.cancel();
        result.complete(new byte[0]);
      } else if (length > limit) {
        reject();
      } else {
        subscription.request(1);
      }
    }

    @Override
    public void onNext(List<ByteBuffer> buffers) {
      for (ByteBuffer buffer : buffers) {
        int count = buffer.remaining();
        if (count > limit - bytes.size()) {
          reject();
          return;
        }
        byte[] chunk = new byte[count];
        buffer.get(chunk);
        bytes.writeBytes(chunk);
      }
      subscription.request(1);
    }

    private void reject() {
      subscription.cancel();
      result.completeExceptionally(
          error("Inbound media exceeds byte limit", status, "MEDIA_TOO_LARGE"));
    }

    @Override
    public void onError(Throwable failure) {
      result.completeExceptionally(failure);
    }

    @Override
    public void onComplete() {
      result.complete(bytes.toByteArray());
    }
  }
}
