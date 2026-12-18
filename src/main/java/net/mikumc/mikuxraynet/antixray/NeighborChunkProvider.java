package net.mikumc.mikuxraynet.antixray;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import net.mikumc.mikuxraynet.bootstrap.BukkitOcclusion;
import org.bukkit.ChunkSnapshot;
import org.bukkit.World;

/**
 * 邻区块贴边快照提供者：只抓取 4 个水平邻区块「贴边那一层」（1 格厚）的遮挡信息，用于消除区块边界泄漏。
 *
 * <p><b>为什么需要它</b>：6 面遮挡判定在区块边界处必须知道邻块方块，否则只能保守判为「暴露」——结果就是
 * 区块边界那一圈方块永远不伪装，透视客户端可沿 16×16 网格线看到矿物。缺口只在「邻块数据缺失」时出现，
 * 因此本类既负责抓取，也把「缺失」这件事显式暴露给调用方按策略处理。
 *
 * <p><b>线程纪律</b>：{@link #capture(World, int, int)} 会访问 Bukkit 世界，<b>只能</b>在主线程 / Folia
 * 区域线程调用；{@link #cached(String, int, int)} 与返回的 {@link NeighborEdges} 是纯数据，可在工作线程
 * 任意读取。本类不持有 World / Chunk / Player 引用（键只有世界名与两个整数），世界卸载时整体失效即可。
 *
 * <p><b>一次抓取、稳定读取</b>：生产路径先用 {@code Chunk#getChunkSnapshot(true,false,false)} 把每个邻块
 * 抓成一份快照（一次复制该区块的方块数据与高度图），随后所有逐格读取都走快照的区块内数组查询——
 * 不再经世界→区块解析（遮挡判定查构造期按 {@code Material} 预计算的真值表，见
 * {@link BukkitOcclusion.MaterialTable}：逐格取该状态的逐状态真值并套用 {@code occlusion.extra-*} 覆盖，
 * 但不做名字归一化、不查覆盖表哈希）。快照只在本
 * 方法内短暂存活，不进入缓存，抓取逻辑仍可离线构造桩验证（见 {@link SideSnapshot}）。
 *
 * <p><b>按列高度上界裁剪扫描</b>：每列先问一次该列的「最高非空气方块」Y（生产实现直接读快照自带
 * 高度图 {@code ChunkSnapshot#getHighestBlockYAt}），只读到那一格为止——上界之上必是空气、必不遮挡，
 * 位保持 0，与逐格读的结果<b>逐格等价</b>。主世界 384 高度里通常只有下半部分有方块，这一步省掉大部分
 * 读取（见 {@link #capturePlane} 的说明与 {@code antixray.yml} 中 {@code neighbors} 段的代价标注）。
 * 上界查询本身极便宜，失败时该列退回全高度扫描，只损失优化、不改变结果。
 *
 * <p><b>容量与过期</b>：近似 LRU 有界缓存，键为 {@code (世界名, chunkX, chunkZ)}；每格只占 1 bit，
 * 故每条约 {@code 4 × 16 × 世界高度 / 8} 字节 = {@code 4 × 高度 / 2} 字节
 * （主世界 384 高度约 3 KB），默认上限见 {@code antixray.yml} 的 {@code neighbors.cache-maximum-size}。
 *
 * <p><b>并发</b>：读取（{@link #cached}）走无锁 {@link ConcurrentHashMap}，只写条目上 volatile 的
 * second-chance 位；写入与淘汰（{@link #putCache}）在 {@link #clockLock} 内串行维护一条 CLOCK 环形
 * 队列（近似 LRU，与 {@link RewriteCache} 同一套手法）。这样 ProtocolLib 异步封包线程与所有改写工作
 * 线程可并发读取，{@code mode=enclosed} 下不再被全局 monitor 逐个串行化。
 *
 * <p><b>为什么还要 TTL</b>：快照里的平面可能含 {@code null}（邻块未加载 / Folia 跨区域 / 世界卸载），
 * 也可能在抓取后因邻块被挖开/放置而失真。<b>方块变更不会使本缓存失效</b>（不像改写缓存有内容指纹），
 * 若永久缓存，边界遮挡判定会长期失真（仅 {@code mode=enclosed} 用到）。因此每条快照带一个<b>写入时刻</b>
 * 起算的短 TTL（{@link #DEFAULT_CACHE_TTL_MILLIS}）：到期后按未命中处理并重抓，fail-open 语义不变
 * （取不到仍按既有缺失策略处理）。
 */
public final class NeighborChunkProvider {

  /** 遮挡查询（实现方必须只在允许的线程上访问世界；单测可注入假实现）。 */
  @FunctionalInterface
  interface OcclusionQuery {
    boolean isOccluding(int x, int y, int z);
  }

  /** 邻区块是否已加载（避免抓取时触发同步加载导致主线程卡顿）。 */
  @FunctionalInterface
  interface ChunkLoadedCheck {
    boolean isLoaded(int chunkX, int chunkZ);
  }

