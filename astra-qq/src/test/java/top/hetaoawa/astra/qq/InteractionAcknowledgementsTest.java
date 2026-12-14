package top.hetaoawa.astra.qq;

import static org.junit.jupiter.api.Assertions.*;
import static top.hetaoawa.astra.qq.QqPlatformWorkflows.Acknowledgements.Reservation.*;

import java.time.*;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class InteractionAcknowledgementsTest {
  @Test
  void expiresSettledEntriesWithoutEvictingValidOrInFlightReservations() {
    var clock = new MutableClock();
    var table = new QqPlatformWorkflows.Acknowledgements(clock, 3, Duration.ofSeconds(10));
    assertEquals(ACQUIRED, table.reserve("in-flight"));
    assertEquals(ACQUIRED, table.reserve("old"));
    table.finish("old", false);
    clock.now = clock.now.plusSeconds(5);
    assertEquals(ACQUIRED, table.reserve("new"));
    table.finish("new", false);

    assertEquals(FULL, table.reserve("extra"));
    assertEquals(DUPLICATE, table.reserve("old"));
    assertEquals(DUPLICATE, table.reserve("new"));
    assertEquals(DUPLICATE, table.reserve("in-flight"));
    clock.now = clock.now.plusSeconds(5);
    assertEquals(ACQUIRED, table.reserve("extra"));
    assertEquals(FULL, table.reserve("old"));

    table.finish("extra", true);
    assertEquals(ACQUIRED, table.reserve("old"));
    clock.now = clock.now.plusSeconds(5);
    assertEquals(ACQUIRED, table.reserve("new"));
    assertEquals(DUPLICATE, table.reserve("in-flight"));
  }

  @Test
  void cancelsTokenOrTargetExchangeBeforeCompletingPluginCallbacks() {
    for (boolean targetRequest : new boolean[] {false, true}) {
      var submission = new OutboundQueue.Submission(null, () -> {});
      var exchange = new CompletableFuture<HttpResponse<String>>();
      submission.send(() -> exchange, targetRequest);
      var callback =
          submission.result.handle(
              (ignored, error) -> {
                assertTrue(exchange.isCancelled());
                return assertInstanceOf(OutboundQueue.PluginCancelled.class, error)
                    .beforeTransmission;
              });
      submission.cancel();
      assertEquals(!targetRequest, callback.join());
    }
  }

  private static final class MutableClock extends Clock {
    Instant now = Instant.EPOCH;

    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    public Clock withZone(ZoneId zone) {
      return Clock.fixed(now, zone);
    }

    public Instant instant() {
      return now;
    }
  }
}
