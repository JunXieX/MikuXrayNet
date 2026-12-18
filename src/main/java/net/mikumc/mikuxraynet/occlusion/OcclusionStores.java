package net.mikumc.mikuxraynet.occlusion;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按世界分域的遮挡数据仓库注册表：每个世界一张独立的 {@link OcclusionStore}。
 *
 * <p><b>为什么必须有这一层（本类存在的唯一理由）</b>：{@link OcclusionStore} 的键只有
 * 「区块坐标 + section 高度」——64 位键已被水平 28 位 + sectionY 8 位 + 水平 28 位占满，塞不下
 * 第四个字段（世界维度）。而本插件是<b>全服单例</b>：反矿透改写与异步射线同时服务多个世界。
 * 若把各世界的 section 混在同一张表里，主世界 (0,0) 与下界 (0,0) 的几何会互相覆盖
 * （后写入者胜）——把下界的实心位图读成主世界的「完全遮挡」，会把<b>本可见的实体隐藏起来</b>，
 * 这是安全方向错误的缺陷（多世界服务器上必然触发，因为出生点附近两个世界的同名区块通常都在加载）。
 *
 * <p><b>为什么外层键用世界名而不是世界 UUID</b>：写入方（反矿透改写工作线程）只拿得到世界名
 * （{@code RewriteTask#worldName}）；取 UUID 要调 Bukkit API，那是工作线程的禁区。世界名由服务端
 * 保证唯一，读取方（实体线程）同样只读一次 {@code World#getName()}，两侧口径天然一致、无需换算。
 *
 * <p><b>线程模型</b>：外层表是 {@link ConcurrentHashMap}（{@link #of} 允许改写工作线程懒建），
 * 内层各 {@link OcclusionStore} 自身是 SWMR（写串行、读无锁）。射线工作线程只走
 * {@link #lookup(String)} 只读查询，绝不建表。
 */
public final class OcclusionStores {

  private final ConcurrentHashMap<String, OcclusionStore> byWorld = new ConcurrentHashMap<>();
  // 只串行化首次建表、摘表和重新启用。已有表的查询不参与世界生命周期锁。
  private final Object lifecycle = new Object();

  /**
   * 已卸载、但尚未重新加载的世界名。
   *
   * <p><b>为什么需要墓碑</b>：卸载时 {@link #removeWorld} 只是把表摘掉并置 closed，而在途的改写任务
   * （已入池、排队 1~10 ms）随后还会调 {@link #of(String)} 建表——没有墓碑就会<b>原地重建</b>一张未关闭的
   * 新表，把旧世界的几何写进去；同名世界重新加载时它会被当成新世界数据读走（该显示却多藏）。
   * 墓碑由 {@link #reactivate(String)}（世界加载事件）解除，之后的写才允许建新表。
   */
  private final Set<String> retired = new HashSet<>(); // 仅在 lifecycle 锁内访问

  /**
   * 取（必要时懒建）某世界的仓库；供<b>写入方</b>（建表 / 方块补丁）使用。
   *
   * <p>{@code worldName} 为 {@code null} 时给出一张独立仓库（不与任何真实世界混），
   * 使「世界名未知」也不会污染真实世界的数据。
   *
   * @return {@code null} 表示该世界已卸载且尚未重新加载：调用方必须按「本次无数据」处理（丢弃写入）
   */
  public OcclusionStore of(String worldName) {
    String key = worldName == null ? "" : worldName;
    OcclusionStore store = byWorld.get(key);
    if (store != null) {
      return store;
    }
    synchronized (lifecycle) {
      return retired.contains(key) ? null : byWorld.computeIfAbsent(key, name -> new OcclusionStore());
    }
  }

  /** 只读查询某世界的仓库；不存在返回 {@code null}（射线按「无遮挡数据」fail-open 处理）。 */
  public OcclusionStore lookup(String worldName) {
    return worldName == null ? null : byWorld.get(worldName);
  }

  /** 整体摘除某世界（世界卸载 / 世界失效）：其全部 section 位图随之释放。 */
  public void removeWorld(String worldName) {
    if (worldName == null) {
      return;
    }
    OcclusionStore removed;
    synchronized (lifecycle) {
      // 摘表和立墓碑对建表方是一次操作，不能在清理旧表期间重建同名表。
      removed = byWorld.remove(worldName);
      retired.add(worldName);
    }
    if (removed != null) {
      // 清理可能等待在途的整列写入，避免在这里阻塞其他世界的首次建表。
      removed.closeAndClear();
    }
  }

  /** 世界已（重新）加载：解除墓碑，允许为该世界名重建遮挡表。 */
  public void reactivate(String worldName) {
    if (worldName != null) {
      synchronized (lifecycle) {
        retired.remove(worldName);
      }
    }
  }

  /** 清空全部世界（插件停用 / 反矿透整体重建）。 */
  public void clear() {
    OcclusionStore[] detached;
    synchronized (lifecycle) {
      detached = byWorld.values().toArray(OcclusionStore[]::new);
      byWorld.clear();
      retired.clear();
    }
    for (OcclusionStore store : detached) {
      store.closeAndClear();
    }
  }

  /** 当前驻留的 section 条目总数（诊断用，近似值；跨世界求和）。 */
  public int residentSections() {
    int total = 0;
    for (OcclusionStore store : byWorld.values()) {
      total += store.loadedSectionCount();
    }
    return total;
  }
}
