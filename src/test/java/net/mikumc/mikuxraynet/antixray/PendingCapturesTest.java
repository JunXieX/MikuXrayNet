package net.mikumc.mikuxraynet.antixray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import net.mikumc.mikuxraynet.concurrency.RewriteTask;
import org.junit.jupiter.api.Test;

class PendingCapturesTest {

  private final PendingCaptures pending = new PendingCaptures();
  private final AtomicInteger deliveries = new AtomicInteger();

  private RewriteTask task(String world) {
    return new RewriteTask(0, 0, world, -64, 24, 10_000, deliveries::incrementAndGet);
  }

  private FutureTask<Void> timer() {
    return new FutureTask<>(() -> null);
  }

  @Test
  void unloadingCancelsOnlyMatchingWorldAndRejectsLateRegionCallback() {
    var first = task("world");
    var other = task("nether");
    var cancelled = timer();
    var running = timer();
    assertTrue(pending.register(first, cancelled));
    assertTrue(pending.register(other, running));
    pending.invalidateWorld("world");
    assertTrue(cancelled.isCancelled());
    assertFalse(pending.claim(first));
    assertTrue(pending.claim(other));
    assertFalse(pending.claim(other));
    pending.close();
    assertFalse(running.isCancelled());
    assertEquals(1, deliveries.get());
    other.signalOnce();
    assertEquals(2, deliveries.get());
  }

  @Test
  void timeoutBeforeRegistrationDoesNotLeaveWorkForRegionThread() {
    var expired = task("world");
    assertTrue(expired.releaseOnTimeout());
    pending.timedOut(expired);
    var timer = timer();
    assertFalse(pending.register(expired, timer));
    assertTrue(timer.isCancelled());
    assertFalse(pending.claim(expired));
    assertEquals(1, deliveries.get());
  }

  @Test
  void shutdownReleasesCurrentAndLateRegistrationsExactlyOnce() {
    var current = task("world");
    var late = task("world");
    assertTrue(pending.register(current, timer()));
    pending.close();
    assertFalse(pending.register(late, timer()));
    assertFalse(pending.claim(current));
    assertFalse(pending.claim(late));
    pending.close();
    assertEquals(2, deliveries.get());
  }
}
