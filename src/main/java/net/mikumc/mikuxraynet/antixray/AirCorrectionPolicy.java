package net.mikumc.mikuxraynet.antixray;

import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Material;

/**
 * 「挖掘/右键命中服务端空气」幽灵格的<b>纯判定、准星几何与限频</b>：不读世界、不发包、不碰封包对象，
 * 因此既可在封包线程（Netty）安全调用，也能离线单测。
 *
 * <p><b>事故形态与为什么这条路径必须存在</b>：客户端显示某格有方块、服务端早就是空气（真机报告是<b>普通沙</b>）。
 * 玩家对着它挖掘时服务端查不到方块，<b>不会派发任何 Bukkit 事件</b>（{@code BlockDamageEvent}/{@code BlockBreakEvent}
 * 只在真实方块上派发），既有的 {@code revealDigTarget} 因此永远等不到这次点击。要感知「客户端以为这里有方块」
 * 只能看入站包（{@code BLOCK_DIG} / {@code USE_ITEM_ON}）。
 *
 * <p><b>为什么判定里没有「矿物伪装索引 / 已显形集合 / 预显开关」</b>：事故是普通沙，它的空气格<b>不在</b>伪装清单里；
 * 把这几个当必要条件，真实故障会在第一道闸门就早退、永远修不到。纠正包改用<b>随包身份标记</b>
 * （{@code ReplayPackets}）让出站观察者跳过，因此连坐标回显也不需要——同格随后的真实放置不会被吞。
 *
 * <p><b>红线</b>：
 * <ul>
 *   <li><b>只回发真实空气</b>：{@link #isAirTarget(Material)} 为假一律不发。若允许回发真实方块，改过的客户端只要
 *       对任意坐标狂发挖掘包，就能让服务端把真实方块状态逐格告诉它——那是一条按需透视通道。空气不携带矿脉信息。</li>
 *   <li><b>必须沿准星、且没有隔墙</b>：{@link #rayEnterDistance} 要求目标格真的落在视线上，调用方再用射线确认
 *       「眼睛到该格之间没有遮挡」——因此不可能用伪造坐标拿到<b>墙后/远处</b>方块的状态。</li>
 *   <li><b>只发给发起玩家</b>：{@code Player#sendBlockChange} 单播，不改世界、不广播。</li>
 *   <li><b>不过滤原输入</b>：入站包不取消、不改写；本层只读坐标。</li>
 * </ul>
 */
final class AirCorrectionPolicy {

  /** 每名玩家每 50ms 窗口最多纠正的格数（防连点/持续挖掘打出包风暴）。 */
  static final int MAX_CORRECTIONS_PER_WINDOW = 4;

  /** 同一坐标的去重窗口数（1 窗口 = 50ms）：窗口内的重复包只纠正一次。 */
  static final int DEDUPE_WINDOWS = 2;

  /** 单玩家去重表条目上限：超出即整体清空（只让下一次多纠正一遍，不影响正确性）。 */
  static final int DEDUPE_MAX = 64;

  /** 一个窗口的时长（纳秒）。封包线程不读服务端 tick，用单调时钟分桶即可。 */
  static final long WINDOW_NANOS = 50_000_000L;

  private AirCorrectionPolicy() {
  }

  /** 当前窗口号（单调递增；只用于分桶，不要求与服务器 tick 对齐）。 */
  static long window(long nanoTime) {
    return nanoTime / WINDOW_NANOS;
  }

  /**
   * 只有服务端确认为<b>空气</b>的目标格才允许回发。
   *
   * <p>{@link Material#isAir()} 覆盖 {@code AIR} / {@code CAVE_AIR} / {@code VOID_AIR}（客户端都渲染为空气）；
   * 流体、雪层、草等都不是空气——回发它们没有纠正意义，只会让客户端少看到一层。
   */
  static boolean isAirTarget(Material material) {
    return material != null && material.isAir();
  }

  /**
   * 区域线程上的<b>全部</b>闸门：八项全真才允许回发；入参全是纯值，便于把「哪一条拦住了」逐条钉在单测里。
   *
   * <p>顺序即生产调用顺序（便宜的在前、读世界的在后）。任何一项为假都必须<b>立刻</b>放弃——尤其是
   * {@code ownsChunk}（Folia 跨区域读世界会先打 ERROR 再抛）与 {@code chunkSent}（客户端还没这个区块时发的包
   * 会被丢弃）。
   *
   * @param pathLive 纠正器在运行（未停用）
   * @param sessionSameWorld 与入站包同一会话、同一世界（见 {@code DigAirCorrector} 的两重校验：
   *                         实体调度器本身保证「退役实体的任务不执行」＝同一连接；这里比对世界快照）
   * @param ownsChunk 当前线程拥有目标区块（Folia 归属校验；Paper 恒真）
   * @param chunkLoaded 目标区块已加载
   * @param chunkSent 该玩家已收到该区块（否则回发包会被客户端丢弃）
   * @param inReach 目标格在可及距离内（6.5 格，与挖掘显形同一口径）
   * @param onCrosshairPath 目标格落在准星视线上、且眼睛到该格之间没有遮挡（见 {@link #rayEnterDistance}）
   * @param airTarget 服务端读到的方块状态是空气（{@link #isAirTarget}）
   */
  static boolean eligible(boolean pathLive, boolean sessionSameWorld, boolean ownsChunk, boolean chunkLoaded,
      boolean chunkSent, boolean inReach, boolean onCrosshairPath, boolean airTarget) {
    return pathLive && sessionSameWorld && ownsChunk && chunkLoaded && chunkSent && inReach
        && onCrosshairPath && airTarget;
  }

