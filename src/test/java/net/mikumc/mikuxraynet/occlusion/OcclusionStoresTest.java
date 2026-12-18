package net.mikumc.mikuxraynet.occlusion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

/**
 * {@link OcclusionStores} 的分域语义测试：<b>同名区块在不同世界互不影响</b>。
 *
 * <p>这是「不分域就会把可见实体误藏」这一安全缺陷的守门用例：若哪天把外层维度去掉，本类会立刻失败。
 */
class OcclusionStoresTest {

  @Test
  void sameCoordinatesInDifferentWorldsDoNotLeak() {
    OcclusionStores stores = new OcclusionStores();
    // 主世界 (0,0) 实心；下界同名区块一片空
    stores.of("world").replaceSection(0, 0, 0, SolidOcclusion.INSTANCE);

    assertSame(SolidOcclusion.INSTANCE, stores.of("world").section(0, 0, 0),
        "主世界该段应保留自己的实心位图");
    assertNull(stores.lookup("world_nether"),
        "只写过主世界时，下界不应凭空出现一张表");
    assertNull(stores.of("world_nether").section(0, 0, 0),
        "下界同名区块必须查不到数据（fail-open → 可见），绝不套用主世界的位图");
  }

  @Test
  void writesToDifferentWorldsLandInDifferentTables() {
    OcclusionStores stores = new OcclusionStores();
    stores.of("world").replaceSection(0, 0, 0, SolidOcclusion.INSTANCE);
    BitmapOcclusion hole = new BitmapOcclusion();
    hole.setOccluding(0, 0, 0, true);
    stores.of("world_nether").replaceSection(0, 0, 0, hole);

    assertSame(SolidOcclusion.INSTANCE, stores.of("world").section(0, 0, 0),
        "主世界的表不得被下界的写入覆盖");
    assertSame(hole, stores.of("world_nether").section(0, 0, 0),
        "下界必须持有自己写入的那份位图");
    assertNotSame(stores.of("world"), stores.of("world_nether"),
        "不同世界必须是彼此独立的仓库实例");
  }

  @Test
  void lookupDoesNotCreateAndIsNullSafe() {
    OcclusionStores stores = new OcclusionStores();
    assertNull(stores.lookup("world"), "只读查询不得建表");
    assertEquals(0, stores.residentSections());
    assertNull(stores.lookup(null), "世界名为 null 时按「查不到」处理，不得抛异常");
    // of(null) 给出一张独立仓库：不得与真实世界混用
    assertNotNull(stores.of(null), "of(null) 必须给出一张独立仓库（供写入方使用）");
    assertNull(stores.lookup("world"), "of(null) 不得污染真实世界的键");
  }

  @Test
  void removeWorldReleasesOnlyThatWorld() {
    OcclusionStores stores = new OcclusionStores();
    stores.of("world").replaceSection(0, 0, 0, SolidOcclusion.INSTANCE);
    stores.of("world_nether").replaceSection(0, 0, 0, SolidOcclusion.INSTANCE);
    assertEquals(2, stores.residentSections());

    stores.removeWorld("world_nether");
    assertNull(stores.lookup("world_nether"), "被卸载世界的表必须整体释放");
    assertSame(SolidOcclusion.INSTANCE, stores.of("world").section(0, 0, 0),
        "卸载一个世界不得影响其它世界");
    assertNull(stores.lookup(null), "世界名为 null 的摘除是 no-op");
  }

  @Test
  void removedWorldStaysRetiredUntilReactivated() {
    OcclusionStores stores = new OcclusionStores();
    stores.of("room").replaceSection(0, 0, 0, SolidOcclusion.INSTANCE);
    stores.removeWorld("room");

    assertNull(stores.of("room"),
        "卸载后同名世界的在途写入不得重建表（否则旧几何会被当成新世界数据读走）");
    stores.reactivate("room");
    assertNotNull(stores.of("room"), "世界重新加载后必须能重建表（否则该世界永远没有遮挡数据）");
    assertNull(stores.of("room").section(0, 0, 0), "重建出来的是空表，不得残留旧世界的几何");
  }

