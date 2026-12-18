package net.mikumc.mikuxraynet.antixray;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class ProximityQuotaTest {

  @Test
  void zeroIsAValidFirstTickEvenAfterAFullRefund() {
    var quota = new ProximityRevealer.TickQuota();
    UUID id = UUID.randomUUID();
    assertEquals(5, quota.claim(id, 0L, 5, 5));
    quota.release(id, 0L, 5, 5, 0);
    assertEquals(3, quota.claim(id, 0L, 5, 3));
    assertEquals(2, quota.claim(id, 0L, 5, 5));
    assertEquals(0, quota.claim(id, 0L, 5, 1));
  }

  @Test
  void clearingOnePlayerAndStoppingResetTheRightSlots() {
    var quota = new ProximityRevealer.TickQuota();
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    assertEquals(1, quota.claim(first, 11L, 1, 1));
    assertEquals(1, quota.claim(second, 11L, 1, 1));
    quota.clear(first);
    assertEquals(1, quota.claim(first, 11L, 1, 1));
    assertEquals(0, quota.claim(second, 11L, 1, 1));
    quota.clearAll();
    assertEquals(1, quota.claim(first, 11L, 1, 1));
    assertEquals(1, quota.claim(second, 11L, 1, 1));
  }
}