  /**
   * 列高度上界查询：返回该列<b>最高非空气方块</b>的 Y（该列在世界上界内没有方块时返回世界最低 Y 之下）。
   *
   * <p>生产实现读邻块快照自带的高度图（{@code ChunkSnapshot#getHighestBlockYAt}，直接读高度图数组，
 * 不做逐格扫描）；单测可注入假实现。语义要求只有一条：<b>返回值的上方不许再出现非空气方块</b>——
 * 上界之上必为空气，也就必不遮挡。
   */
  @FunctionalInterface
  interface ColumnTopQuery {
    int topNonAirY(int x, int z);
  }

  /**
   * 邻块贴边数据来源：生产实现包一层 {@link ChunkSnapshot}（区块内坐标，一次抓取、稳定读取），
   * 单测可注入桩以离线验证「世界坐标 → 邻块区块内坐标」的换算。
   */
  interface SideSnapshot {
    /** 区块内坐标（localX 0..15、localY 0..世界高度-1、localZ 0..15）的方块是否完全遮挡。 */
    boolean isOccluding(int localX, int localY, int localZ);

    /** 区块内列 (localX, localZ) 的最高非空气方块的世界 Y（快照自带高度图）。 */
    int highestBlockY(int localX, int localZ);
  }

  private static final int SIDE_LENGTH = 16;

  /**
   * 快照缓存的默认 TTL（毫秒，从写入时刻起算）。
   *
   * <p>取 30 秒：够短，能在邻块被挖开/放置、或邻块从「未加载」变为「已加载」后较快重建；
   * 又够长，不会每次巡检都触发重抓（单次抓取约 0.776 ms，且只在 {@code mode=enclosed} 世界发生）。
   */
  static final long DEFAULT_CACHE_TTL_MILLIS = 30_000L;

  /**
   * 每次新建条目时摊还清理的环节点数上限（与 {@link RewriteCache} 同一取舍）。
   *
   * <p>为什么要「摊还」而非一次性全扫：全扫是 O(n)、会把并发回填重新串行化；固定小常数让每次
   * {@link #putCache} 只付 O(1)。环上 n 个节点约需 n/该常数 次写入被完整巡检一遍。取 8 是在
   * 「死节点 / 过期冷条目回收及时性」与「单次写入开销」之间的折中。
   */
  private static final int CLEANUP_NODES_PER_PUT = 8;

  private final int cacheMaximumSize;
  private final long cacheTtlNanos;
  private final LongSupplier nanoClock;
  /**
   * 伪装口径的预计算真值表（构造期由 {@code occlusion.extra-*} 经
   * {@link BukkitOcclusion.MaterialTable#build} 一次建好，之后只读）。
   *
   * <p><b>为什么边界邻块也要用它</b>：邻块贴边位的遮挡判定必须与 {@code ObfuscationProcessor} 内部经
   * {@link net.mikumc.mikuxraynet.registry.BlockStateRegistry#isOccluding} 的伪装判定<b>同源</b>——否则
   * 覆盖表（如把某个方块名声明为遮挡）只作用于区块内部，边界那一圈会得出相反结论而泄漏。
   *
   * <p><b>为什么是表而不是逐格查规则</b>：{@code mode=enclosed} 下每个区块要读四条贴边层（真实地形常有上千格），
   * 逐格调规则意味着每格一次名字归一化（{@code trim()/toLowerCase()/去命名空间}各新建字符串）与两次覆盖表
   * 哈希查找。表把这些代价提到构造期，逐格只剩「取 Material + 读该状态真值 + 数组下标」。
   */
  private final BukkitOcclusion.MaterialTable materialTable;

  /** 主存储：读取完全无锁。 */
  private final ConcurrentHashMap<ChunkKey, CacheEntry> entries = new ConcurrentHashMap<>();
  /**
   * second-chance 环形队列（CLOCK 手）。只在「真正新建条目」与失效方法的同步块内增删；同键覆盖与
   * 读取路径均不碰它，因此读路径不需要任何锁。队首是「最久未被再访问」的淘汰候选。
   */
  private final ArrayDeque<CacheEntry> clockQueue = new ArrayDeque<>();
  /**
   * CLOCK 环形队列 / 淘汰结构的专用锁。
   *
   * <p><b>为什么从「方法级 {@code synchronized (cache)}」缩小到这把锁</b>：旧实现对访问序
   * {@code LinkedHashMap} 的读（{@link #cached}）与写（{@link #putCache}）都加全局 monitor，而本缓存
   * 会被 ProtocolLib 异步封包线程与所有改写工作线程读取，{@code mode=enclosed} 下所有工作线程因此被
   * 逐个串行化。读取改走 {@code ConcurrentHashMap} 后完全不加锁，真正需要互斥的只剩「环形队列增删 +
   * 淘汰扫描」，故收敛到本锁。
   */
  private final Object clockLock = new Object();

