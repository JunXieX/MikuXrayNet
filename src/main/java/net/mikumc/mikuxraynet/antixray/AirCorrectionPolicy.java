package net.mikumc.mikuxraynet.antixray;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Material;

/** 面向普通幽灵方块的空气判定、可及距离和短时去重；不依赖矿物索引。 */
final class AirCorrectionPolicy {

  /** 每名玩家每 50ms 窗口最多纠正的格数（防连点/持续挖掘打出包风暴）。 */
  static final int MAX_CORRECTIONS_PER_WINDOW = 4;

  /** 同一坐标的去重窗口数（1 窗口 = 50ms）：窗口内的重复包只纠正一次。 */
  static final int DEDUPE_WINDOWS = 2;

  /** 一个窗口的时长（纳秒）。封包线程不读服务端 tick，用单调时钟分桶即可。 */
  static final long WINDOW_NANOS = 50_000_000L;

  private AirCorrectionPolicy() {
  }

  /** 当前窗口号（单调递增；只用于分桶，不要求与服务器 tick 对齐）。 */
  static long window(long nanoTime) {
    return nanoTime / WINDOW_NANOS;
  }

  /** 26.2 的三种空气；使用枚举常量判别不触发 Bukkit 方块注册表加载。 */
  static boolean isAirTarget(Material material) {
    return material == Material.AIR || material == Material.CAVE_AIR || material == Material.VOID_AIR;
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

  /** 当前窗口和前一窗口合计至多八次放行；只保留这些坐标，历史点击不会冲掉仍有效的去重记录。 */
  static final class Limiter {
    private static final int HISTORY = MAX_CORRECTIONS_PER_WINDOW * DEDUPE_WINDOWS;
    private final ConcurrentHashMap<UUID, PlayerWindow> players = new ConcurrentHashMap<>();

    static long pack(int x, int y, int z) {
      return ((long) (x & 0x3FFFFFF) << 38) | ((long) (y & 0xFFF) << 26) | (z & 0x3FFFFFF);
    }

    Claim claim(UUID player, long window, int x, int y, int z) {
      if (player == null) {
        return Claim.RATE_LIMITED;
      }
      return players.computeIfAbsent(player, ignored -> new PlayerWindow()).claim(window, pack(x, y, z));
    }

    void clearPlayer(UUID player) {
      if (player != null) {
        players.remove(player);
      }
    }

    int trackedPlayers() {
      return players.size();
    }

    private static final class PlayerWindow {
      private final long[] coordinates = new long[HISTORY];
      private final long[] timestamps = new long[HISTORY];
      private int historySize, next, granted;
      private long window = Long.MIN_VALUE;

      synchronized Claim claim(long observedWindow, long coordinate) {
        if (observedWindow > window) {
          window = observedWindow;
          granted = 0;
        }
        for (int i = 0; i < historySize; i++) {
          if (coordinate == coordinates[i] && window - timestamps[i] < DEDUPE_WINDOWS) {
            return Claim.DUPLICATE;
          }
        }
        if (granted == MAX_CORRECTIONS_PER_WINDOW) {
          return Claim.RATE_LIMITED;
        }
        coordinates[next] = coordinate;
        timestamps[next] = window;
        next = (next + 1) % HISTORY;
        historySize = Math.min(HISTORY, historySize + 1);
        granted++;
        return Claim.GRANTED;
      }
    }
  }
}