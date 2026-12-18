package net.mikumc.mikuxraynet.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import net.mikumc.mikuxraynet.config.AntiXrayConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 关闭排空的端到端回归。分别覆盖已处理但未落盘的多批脏记录和仍在队列中的写入。
 * 每组都在重开文件后检查记录，区分内存命中和实际持久化。
 */
class DiskCacheCloseDrainTest {

  private static final String WORLD = "world";
  private static final Logger LOGGER = Logger.getLogger("MikuXrayNetTest");

  /**
   * 测试用配置：条目数上限充裕、维护周期很长（避免后台任务干扰）、队列容量大于本用例写入量；
   * {@code bucketCacheSize=256} 必须大于写入条数——否则桶缓存 LRU 会在写入过程中就把脏桶刷盘，
   * 等到 close 时已经没有「超过一批」的脏积压，本用例就守不住要守的链路。
   */
  private static AntiXrayConfig.DiskCache config() {
    return new AntiXrayConfig.DiskCache(true, 4096, 16, 600, 256, 600, 3600, 4, 256,
        false, AntiXrayConfig.DEFAULT_ZSTD_DOWNLOAD_URL, 10, "");
  }

  @Test
  void closeDrainsMoreThanOneBatchPerRegionFile(@TempDir Path dir) throws Exception {
    int records = RegionFile.FLUSH_BATCH_RECORDS * 3 + 7;
    byte[][] payloads = new byte[records][];

    // 读取/收尾预算都放宽到 10s：本用例验证的是「排空完整性」，不该被 CI 磁盘抖动误判
    try (DiskCacheStore store = new DiskCacheStore(dir, config(), LOGGER, 10_000L)) {
      for (int i = 0; i < records; i++) {
        payloads[i] = randomPayload(200, i);
        // 同一区域文件（chunkX∈[0,31]、chunkZ∈[0,3] → r.0.0），保证脏记录集中在同一个句柄上
        store.put(WORLD, i % 32, i / 32, 1, payloads[i]);
      }
      // 隔离已处理的多批脏记录，队列中的写入另测。
      awaitPendingOpsIdle(store);
      // 故意不调 flush()：close() 自己必须把超过一批的脏记录全部排空
    }

    try (DiskCacheStore reopened = new DiskCacheStore(dir, config(), LOGGER, 10_000L)) {
      for (int i = 0; i < records; i++) {
        assertArrayEquals(payloads[i], reopened.get(WORLD, i % 32, i / 32, 1),
            "第 " + i + " 条记录必须在 close() 排空时落盘、并在重开后逐字节读回");
      }
    }
  }

  @Test
  void queuedWritesSurviveCloseButLateSubmissionsDoNot(@TempDir Path dir) throws Exception {
    byte[] first = randomPayload(512, 1);
    byte[] second = randomPayload(512, 2);
    try (DiskCacheStore store = new DiskCacheStore(dir, config(), LOGGER, 10_000L)) {
      Field field = DiskCacheStore.class.getDeclaredField("executor");
      field.setAccessible(true);
      var disk = (ScheduledExecutorService) field.get(store);
      // 从磁盘线程一次提交，保证两份写入在 close 入口处仍然排队。
      disk.submit(() -> {
        store.put(WORLD, 0, 0, 1, first);
        store.put(WORLD, 32, 0, 1, second);
        assertEquals(0, store.openRegionFiles());
        store.close();
        store.put(WORLD, 0, 0, 1, second);
      }).get(10, TimeUnit.SECONDS);
      assertTrue(disk.awaitTermination(10, TimeUnit.SECONDS));
      assertEquals(0, store.openRegionFiles());
      assertEquals(0, store.entries());
      awaitPendingOpsIdle(store);
    }
    try (DiskCacheStore reader = new DiskCacheStore(dir, config(), LOGGER, 10_000L)) {
      assertArrayEquals(first, reader.get(WORLD, 0, 0, 1));
      assertArrayEquals(second, reader.get(WORLD, 32, 0, 1));
    }
  }

  /** 等待已提交的任务全部执行完，不主动触发落盘。 */
  private static void awaitPendingOpsIdle(DiskCacheStore store) throws Exception {
    Field field = DiskCacheStore.class.getDeclaredField("pendingOps");
    field.setAccessible(true);
    AtomicInteger pending = (AtomicInteger) field.get(store);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (pending.get() > 0 && System.nanoTime() < deadline) {
      Thread.sleep(1L);
    }
    assertEquals(0, pending.get(),
        "收尾时不得遗留未归还的操作额度");
  }

  /** 确定性负载（同一 seed 同一内容；首字节带上序号，便于失败时定位是哪一条）。 */
  private static byte[] randomPayload(int length, long seed) {
    byte[] data = new byte[length];
    new Random(seed).nextBytes(data);
    data[0] = (byte) (seed ^ 0x5A);
    return data;
  }
}