  /** 缓存键：只含不可变类型，不钉住世界对象。 */
  private record ChunkKey(String worldName, int chunkX, int chunkZ) {
  }

  /** 缓存条目：快照 + 到期时刻（纳秒）。{@code expiresAtNanos == Long.MAX_VALUE} 表示永不过期。 */
  private static final class CacheEntry {
    private final ChunkKey key;
    /** 值可被同键覆盖（原地更新），避免覆盖时在环形队列里留下重复节点。 */
    private volatile NeighborEdges edges;
    private volatile long expiresAtNanos;
    /** second-chance 位：被读取过即置 true；淘汰扫描时给一次「第二次机会」。 */
    private volatile boolean referenced;

    private CacheEntry(ChunkKey key, NeighborEdges edges, long expiresAtNanos) {
      this.key = key;
      this.edges = edges;
      this.expiresAtNanos = expiresAtNanos;
      this.referenced = false;
    }
  }

  public NeighborChunkProvider(int cacheMaximumSize) {
    this(cacheMaximumSize, DEFAULT_CACHE_TTL_MILLIS, System::nanoTime, Set.of(), Set.of());
  }

  /**
   * 生产构造：额外带上伪装口径的用户覆盖表（{@code occlusion.extra-*}），使边界邻块与区块内部判定同源。
   *
   * @param extraOccluding    额外视为「遮挡」的方块名（可为 {@code null}/空）
   * @param extraNonOccluding 额外视为「不遮挡」的方块名（可为 {@code null}/空）
   */
  public NeighborChunkProvider(int cacheMaximumSize, Collection<String> extraOccluding,
      Collection<String> extraNonOccluding) {
    this(cacheMaximumSize, DEFAULT_CACHE_TTL_MILLIS, System::nanoTime, extraOccluding,
        extraNonOccluding);
  }

  /** 测试专用：额外注入时间源，便于离线验证过期语义（无需真实等待）。 */
  NeighborChunkProvider(int cacheMaximumSize, long cacheTtlMillis, LongSupplier nanoClock) {
    this(cacheMaximumSize, cacheTtlMillis, nanoClock, Set.of(), Set.of());
  }

  private NeighborChunkProvider(int cacheMaximumSize, long cacheTtlMillis, LongSupplier nanoClock,
      Collection<String> extraOccluding, Collection<String> extraNonOccluding) {
    this.cacheMaximumSize = Math.max(1, cacheMaximumSize);
    this.cacheTtlNanos = cacheTtlMillis <= 0 ? 0L : cacheTtlMillis * 1_000_000L;
    this.nanoClock = nanoClock;
    // 规则在构造期（唯一的规则重建点）一次性折进真值表：运行期逐格只查表，不再归一化名字/查覆盖表。
    // 与既有语义一致：occlusion.extra-* 改动需要重启（ReloadCoordinator 已把「遮挡规则表」列为需重启项）。
    this.materialTable = BukkitOcclusion.MaterialTable.build(extraOccluding, extraNonOccluding);
  }

  /**
   * 读取已缓存的快照；未命中或已过期返回 {@code null}（不做任何 Bukkit 访问，可在任意线程调用）。
   *
   * <p>过期条目在读取时移除（<b>bin 锁内复核后才删</b>，见 {@link #putCache} 的竞态说明）；
   * 若复核期间被并发刷新，则采用新值、省一次重抓。
   */
  public NeighborEdges cached(String worldName, int chunkX, int chunkZ) {
    // 无锁读取：不再获取全局 monitor，也不再改动 LRU 链表（改由 volatile second-chance 位近似）。
    // 注意：本类的 ChunkKey 是私有的 record（仅本缓存使用），与 antixray.ChunkKey 同名但不同类，
    // 因此不能复用后者的 Probe；逐次 new 是这里的既定成本（每包 1~3 个短命对象，可接受）。
    ChunkKey key = new ChunkKey(worldName, chunkX, chunkZ);
    CacheEntry entry = entries.get(key);
    if (entry == null) {
      return null;
    }
    if (!isExpired(entry, nanoClock.getAsLong())) {
      // 打标「被访问过」：仅写 volatile 位，无需加锁；淘汰扫描据此给一次「第二次机会」（近似 LRU）。
      entry.referenced = true;
      return entry.edges;
    }
    // 已过期：computeIfPresent 在 CHM 的 bin 锁内复核「当前值仍过期」才移除——与 putCache 的
    // 同键刷新（同样在 bin 锁内）互斥。旧实现是「锁外判过期 → remove(key, entry)」：刷新可插入
    // 两者之间，value 匹配仍命中同一对象，把刚刷新的条目整个误删（1.8.0 引入的竞态）。
    // 复核未删（已被刷新 / 键已被重建）时 computeIfPresent 返回存活值——直接采用，不浪费重抓。
    CacheEntry current = entries.computeIfPresent(key,
        (k, v) -> isExpired(v, nanoClock.getAsLong()) ? null : v);
    if (current == null) {
      return null;
    }
    current.referenced = true;
    return current.edges;
  }

