package net.mikumc.mikuxraynet.antixray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ProximityChunkQueueTest {

  @Test
  void redeliveryDuringScanWinsEvenWhenBothCursorsStartAtZero() {
    ProximityChunkQueue queue = new ProximityChunkQueue("world");
    assertTrue(queue.offer(-2, 3));
    var stale = queue.first();
    assertFalse(queue.offer(-2, 3), "在途任务尚未结束，重发不重复调度");
    assertNotSame(stale, queue.first());
    queue.advance(stale, 96, 120);
    assertTrue(queue.finishPass());
    assertEquals(0, queue.first().nextLocal(), "旧进度不得覆盖重发的从头扫描请求");

    var scanning = queue.first();
    assertFalse(queue.offer(-2, 3));
    queue.advance(scanning, 120, 120);
    assertEquals(1, queue.size(), "旧完成通知不得摘除新一代任务");
    assertEquals(new ChunkKey("world", -2, 3), queue.first().key());
    queue.advance(queue.first(), 120, 120);
    assertFalse(queue.finishPass());
    assertTrue(queue.offer(0, 0), "排空后下一次入队应重新取得调度权");
  }

  @Test
  void largeColumnYieldsToOthersAndResumesFromItsOwnProgress() {
    ProximityChunkQueue queue = new ProximityChunkQueue("world");
    assertTrue(queue.offer(1, 2));
    assertFalse(queue.offer(2, 1));
    queue.advance(queue.first(), 96, 128);
    assertEquals(new ChunkKey("world", 2, 1), queue.first().key());
    queue.advance(queue.first(), 5, 5);
    assertTrue(queue.finishPass());
    assertEquals(new ChunkKey("world", 1, 2), queue.first().key());
    assertEquals(96, queue.first().nextLocal());
    queue.advance(queue.first(), 128, 128);
    assertFalse(queue.finishPass());
  }

  @Test
  void capacityIncludesInFlightColumnsAndAllowsReplacements() {
    ProximityChunkQueue queue = new ProximityChunkQueue("world");
    assertTrue(queue.offer(0, 0));
    queue.advance(queue.first(), 32, 120);
    for (int x = 1; x < ProximityChunkQueue.CAPACITY; x++) {
      assertFalse(queue.offer(x, 0));
    }
    assertEquals(256, queue.size());
    var active = queue.first();
    assertFalse(queue.offer(-1, 0));
    assertFalse(queue.offer(0, 0));
    queue.advance(active, 64, 120);
    assertEquals(256, queue.size());
    for (int x = 1; x < ProximityChunkQueue.CAPACITY; x++) {
      assertEquals(x, queue.first().key().chunkX());
      queue.advance(queue.first(), 0, 0);
    }
    assertEquals(1, queue.size());
    assertEquals(0, queue.first().key().chunkX());
    assertEquals(0, queue.first().nextLocal(), "即使已满，同列重发也须重置游标");
  }

  @Test
  void rejectedScheduleCanBeRetriedWithoutLosingWork() {
    ProximityChunkQueue queue = new ProximityChunkQueue("nether");
    assertTrue(queue.offer(0, 0));
    queue.schedulingRejected();
    assertTrue(queue.offer(1, 0));
    assertEquals(2, queue.size());
    assertEquals(new ChunkKey("nether", 0, 0), queue.first().key());
  }
}
