package net.mikumc.mikuxraynet.occlusion;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * 「建列快照 → 期间补丁 → 发布时跳过快照后变更的段」的确定性回归。
 *
 * <p><b>要守护的缺陷方向</b>：「该显示却多藏」。建表在解码之后还要花 1~3 ms 构建位图；这段时间里
 * 方块变更（挖开墙/放置方块）已经把新状态写进活表（{@link OcclusionStore#setBlockOccluding}）。
 * 若发布（{@link OcclusionStore#restoreColumn}）无条件用「解码时刻的旧几何」整列覆盖，
 * 刚挖开的墙会继续保持遮挡 → 玩家眼前的矿被永久藏住。
 *
 * <p><b>修法</b>：建表前取 {@link OcclusionStore#patchStamps} 快照；发布时逐段比较当前补丁戳，
 * 戳变了（该段期间被补丁写过）就<b>跳过覆盖</b>、保留含补丁的活位图，并以返回值报告跳过段数。
 *
 * <p>本用例用公开 API 单线程编排（先取快照 → 打补丁 → 发布），不依赖线程调度与 sleep，
 * 因此是确定性的：把「跳过」判定删掉，断言立刻失败。
 */
class OcclusionPatchPublishRaceTest {

  private static final int CHUNK_X = 0;
  private static final int CHUNK_Z = 0;
  private static final int MIN_SECTION_Y = 0;
  private static final int SECTION_COUNT = 3;

  @Test
  void publishSkipsSectionPatchedAfterSnapshotAndKeepsItsBitmap() {
    OcclusionStore store = new OcclusionStore();

    // 1) 建表前取补丁戳快照（此刻三段都未被打补丁 → 全 0）
    long[] stamps = store.patchStamps(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, SECTION_COUNT);
    assertEquals(SECTION_COUNT, stamps.length);
    for (long stamp : stamps) {
      assertEquals(0L, stamp, "建表前该段尚未被补丁写过，戳必须为 0");
    }

    // 2) 「建表窗口」内玩家挖开了一个方块：中间那段（sectionY=1）被补丁写下
    //    坐标 (1, 1*16+2, 3) → section (0,1,0)，局部坐标 (1,2,3)
    // 前置：该段已建表且为「已知全不遮挡」（与 column[1] = null 的旧几何等价）。
    // 从未建表的段不接受补丁（否则凭空建位图会让其余格在显形侧变成「不遮挡」）。
    store.replaceSection(0, 1, 0, EmptyOcclusion.INSTANCE);
    assertSame(EmptyOcclusion.INSTANCE, store.section(0, 1, 0), "前置：补丁前该段为已知全不遮挡");
    store.setBlockOccluding(1, 1 * 16 + 2, 3, true);
    SectionOcclusion patched = store.section(0, 1, 0);
    assertNotNull(patched, "补丁必须在该段建立位图");
    assertTrue(patched.isOccludingLocal(1, 2, 3), "补丁格必须为遮挡");

    // 3) 建表完成：用「解码时刻的旧几何」发布整列（section1 的旧几何是 null = 全不遮挡）
    SectionOcclusion[] column = {
        SolidOcclusion.INSTANCE,
        null,
        EmptyOcclusion.INSTANCE,
    };
    int skipped = store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, column, stamps);

    // 4) 只有「期间被补丁写过」的那一段被跳过
    assertEquals(1, skipped, "只应跳过被补丁写过的那一段");

    // 5) 被跳过的那段必须保留补丁后的位图（而不是退回 null / 旧 Solid 几何）
    SectionOcclusion survivor = store.section(0, 1, 0);
    assertNotNull(survivor, "被跳过的段不得被旧几何覆盖掉（否则缺数据 = 遮挡 → 该显示却多藏）");
    assertSame(patched, survivor, "该段必须保留补丁时写入的那份位图对象");
    assertTrue(survivor.isOccludingLocal(1, 2, 3), "补丁格必须仍然遮挡");
    assertFalse(survivor.isSolid(), "补丁后的位图不是整段实心");

    // 6) 未被补丁的段必须照常发布
    assertSame(SolidOcclusion.INSTANCE, store.section(0, 0, 0), "未被补丁的段必须按发布数据覆盖");
    assertSame(EmptyOcclusion.INSTANCE, store.section(0, 2, 0), "未被补丁的段必须按发布数据覆盖");

    // 7) 发布成功后未跳过的段戳必须已清；被跳过的段保留戳（供下一次发布继续比较）
    long[] after = store.patchStamps(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, SECTION_COUNT);
    assertEquals(0L, after[0], "已发布段的补丁戳必须在发布时清除");
    assertTrue(after[1] != 0L, "被跳过的段必须保留补丁戳（下一次发布仍需据此跳过）");
    assertEquals(0L, after[2], "已发布段的补丁戳必须在发布时清除");
  }

  @Test
  void unpatchedColumnIsPublishedEvenWhenStampsArePresent() {
    OcclusionStore store = new OcclusionStore();
    // 预先在别的位置打补丁（不影响本列三段），确保「有戳表但本列无戳」的情形也被覆盖
    store.setBlockOccluding(100, 200, 100, true);

    long[] stamps = store.patchStamps(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, SECTION_COUNT);
    SectionOcclusion[] column = {
        EmptyOcclusion.INSTANCE,
        SolidOcclusion.INSTANCE,
        EmptyOcclusion.INSTANCE,
    };
    int skipped = store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, column, stamps);

    assertEquals(0, skipped, "本列没有任何段在窗口内被补丁写过，不得跳过");
    assertSame(EmptyOcclusion.INSTANCE, store.section(0, 0, 0));
    assertSame(SolidOcclusion.INSTANCE, store.section(0, 1, 0));
    assertSame(EmptyOcclusion.INSTANCE, store.section(0, 2, 0));
  }

  @Test
  void stampSnapshotTakenAfterPatchStillReplaysIt() {
    // 快照晚于补丁：戳已经包含本次补丁，戳比较不会跳过；但发布数据为 null 会清掉旧条目，
    // 因此必须靠「补丁格回放」把该格补回来（否则这次补丁被旧几何吞掉）。
    OcclusionStore store = new OcclusionStore();
    store.replaceSection(0, 1, 0, EmptyOcclusion.INSTANCE);
    store.setBlockOccluding(1, 1 * 16 + 2, 3, true);

    long[] stamps = store.patchStamps(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, SECTION_COUNT);
    // 发布值为「已知全不遮挡」：回放会在该段上把补丁格写回位图。
    // 不能用 null —— null 表示「该段无数据」，显形侧按缺数据=遮挡处理，回放不得凭空建位图。
    SectionOcclusion[] column = {EmptyOcclusion.INSTANCE, EmptyOcclusion.INSTANCE,
        EmptyOcclusion.INSTANCE};
    int skipped = store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, column, stamps);

    assertEquals(0, skipped, "快照已包含该补丁，不得再判为「期间变更」");
    SectionOcclusion replayed = store.section(0, 1, 0);
    assertNotNull(replayed, "回放必须补回该段（否则补丁被覆盖丢失）");
    assertTrue(replayed.isOccludingLocal(1, 2, 3), "回放必须恢复补丁格");
    assertSame(EmptyOcclusion.INSTANCE, store.section(0, 0, 0), "未被补丁的段保持发布值");
  }

  @Test
  void removedColumnStampsDoNotBlockPublication() {
    // 区块卸载会同时摘除数据与戳；随后的发布（无快照可比）必须照常写入，
    // 否则该段会退回「缺数据 = 遮挡」，把玩家眼前的矿永久藏住。
    OcclusionStore store = new OcclusionStore();
    store.setBlockOccluding(1, 1 * 16 + 2, 3, true);
    store.removeColumn(CHUNK_X, CHUNK_Z);

    long[] stamps = store.patchStamps(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, SECTION_COUNT);
    for (long stamp : stamps) {
      assertEquals(0L, stamp, "摘列必须把补丁戳一并摘除");
    }

    int skipped = store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z,
        new SectionOcclusion[] {SolidOcclusion.INSTANCE}, stamps);
    assertEquals(0, skipped, "戳为空（摘列而非补丁）时必须照常发布");
    assertSame(SolidOcclusion.INSTANCE, store.section(0, 0, 0));
  }

  @Test
  void batchPatchStampsItsSectionOnceAndIsSkipped() {
    // 批量补丁（MULTI_BLOCK_CHANGE）：同一段多格只记一次戳，发布时只跳过该段一次
    OcclusionStore store = new OcclusionStore();
    store.replaceSection(0, 1, 0, EmptyOcclusion.INSTANCE);
    long[] stamps = store.patchStamps(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, SECTION_COUNT);
    int applied = store.setBlocksOccluding(
        new int[] {1, 2, 3}, new int[] {1 * 16 + 1, 1 * 16 + 2, 1 * 16 + 3},
        new int[] {4, 5, 6}, new boolean[] {true, true, true}, 3);
    assertEquals(3, applied, "三格补丁都应生效");

    int skipped = store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z,
        new SectionOcclusion[] {EmptyOcclusion.INSTANCE, EmptyOcclusion.INSTANCE,
            EmptyOcclusion.INSTANCE}, stamps);
    assertEquals(1, skipped, "同一段被批量补丁写过，只应跳过这一段（不是按格数计）");
    SectionOcclusion survivor = store.section(0, 1, 0);
    assertNotNull(survivor, "该段必须保留补丁位图");
    assertTrue(survivor.isOccludingLocal(1, 1, 4));
    assertTrue(survivor.isOccludingLocal(2, 2, 5));
    assertTrue(survivor.isOccludingLocal(3, 3, 6));
  }

  @Test
  void generationAdvancesOnlyAfterTheLastSectionOfTheBatch() throws Exception {
    var store = new OcclusionStore();
    var atSecond = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    SectionOcclusion second = new SectionOcclusion() {
      @Override
      public boolean isOccludingLocal(int x, int y, int z) {
        return true;
      }

      @Override
      public boolean isSolid() {
        atSecond.countDown();
        try {
          assertTrue(resume.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
          throw new AssertionError(interrupted);
        }
        return true;
      }
    };
    store.restoreColumn(0, 0, 0, new SectionOcclusion[] {EmptyOcclusion.INSTANCE, second});
    var batch = new FutureTask<>(() -> store.setBlocksOccluding(
        new int[] {1, 2}, new int[] {1, 17}, new int[] {1, 2}, new boolean[] {true, false}, 2));
    Thread.ofPlatform().daemon().start(batch);
    try {
      assertTrue(atSecond.await(5, TimeUnit.SECONDS));
      assertTrue(store.section(0, 0, 0).isOccludingLocal(1, 1, 1));
      assertEquals(0L, store.patchGeneration(), "第二段写入未完成，不能提前使运动缓存失效");
    } finally {
      resume.countDown();
    }
    assertEquals(2, batch.get(5, TimeUnit.SECONDS).intValue());
    assertEquals(1L, store.patchGeneration());
    assertFalse(store.section(0, 1, 0).isOccludingLocal(2, 1, 2));
    assertArrayEquals(new long[] {1, 1}, store.patchStamps(0, 0, 0, 2));
  }

  @Test
  void sameSectionClearedAndRefilledReusesBitmapAndReplaysTheLastWrite() {
    var store = new OcclusionStore();
    var bitmap = new BitmapOcclusion();
    bitmap.setOccluding(1, 0, 0, true);
    store.restoreColumn(0, 0, 0, new SectionOcclusion[] {bitmap, EmptyOcclusion.INSTANCE});
    int[] xs = {1, 2, 3, 4, 2, 2, 5};
    int[] ys = {0, 0, 2048, 16, 0, 0, 0};
    int[] zs = new int[xs.length];
    boolean[] values = {false, true, true, true, false, true, true};
    assertEquals(5, store.setBlocksOccluding(xs, ys, zs, values, 6));
    assertSame(bitmap, store.section(0, 0, 0), "批内短暂清空不应丢弃原位图");
    assertEquals(1L, store.patchGeneration());
    assertArrayEquals(new long[] {1, 1}, store.patchStamps(0, 0, 0, 2));
    assertEquals(0L, store.patchStamps(0, 256, 0, 1)[0], "越界段高不能回绕取戳");
    store.restoreColumn(0, 0, 0,
        new SectionOcclusion[] {EmptyOcclusion.INSTANCE, EmptyOcclusion.INSTANCE});
    assertFalse(store.section(0, 0, 0).isOccludingLocal(1, 0, 0));
    assertTrue(store.section(0, 0, 0).isOccludingLocal(2, 0, 0));
    assertFalse(store.section(0, 0, 0).isOccludingLocal(5, 0, 0), "忽略有效长度之外的残留坐标");
    assertTrue(store.section(0, 1, 0).isOccludingLocal(4, 0, 0));
    assertEquals(0, store.setBlocksOccluding(xs, new int[] {2048}, zs, values, 1));
    assertEquals(1L, store.patchGeneration(), "整批越界不推进代次");
  }

  @Test
  void nullStampSnapshotPublishesUnconditionallyAsDocumented() {
    // stamps == null 表示「不做比较」（旧行为）：这条语义必须保留，供缓存恢复等无快照调用方使用
    OcclusionStore store = new OcclusionStore();
    store.replaceSection(0, 1, 0, EmptyOcclusion.INSTANCE);
    store.setBlockOccluding(1, 1 * 16 + 2, 3, true);

    int skipped = store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z,
        new SectionOcclusion[] {EmptyOcclusion.INSTANCE, EmptyOcclusion.INSTANCE,
            EmptyOcclusion.INSTANCE}, null);

    assertEquals(0, skipped, "未提供快照时不得跳过任何段");
    // 整列按「已知全不遮挡」覆盖后，回放会补回窗口内的补丁格（否则该补丁会被旧几何吞掉）；
    // 未被补丁的段保持发布值。
    assertSame(EmptyOcclusion.INSTANCE, store.section(0, 0, 0));
    assertSame(EmptyOcclusion.INSTANCE, store.section(0, 2, 0));
    SectionOcclusion survivor = store.section(0, 1, 0);
    assertNotNull(survivor, "回放必须补回窗口内被补丁改过的段");
    assertTrue(survivor.isOccludingLocal(1, 2, 3), "回放必须恢复补丁格");
  }

  @Test
  void replayKeepsPatchThatLandedBeforeStampSnapshot() {
    // 「包序列化 → 取戳快照」窗口：快照已包含本次补丁，戳比较发现不了；必须靠回放修正。
    OcclusionStore store = new OcclusionStore();
    store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, new SectionOcclusion[] {
        EmptyOcclusion.INSTANCE, SolidOcclusion.INSTANCE, EmptyOcclusion.INSTANCE}, null);
    store.setBlockOccluding(1, 1 * 16 + 2, 3, false);
    SectionOcclusion patched = store.section(0, 1, 0);
    assertNotNull(patched);
    assertFalse(patched.isOccludingLocal(1, 2, 3), "前置：补丁把该格改为不遮挡");

    long[] stamps = store.patchStamps(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, SECTION_COUNT);
    int skipped = store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, new SectionOcclusion[] {
        EmptyOcclusion.INSTANCE, SolidOcclusion.INSTANCE, EmptyOcclusion.INSTANCE}, stamps);

    assertEquals(0, skipped, "快照晚于补丁时戳相同，不应跳过整段");
    SectionOcclusion survivor = store.section(0, 1, 0);
    assertNotNull(survivor);
    assertFalse(survivor.isOccludingLocal(1, 2, 3),
        "回放必须把该格修正回不遮挡（否则旧几何吞掉补丁）");
    assertTrue(survivor.isOccludingLocal(2, 2, 4), "其余格按发布几何（实心）");
  }

  @Test
  void replayIsIdempotentAcrossConcurrentPublishes() {
    // 同一份旧字节被两个任务并发捕获：后发布者不得回滚已回放的补丁格。
    OcclusionStore store = new OcclusionStore();
    store.setBlockOccluding(1, 1 * 16 + 2, 3, false);
    long[] stamps = store.patchStamps(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, SECTION_COUNT);
    SectionOcclusion[] decoded = {EmptyOcclusion.INSTANCE, SolidOcclusion.INSTANCE,
        EmptyOcclusion.INSTANCE};
    store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, decoded, stamps);
    store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, decoded, stamps);

    SectionOcclusion survivor = store.section(0, 1, 0);
    assertNotNull(survivor);
    assertFalse(survivor.isOccludingLocal(1, 2, 3), "第二次发布不得回滚补丁格（回放条目不得一次性消费）");
  }

  @Test
  void largePatchAfterSnapshotKeepsTheLiveSection() {
    OcclusionStore store = new OcclusionStore();
    store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, new SectionOcclusion[] {
        EmptyOcclusion.INSTANCE, SolidOcclusion.INSTANCE, EmptyOcclusion.INSTANCE}, null);
    long[] stamps = store.patchStamps(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, SECTION_COUNT);
    int cells = 40;
    int[] xs = new int[cells];
    int[] ys = new int[cells];
    int[] zs = new int[cells];
    boolean[] occluding = new boolean[cells];
    for (int i = 0; i < cells; i++) {
      xs[i] = i & 15;
      ys[i] = 1 * 16 + (i >> 4);
      zs[i] = 3;
      occluding[i] = false;
    }
    assertEquals(cells, store.setBlocksOccluding(xs, ys, zs, occluding, cells), "40 格补丁都应生效");

    int skipped = store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, new SectionOcclusion[] {
        EmptyOcclusion.INSTANCE, SolidOcclusion.INSTANCE, EmptyOcclusion.INSTANCE}, stamps);

    assertEquals(1, skipped, "快照后修改的已知段必须保留活表");
    SectionOcclusion live = store.section(0, 1, 0);
    assertNotNull(live);
    assertFalse(live.isOccludingLocal(0, 0, 3), "溢出的段不得被旧几何覆盖");
  }

  @Test
  void firstColumnBuildRetainsAllChangesBeforeGeometryExists() {
    var store = new OcclusionStore();
    long[] stamp = store.patchStamps(-2, -4, 3, 1);
    patchForty(store, false);
    assertNull(store.section(-2, -4, 3), "未建表时保持未知，不据补丁猜其余格");
    store.restoreColumn(-2, -4, 3, new SectionOcclusion[] {SolidOcclusion.INSTANCE}, stamp);
    assertForty(store, false);
    assertTrue(store.section(-2, -4, 3).isOccludingLocal(15, 15, 15), "未改格沿用快照");
  }

  @Test
  void cacheFillRetainsAllChangesBeforeGeometryExists() {
    var store = new OcclusionStore();
    patchForty(store, true);
    assertNull(store.section(-2, -4, 3));
    assertEquals(1, store.restoreMissingColumn(-2, -4, 3,
        new SectionOcclusion[] {EmptyOcclusion.INSTANCE}));
    assertForty(store, true);
    assertFalse(store.section(-2, -4, 3).isOccludingLocal(15, 15, 15));
  }

  @Test
  void aSecondStalePublishCannotEraseLargePatch() {
    var store = new OcclusionStore();
    store.replaceSection(-2, -4, 3, SolidOcclusion.INSTANCE);
    patchForty(store, false);
    long[] stamp = store.patchStamps(-2, -4, 3, 1);
    SectionOcclusion[] old = {SolidOcclusion.INSTANCE};
    store.restoreColumn(-2, -4, 3, old, stamp);
    store.restoreColumn(-2, -4, 3, old, stamp);
    assertForty(store, false);
  }

  @Test
  void mixedGeometryRetainsUntouchedCellsAndUsesLastPatchAcrossAllPages() {
    var store = new OcclusionStore();
    var original = new BitmapOcclusion();
    boolean[] expected = new boolean[4096];
    for (int cell = 0; cell < expected.length; cell++) {
      boolean occupied = cell % 3 == 0;
      original.setOccluding(cell & 15, cell >>> 8, (cell >>> 4) & 15, occupied);
      expected[cell] = occupied;
    }
    // 修改每个 long 的首位和符号位；其余格必须保留原始几何。
    for (int cell = 0; cell < expected.length; cell++) {
      if ((cell & 63) == 0 || (cell & 63) == 63) {
        int x = cell & 15, y = cell >>> 8, z = (cell >>> 4) & 15;
        store.setBlockOccluding(x, y, z, expected[cell]);
        expected[cell] = !expected[cell];
        store.setBlockOccluding(x, y, z, expected[cell]);
      }
    }
    assertNull(store.section(0, 0, 0));
    for (int attempt = 0; attempt < 2; attempt++) {
      store.restoreColumn(0, 0, 0, new SectionOcclusion[] {original}, null);
      SectionOcclusion live = store.section(0, 0, 0);
      assertNotNull(live);
      for (int cell = 0; cell < expected.length; cell++) {
        int x = cell & 15, y = cell >>> 8, z = (cell >>> 4) & 15;
        assertEquals(expected[cell], live.isOccludingLocal(x, y, z));
        assertEquals(cell % 3 == 0, original.isOccludingLocal(x, y, z), "不可改写调用方持有的旧快照");
      }
    }
    store.removeColumn(0, 0);
    assertEquals(1, store.restoreMissingColumn(0, 0, 0, new SectionOcclusion[] {original}));
    assertSame(original, store.section(0, 0, 0), "列卸载后不得复用上一代的补丁");
  }

  private static void patchForty(OcclusionStore store, boolean value) {
    int[] xs = new int[40], ys = new int[40], zs = new int[40];
    boolean[] values = new boolean[40];
    for (int i = 0; i < xs.length; i++) {
      xs[i] = -32 + (i & 15);
      ys[i] = -64 + (i >> 4);
      zs[i] = 51;
      values[i] = value;
    }
    assertEquals(xs.length, store.setBlocksOccluding(xs, ys, zs, values, xs.length));
  }

  private static void assertForty(OcclusionStore store, boolean value) {
    SectionOcclusion live = store.section(-2, -4, 3);
    assertNotNull(live);
    for (int i = 0; i < 40; i++) {
      assertEquals(value, live.isOccludingLocal(i & 15, i >> 4, 3), "补丁格 " + (i + 1));
    }
  }

  @Test
  void removeColumnDropsReplayTable() {
    OcclusionStore store = new OcclusionStore();
    store.setBlockOccluding(1, 1 * 16 + 2, 3, false);
    store.removeColumn(CHUNK_X, CHUNK_Z);
    store.restoreColumn(CHUNK_X, MIN_SECTION_Y, CHUNK_Z, new SectionOcclusion[] {
        EmptyOcclusion.INSTANCE, SolidOcclusion.INSTANCE, EmptyOcclusion.INSTANCE}, null);

    SectionOcclusion published = store.section(0, 1, 0);
    assertNotNull(published);
    assertTrue(published.isOccludingLocal(1, 2, 3), "摘列后回放表必须清空，发布几何原样生效");
  }
}