  /**
   * 在主线程 / Folia 区域线程抓取该区块 4 个水平邻块的贴边层并写入缓存。
   *
   * @return 快照；个别邻块不可用时对应平面为 {@code null}（由缺失策略兜底）
   */
  public NeighborEdges capture(World world, int chunkX, int chunkZ) {
    String worldName = world.getName();
    NeighborEdges existing = cached(worldName, chunkX, chunkZ);
    if (existing != null) {
      return existing;
    }

    int baseY = world.getMinHeight();
    int height = Math.max(SIDE_LENGTH, world.getMaxHeight() - baseY);
    long[] xMinus = captureSideFromWorld(world, baseY, height, chunkX, chunkZ, NeighborEdges.Side.X_MINUS);
    long[] xPlus = captureSideFromWorld(world, baseY, height, chunkX, chunkZ, NeighborEdges.Side.X_PLUS);
    long[] zMinus = captureSideFromWorld(world, baseY, height, chunkX, chunkZ, NeighborEdges.Side.Z_MINUS);
    long[] zPlus = captureSideFromWorld(world, baseY, height, chunkX, chunkZ, NeighborEdges.Side.Z_PLUS);
    NeighborEdges edges = new NeighborEdges(height, xMinus, xPlus, zMinus, zPlus);
    cacheIfUseful(worldName, chunkX, chunkZ, edges, xMinus, xPlus, zMinus, zPlus);
    return edges;
  }