  @Test
  void retiringStoreCannotBeRecreatedWhileItsWriteLockIsBusy() throws Exception {
    var stores = new OcclusionStores();
    OcclusionStore old = stores.of("room");
    old.restoreColumn(0, 0, 0, new SectionOcclusion[] {SolidOcclusion.INSTANCE});
    FutureTask<Void> retiring;
    OcclusionStore fresh;
    synchronized (writeMutex(old)) {
      retiring = blockedWriter(() -> {
        stores.removeWorld("room");
        return null;
      });
      assertTrue(old.isClosed());
      assertNull(stores.lookup("room"));
      assertNull(stores.of("room"), "旧表等写锁期间，迟到的建表任务必须看见墓碑");
      stores.reactivate("room");
      fresh = stores.of("room");
      assertNotNull(fresh);
      assertNotSame(old, fresh);
    }
    retiring.get(5, TimeUnit.SECONDS);
    assertEquals(0, old.loadedSectionCount());
    assertSame(fresh, stores.of("room"), "旧表清理结束不能再次注销新表");
  }

  @Test
  void writersQueuedBeforeCloseCannotRepopulateTheStore() throws Exception {
    var stores = new OcclusionStores();
    OcclusionStore old = stores.of("room");
    SectionOcclusion[] column = {SolidOcclusion.INSTANCE};
    FutureTask<Integer> patch, publish, fill;
    synchronized (writeMutex(old)) {
      patch = blockedWriter(() -> old.setBlocksOccluding(
          new int[] {1}, new int[] {2}, new int[] {3}, new boolean[] {true}, 1));
      publish = blockedWriter(() -> old.restoreColumn(0, 0, 0, column, new long[1]));
      fill = blockedWriter(() -> old.restoreMissingColumn(1, 0, 0, column));
      // 当前线程可重入写锁，保证关闭和清空先于三位排队写者。
      stores.removeWorld("room");
    }
    assertEquals(0, patch.get(5, TimeUnit.SECONDS).intValue());
    assertEquals(0, publish.get(5, TimeUnit.SECONDS).intValue());
    assertEquals(0, fill.get(5, TimeUnit.SECONDS).intValue());
    assertEquals(0L, old.patchGeneration());
    assertEquals(0L, old.patchStamps(0, 0, 0, 1)[0]);
    assertEquals(0, old.loadedSectionCount());
  }

  @Test
  void clearClosesOldReferencesAndLeavesTheRegistryReusable() {
    var stores = new OcclusionStores();
    OcclusionStore old = stores.of("room");
    stores.clear();
    old.restoreColumn(0, 0, 0, new SectionOcclusion[] {SolidOcclusion.INSTANCE});
    assertTrue(old.isClosed());
    assertEquals(0, old.loadedSectionCount());
    assertNull(stores.lookup("room"));
    assertNotSame(old, stores.of("room"));
  }

  // 反射只用于占住写锁以编排时序。建表、补丁、卸载与读取均调用生产入口。
  private static Object writeMutex(OcclusionStore store) throws ReflectiveOperationException {
    var field = OcclusionStore.class.getDeclaredField("writeMutex");
    field.setAccessible(true);
    return field.get(store);
  }

  private static <T> FutureTask<T> blockedWriter(Callable<T> operation) {
    var task = new FutureTask<>(operation);
    Thread thread = Thread.ofPlatform().daemon().start(task);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (thread.getState() != Thread.State.BLOCKED && !task.isDone()
        && System.nanoTime() - deadline < 0) {
      LockSupport.parkNanos(100_000L);
    }
    assertEquals(Thread.State.BLOCKED, thread.getState(), "写者必须已排队等待写锁");
    return task;
  }

  @Test
  void residentSectionsSumsAcrossWorldsAndClearEmptiesEverything() {
    OcclusionStores stores = new OcclusionStores();
    stores.of("world").replaceSection(1, 0, 1, SolidOcclusion.INSTANCE);
    stores.of("world").replaceSection(2, 0, 2, SolidOcclusion.INSTANCE);
    stores.of("world_nether").replaceSection(1, 0, 1, SolidOcclusion.INSTANCE);
    assertEquals(3, stores.residentSections(), "驻留数必须跨世界求和");

    stores.clear();
    assertEquals(0, stores.residentSections());
  }
}