  /**
   * 同一会话/同一世界<b>代次</b>：{@code sameContextInstance} 由调用方比对
   * {@link net.mikumc.mikuxraynet.util.PlayerWorldIndex.WorldContext} 的实例相等得出（同身份重复发布复用同一实例，
   * 因此引用相等即同代次），{@code worldInstanceMatches} 再核一次世界对象本身。
   *
   * <p><b>为什么要代次而不只是世界名</b>：玩家 A→B→A 时世界名会回到原值，但期间发布过新上下文（新代次），
   * 入站包属于<b>旧</b>会话。只比对名字会把旧世界的坐标当成当前世界的坐标去读——正是要挡的串世界。
   */
  static boolean sameSession(boolean sameContextInstance, boolean worldInstanceMatches,
      String packetWorldName, String liveWorldName) {
    return sameContextInstance && worldInstanceMatches && packetWorldName != null
        && packetWorldName.equals(liveWorldName);
  }

  /** 原版默认方块交互距离（生存）。仅在读不到属性时使用——<b>不</b>把 6.5 当作生存可及。 */
  static final double FALLBACK_BLOCK_INTERACTION_RANGE = 4.5D;

  /** 本功能的硬上限：任何属性值都不得把纠正范围放大到 6.5 格以上（角落/墙角射线的安全余量）。 */
  static final double MAX_BLOCK_INTERACTION_RANGE = 6.5D;

  /**
   * 由玩家当前 {@code minecraft:player.block_interaction_range} 属性值求实际可及距离。
   *
   * <p>用<b>玩家自己的</b>方块交互距离（而不是写死 6.5）：服务端改过属性、装了改距插件、或创造模式下的差异
   * 都以实况为准；读不到（属性实例缺失 / 异常 / 非正数 / NaN）退回原版默认 4.5，仍受 6.5 硬上限约束。
   */
  static double interactionReach(double attributeValue) {
    if (!(attributeValue > 0.0D) || Double.isInfinite(attributeValue)) {
      return FALLBACK_BLOCK_INTERACTION_RANGE;
    }
    return Math.min(attributeValue, MAX_BLOCK_INTERACTION_RANGE);
  }

  /**
   * 视线在 XZ 平面上扫过的<b>区块列包围盒</b>：{@code {minChunkX, maxChunkX, minChunkZ, maxChunkZ}}。
   *
   * <p>6.5 格最多跨 1 条边界，因此每轴至多 2 列（合计至多 2×2）。<b>不能用「起点/中点/终点」抽样</b>：
   * 视线从一个区块的角点斜穿到对角区块时，中点落在对角列上，两侧的 (minX,maxZ)、(maxX,minZ) 两列会被
   * 抽样漏掉，而射线恰恰可能擦过它们的方块。
   */
  static int[] segmentChunkBounds(double x0, double z0, double x1, double z1) {
    int chunkX0 = floorBlock(x0) >> 4;
    int chunkX1 = floorBlock(x1) >> 4;
    int chunkZ0 = floorBlock(z0) >> 4;
    int chunkZ1 = floorBlock(z1) >> 4;
    return new int[] {Math.min(chunkX0, chunkX1), Math.max(chunkX0, chunkX1),
        Math.min(chunkZ0, chunkZ1), Math.max(chunkZ0, chunkZ1)};
  }

  private static int floorBlock(double coordinate) {
    return (int) Math.floor(coordinate);
  }

  /** 列是否可用（已加载且归属当前线程）——由调用方提供，纯函数只负责遍历。 */
  @FunctionalInterface
  interface ColumnProbe {
    boolean ready(int chunkX, int chunkZ);
  }