  /**
   * 当前线程是否拥有该区块所在 region（Folia 用；Paper 上恒为 true）。
   *
   * <p>任何异常都按「拥有」处理（fail-open）：判定不可用时退回改动前的行为，
   * 由调用方的 {@code catch (Throwable)} 与缺失策略兜底。
   */
  private static boolean ownsChunk(World world, int chunkX, int chunkZ) {
    try {
      return org.bukkit.Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ);
    } catch (Throwable throwable) {
      return true;
    }
  }

  /**
   * 抓取一侧邻块（生产路径）。
   *
   * <p><b>为什么改用 {@code Chunk#getChunkSnapshot}</b>：旧实现对贴边层逐格调用
   * {@code World#getBlockData(x,y,z).isOccluding()}——每次都要经世界→区块解析、并新建一个
   * {@code BlockData} 快照对象；贴边层在真实地形下常有上千次读取。改为先把邻块抓成一份
   * {@link ChunkSnapshot}（<b>一次</b>复制该区块的方块数据与高度图），随后所有读取都走快照的
   * 区块内数组查询：不再经世界→区块解析，且整层来自同一时刻的一致副本（不会边读边被方块变更改动）。
   *
   * <p><b>内存</b>：快照只在本方法内短暂存活（抓完即弃），不进入缓存——缓存里仍只有按位打包的
   * {@code long[]} 平面（每条约 {@code 4×16×高度/8} 字节）。因此峰值内存是一次快照的大小，与旧实现的
   * 「同时最多一个 BlockData」相比更高，但换取的是读取次数的显著下降（抓取仅在 {@code mode=enclosed}
   * 世界发生，且有 30 秒 TTL 缓存兜底）。
   *
   * <p><b>遮挡判定查构造期建好的真值表（伪装口径）</b>：每格只把贴边方块的<b>逐状态真值</b>
   * （{@code BlockData#isOccluding()}）作为表的第二维取结论——与 {@code ObfuscationProcessor} 内部经
   * {@code BlockStateRegistry#isOccluding} 的伪装判定<b>同源</b>（同一规则函数、同一覆盖表，见
   * {@code OcclusionRules#camouflageVerdict} 与 {@link BukkitOcclusion.MaterialTable}）。
   *
   * <p><b>逐格不做的事</b>：不取方块名、不做名字归一化（{@code trim()/toLowerCase()/去命名空间}各会新建
   * 字符串）、不查覆盖表哈希——真实地形下贴边层每区块常有上千格，这些正是「名字归一化」开销的来源。
   * 也刻意不用 {@code Material#isOccluding()}：它只是方块级默认状态的近似，无法区分同方块的不同状态
   * （双台阶 vs 单台阶），会导致边界圈漏判。
   */
  private long[] captureSideFromWorld(World world, int baseY, int height, int chunkX, int chunkZ,
      NeighborEdges.Side side) {
    try {
      int[] neighbor = neighborChunk(side, chunkX, chunkZ);
      // Folia：抓取回调只保证当前线程拥有「中心区块」所在 region，四个邻块可能属于另一个 region。
      // 跨 region 读 ChunkSnapshot 会触发 TickThread 校验——它<b>先打一条 ERROR 再抛异常</b>，
      // catch 只能吞掉异常、吞不掉那条日志（每次抓取最多 4 条刷屏）。因此先问归属，
      // 不属于本 region 的邻块直接按「缺失」处理（由缺失策略决定，默认 hide，安全方向）。
      if (!ownsChunk(world, neighbor[0], neighbor[1])) {
        return null;
      }
      if (!world.isChunkLoaded(neighbor[0], neighbor[1])) {
        return null;
      }
      // includeMaxBlockY=true 才能用快照自带高度图做「按列裁剪」（等价于旧 World#getHighestBlockYAt）
      ChunkSnapshot snapshot = world.getChunkAt(neighbor[0], neighbor[1])
          .getChunkSnapshot(true, false, false);
      // 逐格热路径用的真值表先取到栈上：循环体里只读局部变量
      BukkitOcclusion.MaterialTable table = this.materialTable;
      return captureSideFromSnapshot(baseY, height, side, chunkX, chunkZ, neighbor[0], neighbor[1],
          new SideSnapshot() {
            @Override
            public boolean isOccluding(int localX, int localY, int localZ) {
              // localY 是「区块内相对 Y」（0 = 世界最低高度）。Paper 的 ChunkSnapshot#getBlockData(x,y,z)
              // 的 y 参数是<b>世界绝对 Y</b>（26.x 支持负值，如主世界 -64..319），因此这里必须加回 baseY：
              // 少了这一步会把相对 Y 当成绝对 Y 去读，主世界会整体错层 64 格（读到的是 y-64 那一层），
              // 邻块贴边的遮挡判定随之失真——正是「边界一圈漏伪装」或「多伪装」的来源。
              // 逐格只做「取该状态的方块数据 → 查表」：名字归一化与覆盖表查找已在构造期完成
              return table.camouflage(snapshot.getBlockData(localX, localY + baseY, localZ));
            }

            @Override
            public int highestBlockY(int localX, int localZ) {
              return snapshot.getHighestBlockYAt(localX, localZ);
            }
          });
    } catch (Throwable throwable) {
      // Folia 跨区域访问、世界卸载等：一律按缺失处理，交由缺失策略决定（默认 hide，不留泄漏）
      return null;
    }
  }

  /**
   * 从「邻块区块内坐标」的贴边数据来源抓取一侧平面（纯逻辑，不触碰 Bukkit；单测可注入桩）。
   *
   * <p>把 {@link #capturePlane} 需要的「世界坐标查询」映射为快照的区块内坐标：世界 x/z 减去邻块原点
   * 得到 localX/localZ，世界 y 减去 {@code baseY} 得到快照的 y 索引。列高度上界由快照高度图直接给出
   * （已是世界 Y，与 {@link ColumnTopQuery} 的契约一致）。
   */
  static long[] captureSideFromSnapshot(int baseY, int height, NeighborEdges.Side side,
      int chunkX, int chunkZ, int neighborChunkX, int neighborChunkZ, SideSnapshot snapshot) {
    int originX = neighborChunkX << 4;
    int originZ = neighborChunkZ << 4;
    return capturePlane(baseY, height, side, chunkX, chunkZ,
        (x, y, z) -> snapshot.isOccluding(x - originX, y - baseY, z - originZ),
        (x, z) -> snapshot.highestBlockY(x - originX, z - originZ));
  }

  /**
   * 抓取核心（纯逻辑，不触碰 Bukkit；由 {@link #capture(World, int, int)} 提供真实世界查询）。
   *
   * @param baseY       世界最低建筑高度（快照内 y=0 对应它）
   * @param height      世界总高度（section 数 × 16）
   * @param chunkLoaded 邻块加载判断；未加载的邻块对应平面为 {@code null}
   * @param query       遮挡查询
   * @param columnTop   列高度上界查询（见 {@link ColumnTopQuery}）；用于把逐格扫描裁到「可能有方块」的范围
   */
  NeighborEdges capture(String worldName, int baseY, int height, int chunkX, int chunkZ,
      ChunkLoadedCheck chunkLoaded, OcclusionQuery query, ColumnTopQuery columnTop) {
    NeighborEdges existing = cached(worldName, chunkX, chunkZ);
    if (existing != null) {
      return existing;
    }

    long[] xMinus = captureSide(baseY, height, chunkX, chunkZ, NeighborEdges.Side.X_MINUS, chunkLoaded, query, columnTop);
    long[] xPlus = captureSide(baseY, height, chunkX, chunkZ, NeighborEdges.Side.X_PLUS, chunkLoaded, query, columnTop);
    long[] zMinus = captureSide(baseY, height, chunkX, chunkZ, NeighborEdges.Side.Z_MINUS, chunkLoaded, query, columnTop);
    long[] zPlus = captureSide(baseY, height, chunkX, chunkZ, NeighborEdges.Side.Z_PLUS, chunkLoaded, query, columnTop);
    NeighborEdges edges = new NeighborEdges(height, xMinus, xPlus, zMinus, zPlus);
    cacheIfUseful(worldName, chunkX, chunkZ, edges, xMinus, xPlus, zMinus, zPlus);
    return edges;
  }

  /**
   * 有选择地写入缓存：<b>四个平面全为 {@code null}</b>（四个邻块都不可用）的结果不入缓存。
   *
   * <p>方向上安全（缺失平面一律走缺失策略、不留泄漏），但没有任何收益：全缺失通常只出现在「邻块尚未
   * 加载 / Folia 跨区域」的瞬间，若把它缓存满 {@link #DEFAULT_CACHE_TTL_MILLIS} 的 TTL，邻块随后加载好
   * 也得等 TTL 过期才会重抓——白白让边界遮挡判定长时间停留在「缺失」态（{@code mode=enclosed} 下边界
   * 那一圈会迟迟补不齐）。因此只缓存至少含一个可用平面的结果；全缺失时直接返回，让下次访问立即重试。
   */
  private void cacheIfUseful(String worldName, int chunkX, int chunkZ, NeighborEdges edges,
      long[] xMinus, long[] xPlus, long[] zMinus, long[] zPlus) {
    if (xMinus == null && xPlus == null && zMinus == null && zPlus == null) {
      return;
    }
    putCache(worldName, chunkX, chunkZ, edges);
  }

  /**
   * 写入缓存：TTL 从写入时刻起算。
   *
   * <p>缓存不能永久持有陈旧（含 null 平面）的快照，到期后重抓——见类注释的 TTL 说明。
   *
   * <p><b>并发</b>：建/刷一律走 {@code entries.compute}（在 CHM 的 <b>bin 锁</b>内完成）——同键的
   * 「原地刷新」必须与 {@link #cached} 的「过期复核移除」（computeIfPresent，同一把 bin 锁）互斥。
   * 旧实现 {@code putIfAbsent} 返回后<b>锁外</b>写字段，读方可在「判过期」与「remove」之间插入刷新，
   * value 匹配同一对象照样删除，把刚刷新的条目误删（后果：多一次重抓）。
   * 注意锁序：compute 返回后 bin 锁已释放，才允许拿 {@code clockLock}（全程 clockLock → bin，
   * 绝不嵌套反向）。
   */
  private void putCache(String worldName, int chunkX, int chunkZ, NeighborEdges edges) {
    long expiresAt = cacheTtlNanos <= 0L
        ? Long.MAX_VALUE
        : nanoClock.getAsLong() + cacheTtlNanos;
    ChunkKey key = new ChunkKey(worldName, chunkX, chunkZ);
    CacheEntry[] created = new CacheEntry[1];
    entries.compute(key, (k, previous) -> {
      if (previous != null) {
        // 同键（含并发）原地刷新：字段写入被 compute 的 bin 锁包裹，与 cached() 的复核移除互斥
        previous.edges = edges;
        previous.expiresAtNanos = expiresAt;
        previous.referenced = true;
        return previous;
      }
      CacheEntry fresh = new CacheEntry(k, edges, expiresAt);
      created[0] = fresh;
      return fresh;
    });
    if (created[0] == null) {
      return; // 原地刷新：节点已在环里，不重复入队
    }
    // 只有「真正新建条目」才进入同步块维护环形队列并做淘汰/清理——把串行范围缩到最小。
    // 若条目在 compute 返回后、入队前被并发摘除，入队的只是死节点，由摊还清理/淘汰的
    // 「entries.get(key) != candidate」判据丢弃，无泄漏。
    synchronized (clockLock) {
      clockQueue.addLast(created[0]);
      evictOverflow();
      // 顶满淘汰只在超容量时触发，冷条目的过期回收与死节点清理由此摊还处理
      amortizedCleanup();
    }
  }

  /**
   * 原子「复核过期 + 移除」：在 CHM 的 bin 锁内确认条目<b>仍过期</b>且<b>仍是本次观察到的那个对象</b>
   * 才删，与 {@link #putCache} 的同键刷新互斥（见其注释），且绝不误删「已被摘除又重建」的新条目。
   *
   * @return {@code true} = 已移除；{@code false} = 未删（已刷新，或键已被重建/不存在）
   */
  private boolean removeIfExpired(ChunkKey key, CacheEntry expected) {
    boolean[] removed = new boolean[1];
    entries.computeIfPresent(key, (k, v) -> {
      if (v == expected && isExpired(v, nanoClock.getAsLong())) {
        removed[0] = true;
        return null;
      }
      return v;
    });
    return removed[0];
  }

  /**
   * second-chance / CLOCK 淘汰：<b>先剔除已过期条目</b>（它们不该占淘汰名额、也不该挤掉仍有效的
   * 条目），队列里已被移除的陈旧节点直接丢弃，被访问过的条目让一次机会。
   */
  private void evictOverflow() {
    long now = nanoClock.getAsLong();
    while (entries.size() > cacheMaximumSize) {
      CacheEntry candidate = clockQueue.pollFirst();
      if (candidate == null) {
        // 理论上不会发生：每个存活条目在创建时都已入队
        return;
      }
      if (entries.get(candidate.key) != candidate) {
        continue; // 陈旧节点（该键已被过期移除 / 失效）
      }
      if (isExpired(candidate, now)) {
        // 原子复核后移除（bin 锁内）：淘汰在 clockLock 内运行，而 putCache 的刷新在 bin 锁内、
        // 不持 clockLock——锁外判过期可能把「判定后刚被刷新」的条目误删（与 cached() 同一类竞态）。
        // 复核未删（期间刚被刷新）时不得丢弃队列节点，否则该条目成为「环外孤儿」——容量淘汰再也
        // 看不到它（只能靠 TTL 读取回收），落到下方按存活条目走 second-chance 轮转。
        if (removeIfExpired(candidate.key, candidate)) {
          continue; // 真已移除：条目与节点一起丢弃
        }
      }
      if (candidate.referenced) {
        candidate.referenced = false;
        clockQueue.addLast(candidate);
        continue;
      }
      // 容量淘汰（非过期）：value 匹配删除；若并发刷新抢先改了同一对象，条目仍是同一实例、
      // 删除连带节点一起生效，不会产生孤儿节点
      entries.remove(candidate.key, candidate);
    }
  }

  /**
   * 摊还清理：从 CLOCK 环队首起最多巡检 {@value #CLEANUP_NODES_PER_PUT} 个节点，处理两件事——
   * <ul>
   *   <li><b>丢弃死节点</b>：键已被 {@link #cached} 的过期检查或失效方法移除、却仍在环里的陈旧引用，
   *       直接丢弃，避免环随「读到过期即移除」的条目无限增长；</li>
   *   <li><b>主动剔除过期冷条目</b>：写入一次后永不再被 {@code cached} 的条目，按 {@code expiresAtNanos}
   *       判定已过期即从主存储移除，兑现 TTL 的回收承诺。</li>
   * </ul>
   * 仍有效的节点原样轮转回队尾（<b>不改动其 second-chance 位</b>）。只在 {@link #clockLock} 内调用，
   * 每次最多常量条，均摊成本 O(1)。
   */
  private void amortizedCleanup() {
    long now = nanoClock.getAsLong();
    for (int inspected = 0; inspected < CLEANUP_NODES_PER_PUT; inspected++) {
      CacheEntry candidate = clockQueue.pollFirst();
      if (candidate == null) {
        return;
      }
      if (entries.get(candidate.key) != candidate) {
        continue; // 死节点：键已被移除，环里只剩陈旧引用，直接丢弃
      }
      // 过期冷条目：bin 锁内复核后回收，条目与节点一起丢弃；复核未删（期间刚被刷新）则落到
      // 下方轮转回队尾——绝不能在未删除时丢节点（那会留下「环外孤儿」，容量淘汰再也看不到它）
      if (isExpired(candidate, now) && removeIfExpired(candidate.key, candidate)) {
        continue;
      }
      clockQueue.addLast(candidate); // 仍有效（含刚被刷新的）：原样轮转回队尾（保留 referenced 位）
    }
  }

  private static boolean isExpired(CacheEntry entry, long now) {
    return entry.expiresAtNanos != Long.MAX_VALUE && now >= entry.expiresAtNanos;
  }

  private long[] captureSide(int baseY, int height, int chunkX, int chunkZ, NeighborEdges.Side side,
      ChunkLoadedCheck chunkLoaded, OcclusionQuery query, ColumnTopQuery columnTop) {
    try {
      int[] neighborChunk = neighborChunk(side, chunkX, chunkZ);
      if (!chunkLoaded.isLoaded(neighborChunk[0], neighborChunk[1])) {
        return null;
      }
      return capturePlane(baseY, height, side, chunkX, chunkZ, query, columnTop);
    } catch (Throwable throwable) {
      // Folia 跨区域访问、世界卸载等：一律按缺失处理，交由缺失策略决定（默认 hide，不留泄漏）
      return null;
    }
  }

  /**
   * 抓取请求方某一侧的贴边层（纯逻辑；坐标换算见 {@link #worldPosition}）。
   *
   * <p><b>按列高度上界裁剪</b>：每列先问一次 {@link ColumnTopQuery}（生产实现读邻块快照自带的高度图
   * {@code ChunkSnapshot#getHighestBlockYAt}），只读到「该列最高非空气方块」
   * 那一格为止（<b>含</b>该格）。裁掉的那些格子必是空气、必不遮挡，位保持 0，因此平面内容与
   * 「全高度逐格读」逐格等价；主世界 384 高度里通常只有下半部分有方块，于是省掉大部分快照读取。
   *
   * <p><b>坐标生成</b>：贴边层只有一条轴随列变化。固定轴与变轴基点由 {@link #worldPosition}(…, 0)
   * 一次给出（与逐列调用逐位相同，见 {@code NeighborChunkProviderTest#planeCoordinatesFromBaseMatchPerColumnWorldPosition}），
   * 变轴在循环里 {@code + local}——旧实现每列都 {@code new int[2]}，一次抓取 4 侧共 64 次短命分配。
   *
   * @return 位打包的遮挡平面（长度为 {@code ceil(height × 16 / 64)}），位下标为 {@code y << 4 | localOther}
   */
  static long[] capturePlane(int baseY, int height, NeighborEdges.Side side, int chunkX, int chunkZ,
      OcclusionQuery query, ColumnTopQuery columnTop) {
    long[] plane = new long[NeighborEdges.planeLongCount(height)];
    int[] base = worldPosition(side, chunkX, chunkZ, 0);
    // X 两侧：x 固定、z 随 local 递增；Z 两侧：z 固定、x 随 local 递增（worldPosition 的定义）
    boolean variesOnZ = side == NeighborEdges.Side.X_MINUS || side == NeighborEdges.Side.X_PLUS;
    int fixed = variesOnZ ? base[0] : base[1];
    int origin = variesOnZ ? base[1] : base[0];
    for (int local = 0; local < SIDE_LENGTH; local++) {
      int x = variesOnZ ? fixed : origin + local;
      int z = variesOnZ ? origin + local : fixed;
      int top = topRelativeY(baseY, height, x, z, columnTop);
      for (int y = 0; y <= top; y++) {
        if (query.isOccluding(x, baseY + y, z)) {
          NeighborEdges.setOccluding(plane, y << 4 | local);
        }
      }
    }
    return plane;
  }

  /**
   * 该列扫描到哪一格（区块内相对 Y，含该格）。
   *
   * <p>返回值 {@code -1} 表示这列在世界上界内没有非空气方块，一位都不用读。上界查询异常
   * （Folia 跨区域、实现不完整等）时返回 {@code height - 1}——退回「全高度逐格读」的旧行为，
   * 只损失优化、绝不改变结果；真正的读方块异常仍由 {@link #captureSide} 统一转成「平面缺失」。
   */
  private static int topRelativeY(int baseY, int height, int x, int z, ColumnTopQuery columnTop) {
    try {
      // 无上限哨兵减去负世界底高时可能溢出 int，把整列误判为空气。
      long top = (long) columnTop.topNonAirY(x, z) - baseY;
      return (int) Math.min(height - 1L, Math.max(top, -1L));
    } catch (Throwable throwable) {
      return height - 1;
    }
  }

  /** 该侧邻块所在的区块坐标。 */
  static int[] neighborChunk(NeighborEdges.Side side, int chunkX, int chunkZ) {
    return switch (side) {
      case X_MINUS -> new int[] {chunkX - 1, chunkZ};
      case X_PLUS -> new int[] {chunkX + 1, chunkZ};
      case Z_MINUS -> new int[] {chunkX, chunkZ - 1};
      case Z_PLUS -> new int[] {chunkX, chunkZ + 1};
    };
  }

  /**
   * 请求方某一侧的贴边格子在邻块中的世界坐标（x, z）。
   *
   * <p>与遮挡判定一一对应：请求方 {@code x=16} 对应 {@code X_PLUS} 侧邻块的 {@code localX=0}；
   * 请求方 {@code x=-1} 对应 {@code X_MINUS} 侧邻块的 {@code localX=15}；z 方向同理。
   *
   * @param localOther 另一水平轴的区块内相对坐标（0..15）
   */
  static int[] worldPosition(NeighborEdges.Side side, int chunkX, int chunkZ, int localOther) {
    return switch (side) {
      case X_MINUS -> new int[] {(chunkX - 1) << 4 | 15, (chunkZ << 4) + localOther};
      case X_PLUS -> new int[] {(chunkX + 1) << 4, (chunkZ << 4) + localOther};
      case Z_MINUS -> new int[] {(chunkX << 4) + localOther, (chunkZ - 1) << 4 | 15};
      case Z_PLUS -> new int[] {(chunkX << 4) + localOther, (chunkZ + 1) << 4};
    };
  }

  /** 使某个世界的全部快照失效（世界卸载时调用）。 */
  public void invalidateWorld(String worldName) {
    synchronized (clockLock) {
      entries.keySet().removeIf(key -> key.worldName().equals(worldName));
      clockQueue.removeIf(entry -> entry.key.worldName().equals(worldName));
    }
  }

  /** 使全部快照失效（配置热重载时调用）。 */
  public void invalidateAll() {
    synchronized (clockLock) {
      entries.clear();
      clockQueue.clear();
    }
  }

  /** 当前缓存条目数（诊断用）。 */
  public int size() {
    return entries.size();
  }
}