  /** 包围盒内的<b>每一列</b>都可用才返回 {@code true}（漏一列就可能跨 region 读世界）。 */
  static boolean allColumnsReady(int[] bounds, ColumnProbe probe) {
    if (bounds == null || bounds.length < 4 || probe == null) {
      return false;
    }
    for (int chunkX = bounds[0]; chunkX <= bounds[1]; chunkX++) {
      for (int chunkZ = bounds[2]; chunkZ <= bounds[3]; chunkZ++) {
        if (!probe.ready(chunkX, chunkZ)) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * 视线进入目标格 AABB 的距离（视线参数 {@code t}，格内为 0）：
   * 返回 {@code < 0} 表示这条射线<b>不穿过</b>该格。
   *
   * <p>用标准的 slab 相交：三轴分别求进入/离开参数并取交集。方向分量为 0 时要求原点已落在该轴区间内。
   * 只做几何，不读世界——调用方据此再用 {@code rayTraceBlocks} 确认「进入该格之前没有遮挡」。
   *
   * <p>返回 0 有两种情形：眼睛就在该格内（此时「是否被挡」由调用方的射线判定），或进入点在原点之前
   * 但出射点仍在原点之后（同样由调用方处理）。两种都是保守方向（不会因此多发一个包）。
   */
  static double rayEnterDistance(double ox, double oy, double oz, double dx, double dy, double dz,
      int x, int y, int z) {
    double tMin = Double.NEGATIVE_INFINITY;
    double tMax = Double.POSITIVE_INFINITY;
    double[] axis = slab(ox, dx, x);
    if (axis == null) {
      return -1.0D;
    }
    tMin = Math.max(tMin, axis[0]);
    tMax = Math.min(tMax, axis[1]);
    axis = slab(oy, dy, y);
    if (axis == null) {
      return -1.0D;
    }
    tMin = Math.max(tMin, axis[0]);
    tMax = Math.min(tMax, axis[1]);
    axis = slab(oz, dz, z);
    if (axis == null) {
      return -1.0D;
    }
    tMin = Math.max(tMin, axis[0]);
    tMax = Math.min(tMax, axis[1]);
    if (tMax < 0.0D || tMin > tMax) {
      return -1.0D;
    }
    return tMin < 0.0D ? 0.0D : tMin;
  }

  /** 单轴 slab：{@code [o+t*d 落在 [cell, cell+1]]} 的参数区间；平行且原点在区间外时返回 {@code null}。 */
  private static double[] slab(double origin, double direction, int cell) {
    if (Math.abs(direction) < 1.0E-12D) {
      return origin < cell || origin > cell + 1.0D ? null : new double[] {Double.NEGATIVE_INFINITY,
          Double.POSITIVE_INFINITY};
    }
    double t1 = (cell - origin) / direction;
    double t2 = (cell + 1.0D - origin) / direction;
    return t1 <= t2 ? new double[] {t1, t2} : new double[] {t2, t1};
  }

  /** 封包线程上的领额度结果（分项计数，避免把「限频」与「去重」混成一个数）。 */
  enum Claim {
    /** 允许调度到区域线程继续判定。 */
    GRANTED,
    /** 同一坐标在去重窗口内已处理过。 */
    DUPLICATE,
    /** 本窗口额度已用完。 */
    RATE_LIMITED
  }

  /**
   * 每玩家「窗口额度 + 同坐标短窗口去重」（纯内存，封包线程安全）。
   *
   * <p>判重与扣额度必须在<b>同一临界区</b>完成：分开做时，同一玩家在 Folia 上的两个区域线程并发领额度会把上限
   * 突破成「上限 × 并发数」（与 {@code ProximityRevealer.TickQuota} 同一条理由）。这里按玩家加锁，玩家之间互不阻塞。
   */
  static final class Limiter {

    /** 槽位：[窗口号, 剩余额度]；窗口号变化即自动重置。 */
    private final ConcurrentHashMap<UUID, long[]> slots = new ConcurrentHashMap<>();
    /** 去重表：打包坐标 -> 最近一次处理的窗口号。 */
    private final ConcurrentHashMap<UUID, LinkedHashMap<Long, Long>> recent = new ConcurrentHashMap<>();

    /** 打包坐标 {@code x:26 | y:12 | z:26}（与工程内其它坐标键同一编码，负数安全）。 */
    static long pack(int x, int y, int z) {
      return ((long) (x & 0x3FFFFFF) << 38) | ((long) (y & 0xFFF) << 26) | (z & 0x3FFFFFF);
    }

    /** 领一次「纠正额度」；同一玩家同一坐标在去重窗口内只允许一次。 */
    Claim claim(UUID player, long window, int x, int y, int z) {
      if (player == null) {
        return Claim.RATE_LIMITED;
      }
      long key = pack(x, y, z);
      LinkedHashMap<Long, Long> seen = recent.computeIfAbsent(player, ignored -> new LinkedHashMap<>());
      long[] slot = slots.computeIfAbsent(player, ignored -> new long[] {Long.MIN_VALUE, 0L});
      synchronized (slot) {
        Long last = seen.get(key);
        if (last != null && window - last < DEDUPE_WINDOWS) {
          return Claim.DUPLICATE;
        }
        int available = slot[0] == window ? (int) slot[1] : MAX_CORRECTIONS_PER_WINDOW;
        if (available <= 0) {
          return Claim.RATE_LIMITED;
        }
        // 只有真正放行才记账：被额度拒掉的坐标下一窗口仍可重试，不该先占住去重位
        slot[0] = window;
        slot[1] = available - 1;
        if (seen.size() >= DEDUPE_MAX) {
          seen.clear();
        }
        seen.put(key, window);
        return Claim.GRANTED;
      }
    }

    /** 玩家退出：清掉其槽位与去重表（随玩家数有界，不跨会话残留）。 */
    void clearPlayer(UUID player) {
      if (player == null) {
        return;
      }
      slots.remove(player);
      recent.remove(player);
    }

    /** 当前有槽位的玩家数（诊断/测试用）。 */
    int trackedPlayers() {
      return slots.size();
    }
  }
}