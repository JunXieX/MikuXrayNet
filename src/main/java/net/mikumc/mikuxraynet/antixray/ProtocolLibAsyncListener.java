package net.mikumc.mikuxraynet.antixray;

import com.comphenix.protocol.AsynchronousManager;
import com.comphenix.protocol.PacketType;
import com.comphenix.protocol.ProtocolManager;
import com.comphenix.protocol.async.AsyncMarker;
import com.comphenix.protocol.events.ListenerPriority;
import com.comphenix.protocol.events.NetworkMarker;
import com.comphenix.protocol.events.PacketAdapter;
import com.comphenix.protocol.events.PacketContainer;
import com.comphenix.protocol.events.PacketEvent;
import com.comphenix.protocol.events.PacketPostAdapter;
import com.comphenix.protocol.events.PacketPostListener;
import com.comphenix.protocol.events.ScheduledPacket;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Level;
import net.mikumc.mikuxraynet.bandwidth.Schedulers;
import net.mikumc.mikuxraynet.cache.DiskCacheStore;
import net.mikumc.mikuxraynet.concurrency.MikuWorkPool;
import net.mikumc.mikuxraynet.concurrency.RewriteTask;
import net.mikumc.mikuxraynet.config.AntiXrayConfig;
import net.mikumc.mikuxraynet.util.BypassRegistry;
import net.mikumc.mikuxraynet.util.Constants;
import net.mikumc.mikuxraynet.util.PlayerWorldIndex;
import org.bukkit.Chunk;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

/**
 * ProtocolLib 异步区块监听器：反矿透区块改写链路的封包拦截入口
 * （另有 {@link BlockChangeRevealListener} 注册同步出站方块变更监听，用于注销伪装坐标与推进缓存代次）。
 *
 * <p>线程模型：网络线程（本监听回调）只做「读坐标 → 建任务 → 登记延迟 → 入队」，
 * 解码/判定/重编码全部交给 {@link MikuWorkPool} 的工作线程；工作线程不触碰任何 Bukkit API。
 * 世界名 / 维度 / 高度一律取自「由实体所属线程发布、并随封包固定下来的不可变快照」
 * （见 {@link PlayerWorldIndex} 与 {@link ChunkWriteObserver}）：本回调不读实体活状态、不按名查世界，
 * 因此跨维度瞬间不会出现「旧世界的字节按新世界的档案/高度编」；拿不到快照的包按原包即时放行。
 * 需要邻块数据时，网络线程只登记「需要快照」这件事，由主线程 / Folia 区域线程执行
 * {@link NeighborChunkProvider#capture} 抓取，再回到工作线程改写。
 *
 * <p>拦截的封包：{@code MAP_CHUNK}，以及 1.20.2+ 的 {@code CHUNK_BATCH_START} /
 * {@code CHUNK_BATCH_FINISHED}（批次闸门见 {@link ChunkBatchGate}）。
 *
 * <p>fail-open：队列满 / 封包解析失败 / 处理超时 / 任何异常，一律放行原包；
 * 所有出口共用 {@link RewriteTask#signalOnce()}，保证「恰好放行一次」。
 */
public final class ProtocolLibAsyncListener extends PacketAdapter {

  /** 未配对的批次闸门数量上限（异常情况下防止无界增长）。 */
  private static final int MAX_PENDING_BATCHES = 256;

  /**
   * 未配对批次闸门表：按插入序持有，超限时<b>只淘汰最旧的一个</b>，玩家退出时按 UUID 清理。
   *
   * <p>旧实现是「超限 {@code clear()} 清掉所有玩家」——一个异常玩家的陈旧闸门会让全服
   * 正在进行中的批次全部失去计数（提前放行 FINISHED）。LinkedHashMap（插入序）+ 淘汰队首
   * 把影响面收敛到单个玩家：被淘汰玩家的 FINISHED 无配对 START，直接照常放行，
   * 其余玩家的批次闸门不受影响。
   *
   * <p>网络线程并发访问（不同玩家的封包回调可同时到达），操作统一加锁；锁内只有内存操作。
   */
  static final class BatchTable {

    /** 每逐出多少个批次闸门输出一条 WARN（节流，避免超限时刷屏）。 */
    private static final long EVICTION_LOG_INTERVAL = 64;

    private final int maxPending;
    private final java.util.logging.Logger logger;
    private final LinkedHashMap<UUID, ChunkBatchGate> gates = new LinkedHashMap<>();
    /** 累计逐出的闸门数（诊断用；逐出行为本身不变）。 */
    private long evictions;

    /** 测试用构造：可指定容量上限（不输出日志）。 */
    BatchTable(int maxPending) {
      this(maxPending, null);
    }

    /** 生产用构造：超限逐出最旧条目时按 {@link #EVICTION_LOG_INTERVAL} 节流输出中文 WARN。 */
    BatchTable(int maxPending, java.util.logging.Logger logger) {
      this.maxPending = Math.max(1, maxPending);
      this.logger = logger;
    }

    /**
     * 取某玩家当前未配对的闸门，无则 {@code null}（<b>不影响计数</b>）。
     *
     * <p>测试专用豁免：生产路径一律走 {@link #acquire}（取闸门与 chunkStarted 必须原子完成）；
     * 本方法只供单测观察「重新 open 是否换了新实例」，保留以免破坏测试。
     */
    synchronized ChunkBatchGate get(UUID playerId) {
      return gates.get(playerId);
    }

    /**
     * 原子地「取某玩家当前闸门 + 登记一个待完成区块」。
     *
     * <p><b>为什么必须原子</b>：若先 {@link #get} 再在临界区外调用 {@link ChunkBatchGate#chunkStarted()}，
     * 这两步之间到达的 {@code CHUNK_BATCH_FINISHED} 会 {@link #remove} 闸门并在 pending 仍为 0 时立即放行
     * ——本区块的改写结果随后才回到客户端，批次节奏被提前打乱。合并为一次同步操作后，凡成功取得闸门的
     * 区块必然已被计数，FINISHED 只能等它 {@link ChunkBatchGate#chunkDone()} 后才放行。
     *
     * @return 该玩家当前闸门；无闸门（或恰好已被 FINISHED 取走）时返回 {@code null}（调用方按无批次处理）
     */
    synchronized ChunkBatchGate acquire(UUID playerId) {
      ChunkBatchGate gate = gates.get(playerId);
      if (gate != null) {
        gate.chunkStarted();
      }
      return gate;
    }

    /** 打开某玩家的批次闸门；已达上限时先淘汰最旧的未完成条目（只清一个）。 */
    void open(UUID playerId) {
      long totalEvicted;
      synchronized (this) {
        // 同一玩家重复 START：上一批的 FINISHED 从未到达（客户端断流 / 包被上游丢弃）。此时他的旧闸门
        // 已经永远不会配对，直接原地替换即可；若走下面的「腾位」逻辑，被逐出的会是另一个玩家的在途
        // 批次（他的 FINISHED 从此无配对 START → 直接放行），把一个玩家的丢包放大成别人的放行。
        if (gates.containsKey(playerId)) {
          gates.put(playerId, new ChunkBatchGate());
          return;
        }
        boolean evicted = false;
        while (gates.size() >= maxPending) {
          Iterator<UUID> iterator = gates.keySet().iterator();
          if (!iterator.hasNext()) {
            break;
          }
          iterator.next();
          iterator.remove();
          evictions++;
          evicted = true;
        }
        gates.put(playerId, new ChunkBatchGate());
        totalEvicted = evictions;
        if (!evicted) {
          return;
        }
      }
      // 日志在锁外输出（锁内只做内存操作，见类注释）；按固定间隔节流，绝不因超限刷屏。
      if (logger != null && totalEvicted % EVICTION_LOG_INTERVAL == 0) {
        logger.warning("区块批次闸门表已满（上限 " + maxPending + " 个未配对批次），"
            + "已按插入序淘汰最旧的闸门（累计逐出 " + totalEvicted + " 个）："
            + "被淘汰玩家的 CHUNK_BATCH_FINISHED 将无配对 START、直接放行。"
            + "正常运营下不应出现——请排查是否有玩家的批次包只发 START 不发 FINISHED。");
      }
    }

    /** 移除并返回某玩家的闸门（批次结束 / 玩家退出时调用）。 */
    synchronized ChunkBatchGate remove(UUID playerId) {
      return gates.remove(playerId);
    }

    synchronized int size() {
      return gates.size();
    }

    /** 累计因超限被淘汰的闸门数（诊断用）。 */
    synchronized long evictions() {
      return evictions;
    }

    /** 清空全部闸门（停用时调用；此时不会再有批次包到达）。 */
    synchronized void clear() {
      gates.clear();
    }
  }

  private final AntiXrayConfig config;
  /**
   * 实时配置源（读取「当前」的反矿透配置）。本监听器不随热重载重建，而 {@code AntiXrayConfig}
   * 实例会被 reload 整体替换，因此世界黑名单等需要即时生效的判定必须走这里——
   * 否则 reload 后新加入黑名单的世界仍会被改写（违反「黑名单世界绝不改写」）。
   */
  private final Supplier<AntiXrayConfig> liveConfig;
  private final ObfuscationProcessor processor;
  private final MikuWorkPool workPool;
  private final AsynchronousManager asynchronousManager;
  private final RewriteCache<CachedChunk> cache;
  private final NeighborChunkProvider neighborProvider;
  /**
   * 邻块快照提供者是否可用（等价于 {@code neighborProvider != null}）。
   *
   * <p><b>为什么这里不再钉死 {@code neighbors.enabled}</b>：本监听器不随热重载重建，
   * 而该开关可能在 reload 时被改。是否抓取必须实时读「当前」配置（见 {@link #neighborsNeeded}），
   * 否则 reload 关闭邻块后仍会继续抓取（承诺的「关闭即零开销」失效），重新开启也不会恢复。
   */
  private final boolean neighborsAvailable;
  private final boolean handleChunkBatch;
  /**
   * 伪装区块索引的<b>可变引用</b>（每次读取现取，而非构造期钉死实例）。
   *
   * <p><b>为什么用引用而非实例</b>：本监听器不随热重载重建，而邻近显形可在 reload 时被关闭——
   * 关闭时调用方（{@code AntiXrayRuntime}）把该引用置为 {@code null}。若这里存的是构造期实例，
   * 关闭后改写链路仍会继续往旧索引里 recordChunkWithRemovals：索引仍在增长（违背「关闭即零开销」），
   * 而面板读的是已置空的运行时字段（显示 0），两边不一致。取可变引用后，关闭即为真正的零开销且与面板一致。
   */
  private final Supplier<ObfuscatedChunkIndex> obfuscatedChunkIndex;
  /** 已显形集合的可变引用；语义同 {@link #obfuscatedChunkIndex}。 */
  private final Supplier<RevealedSet> revealedSet;
  private final BypassRegistry bypassRegistry;
  private final DiskCacheStore diskCache;
  /** 改写编排（缓存 / 磁盘 / 邻块 / 指纹 / 种子全部注入，可离线测；见 RewritePipeline）。 */
  private final RewritePipeline pipeline;
  /** 伪装清单与已显形标记的唯一维护入口（见 ChunkRevealBook）。 */
  private final ChunkRevealBook book;
  private final RewriteStats stats = new RewriteStats();
  /**
   * 最近方块变更的环形日志（见 {@link ChunkChangeJournal}）。
   *
   * <p>由 {@link BlockChangeRevealListener} 放入（每条出站方块变更一条），本类在区块包放行时按序号比对：
   * 若持包期间该区块被改过，就补发那几格的当前状态——否则客户端先收到的方块变更会被随后到达的
   * 「改写时刻的旧区块字节」盖回去（真机观感：边走边放方块时，刚放的那一格闪一下）。
   */
  private final ChunkChangeJournal changeJournal = new ChunkChangeJournal(
      (UUID playerId, ChunkChangeJournal.Column column) -> {
        stats.replayEvicted.increment();
        ProtocolLibAsyncListener.this.replayCoordinator.evicted(playerId, column);
      });
  /** 生产 Bukkit 适配；编排本身由 ChunkReplayCoordinatorTest 离线驱动。 */
  private final ChunkReplayCoordinator<Player, World, BlockData> replayCoordinator =
      new ChunkReplayCoordinator<>(changeJournal, new ChunkReplayCoordinator.Bridge<>() {
        @Override
        public boolean active() {
          return !stopping;
        }

        @Override
        public long sessionId(UUID playerId) {
          PlayerWorldIndex.WorldContext context = PlayerWorldIndex.context(playerId);
          return context == null ? -1L : context.session();
        }

        @Override
        public ChunkReplayCoordinator.Session<World> session(Player player) {
          if (stopping || !player.isOnline()) {
            return null;
          }
          World world = player.getWorld();
          return new ChunkReplayCoordinator.Session<>(world, world.getName());
        }

        @Override
        public World world(UUID playerId, ChunkChangeJournal.Column column) {
          PlayerWorldIndex.WorldContext context = PlayerWorldIndex.context(playerId);
          return context != null && column.world().equals(context.worldName()) ? context.world() : null;
        }

        @Override
        public boolean schedulePlayer(Player player, Runnable task, Runnable retired, long delayTicks) {
          return delayTicks <= 0
              ? player.getScheduler().run(getPlugin(), ignored -> task.run(), retired) != null
              : player.getScheduler().runDelayed(getPlugin(), ignored -> task.run(), retired, delayTicks) != null;
        }

        @Override
        public void scheduleRegion(World world, ChunkChangeJournal.Column column, Runnable task) {
          Bukkit.getRegionScheduler().execute(getPlugin(), world, column.x(), column.z(), task);
        }

        @Override
        public boolean scheduleGlobal(Runnable task, long delayTicks) {
          return Bukkit.getGlobalRegionScheduler().runDelayed(getPlugin(), ignored -> task.run(), delayTicks) != null;
        }

        @Override
        public boolean chunkSent(Player player, ChunkChangeJournal.Column column) {
          return player.isChunkSent(Chunk.getChunkKey(column.x(), column.z()));
        }

        @Override
        public boolean chunkLoaded(World world, ChunkChangeJournal.Column column) {
          return world.isChunkLoaded(column.x(), column.z());
        }

        @Override
        public BlockData blockData(World world, int x, int y, int z) {
          return world.getBlockData(x, y, z);
        }

        @Override
        public void send(Player player, ChunkChangeJournal.Column column, int[] cells, int count,
            List<BlockData> states) {
          // 按 section 分段自建 MULTI_BLOCK_CHANGE，并带上「随包身份标记」：
          // ① 一列可能跨多个 section，旧实现把整列塞进一次 Paper 调用，跨段整包被拒 → 必然退化到整列刷新；
          // ② 其它观察分支（BlockChangeRevealListener / MONITOR / 合并器）据标记认出这是补发回声，
          //    不会把补发坐标重新登记成世界变更——否则修订号被自己抬高，形成自持补发循环；
          // ③ 构包失败时绝不发无标记包（那等于把补发记成真实变更）：小段退化为同样带标记的单格包，
          //    其余情况抛给协调器转整列刷新。
          int singleFallbackCells = ReplayPacketSender.send(deliveryManager, player, cells, count, states);
          if (singleFallbackCells > 0) {
            logThrottled("补发包结构不可用·已退化为逐格带标记包",
                "补发段构包或自检失败，已退化为逐格单包（仍带随包身份标记，不会被记成世界变更）：格数 "
                    + singleFallbackCells, null);
          }
          stats.replayCells.add(count);
        }

        @Override
        public boolean refresh(World world, ChunkChangeJournal.Column column) {
          return world.refreshChunk(column.x(), column.z());
        }

        @Override
        public void delivered(Player player, ChunkChangeJournal.Column column) {
          notifyChunkWritten(player, column);
        }

        @Override
        public void failed(ChunkChangeJournal.Column column, String stage, Throwable throwable) {
          stats.replayRegionFailures.increment();
          logThrottled("区块在途补发阶段失败：" + stage,
              "区块在途补发已转入重排或整列刷新（阶段 " + stage + "，列 " + column + "）", throwable);
        }

        @Override
        public void coverageGap(ChunkChangeJournal.Column column, String reason) {
          // 有限退避耗尽、列仍有效但再也补不出去：这是「最终覆盖缺口」，与过程兜底 failed(...) 分开计。
          stats.replayCoverageLost.increment();
          stats.replaySkipped.increment();
          logThrottled("补发覆盖缺口:" + reason,
              "区块在途补发最终覆盖缺口（列 " + column + "，原因 " + reason
                  + "）：该列的在途方块更新已放弃补发，客户端可能保持旧状态直到区块重发", null);
        }

        @Override
        public void retire(UUID playerId) {
          changeJournal.clear(playerId);
        }
      });
  private final BatchTable batches;
  /**
   * 玩家退出清理批次闸门的 Bukkit 监听。
   *
   * <p>ProtocolLib 的 {@code PacketAdapter} 不是 Bukkit {@link Listener}，因此用独立的匿名监听对象
   * 注册/注销，与 {@link #registerQuitHook()} 严格配对。中途掉线的玩家不会再有 FINISHED 包来移除
   * 其批次闸门，必须在退出事件里清理。
   */
  private final Listener quitListener = new Listener() {
    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
      UUID playerId = event.getPlayer().getUniqueId();
      batches.remove(playerId);
      changeJournal.clear(playerId);
    }

    @EventHandler
    public void onChangedWorld(PlayerChangedWorldEvent event) {
      Player player = event.getPlayer();
      changeJournal.clearOtherWorlds(player.getUniqueId(), player.getWorld().getName());
    }
  };
  /** 退出监听是否已注册（注册/注销必须配对）。 */
  private volatile boolean quitHookRegistered;
  /**
   * 各类错误日志的已提示次数，<b>按分类键各自限流</b>。
   *
   * <p>用「每类一个计数器」而非单个全局计数器：后者会让前 {@link Constants#MAX_ERROR_LOGS} 条
   * 任意错误用尽配额，此后所有不同种类的失败一律静默——与日志文案「同类错误最多提示 N 次」不符。
   * 分类键只有寥寥几个（见 {@link #logThrottled(String, String, Throwable)}），故条目数有界。
   */
  private final ConcurrentHashMap<String, AtomicInteger> errorLogCounters = new ConcurrentHashMap<>();
  /** 「首次改写诊断」只打一次（CAS 抢占），避免每区块刷屏。 */
  private final AtomicBoolean firstRewriteDiagnosed = new AtomicBoolean();
  private ProtocolManager deliveryManager;
  private PacketAdapter deliveryObserver;
  /**
   * 停用中标记：{@link #unregisterBukkitHooks()} 首行置位（{@code ProtocolLibHook.unregister} 会在注销
   * 异步处理器之前先调它）。
   *
   * <p><b>闭合的窗口</b>：{@link #scheduleCaptureThenRewrite} 把改写推迟到区域线程的抓取回调里执行，
   * 该 {@code RewriteTask} 此刻既不在工作池的待处理集合内、其看门狗也会随停用被关闭。停用/热重载时
   * 区域回调可能不再执行，若不在回调里主动放行，这个区块封包就<b>永远无人 signalOnce</b>——
   * 玩家会卡在区块加载界面直到重新登录。
   */
  private volatile boolean stopping;

  /**
   * 区块包<b>放行之后</b>的回调（邻近显形侧装配：区块下发即显形；{@code null} = 未启用）。
   *
   * <p><b>为什么在这里回调</b>：区块包在异步管线里被扣住，只有本监听器知道它何时真正写出；
   * 放行前发出的显形包会排在区块包之前被客户端丢弃（见 {@link #clearRevealedOnDelivery} 的说明）。
   * 回调实现（{@code ProximityRevealer#onChunkDelivered}）只做纯内存门闸 + 调度到玩家所属线程，
   * 本线程不读世界、不发包。
   */
  private volatile ChunkDeliveryHook chunkDeliveryHook;

  /** 区块包放行后的回调：接收者 + 世界名 + 区块坐标。由 {@code AntiXrayRuntime} 装配/卸下。 */
  @FunctionalInterface
  public interface ChunkDeliveryHook {

    void onChunkDelivered(Player player, String worldName, int chunkX, int chunkZ);
  }

  /** 装配/卸下「区块包放行后」回调（传 {@code null} 表示停用；由 {@code AntiXrayRuntime} 调用）。 */
  public void setChunkDeliveryHook(ChunkDeliveryHook hook) {
    this.chunkDeliveryHook = hook;
  }

  /** 方块变更日志（由 {@link BlockChangeRevealListener} 写入；供放行后补发使用）。 */
  public ChunkChangeJournal changeJournal() {
    return changeJournal;
  }

  /**
   * 已交给区域调度器、但尚未进入工作池的抓取任务（{@link #scheduleCaptureThenRewrite} 登记）。
   *
   * <p><b>为什么需要它</b>：这类任务既不在 {@code MikuWorkPool.pending} 里（还没入池），其超时看门狗
   * 也会随停用被 {@code shutdownNow} 丢弃——如果登记后不做记录，停用时就没有任何途径枚举并放行它们。
   * 停用（{@link #unregisterBukkitHooks()}）会遍历本集合主动放行。
   */
  private final Set<RewriteTask> pendingCaptures = ConcurrentHashMap.newKeySet();
  private final Set<ChunkBatchGate> pendingFinishes = ConcurrentHashMap.newKeySet();

  /**
   * @param liveConfig       实时配置源（读取「当前」配置，保证热重载后世界黑名单即时生效）；可为 null（回落 config）
   * @param neighborProvider 邻区块贴边快照提供者；仅在 {@code neighbors.enabled} 时被使用
   * @param handleChunkBatch 是否拦截 1.20.2+ 的区块批量包（不可用时由装配方降级为 false）
   * @param obfuscatedChunkIndex 伪装区块索引的<b>可变引用</b>；{@code get()} 返回 {@code null} 表示不做邻近显形
   * @param revealedSet      已显形集合的<b>可变引用</b>；{@code get()} 返回 {@code null} 表示不做邻近显形
   * @param bypassRegistry   直通名单；{@code null} 表示退化为无直通（仍按世界范围判定）
   * @param diskCache        磁盘缓存；{@code null} 表示只用内存缓存
   */
  public ProtocolLibAsyncListener(Plugin plugin, AntiXrayConfig config,
      Supplier<AntiXrayConfig> liveConfig, ObfuscationProcessor processor,
      MikuWorkPool workPool, AsynchronousManager asynchronousManager,
      NeighborChunkProvider neighborProvider, boolean handleChunkBatch,
      Supplier<ObfuscatedChunkIndex> obfuscatedChunkIndex, Supplier<RevealedSet> revealedSet,
      BypassRegistry bypassRegistry, DiskCacheStore diskCache) {
    super(plugin, ListenerPriority.NORMAL, packetTypes(handleChunkBatch));
    this.config = config;
    this.liveConfig = liveConfig;
    this.processor = processor;
    this.workPool = workPool;
    this.asynchronousManager = asynchronousManager;
    // 条目数与字节数双上限：区块改写结果同时持有「改写后字节 + 伪装坐标数组 + 整列遮挡负载」，
    // 只按条目数封顶会让默认 40960 条在大服上吃掉 1~2 GB 堆（见 cache.maximum-mb 的注释）。
    this.cache = new RewriteCache<>(config.cacheMaximumSize(), config.cacheMaximumBytes(),
        config.cacheExpireAfterAccessSeconds(), ProtocolLibAsyncListener::cachedChunkBytes);
    this.neighborProvider = neighborProvider;
    // 只记录「提供者是否可用」；是否真的抓取由 neighborsNeeded 实时读当前配置的 neighbors.enabled 决定。
    this.neighborsAvailable = neighborProvider != null;
    this.handleChunkBatch = handleChunkBatch;
    this.obfuscatedChunkIndex = obfuscatedChunkIndex;
    this.revealedSet = revealedSet;
    this.bypassRegistry = bypassRegistry;
    this.diskCache = diskCache;
    // 批次闸门表在超限逐出时按间隔输出中文 WARN（旧实现静默逐出，真机无法察觉异常玩家）。
    this.batches = new BatchTable(MAX_PENDING_BATCHES, plugin.getLogger());
    // 把本监听器的统计容器交给改写处理器：建表失败 / 发布时跳过被补丁段这两类事件只发生在处理器内部，
    // 不注入的话它们在面板上永远不可见（诊断读的就是这同一个 RewriteStats 实例）。
    this.processor.bindStats(stats);
    this.pipeline = new RewritePipeline(processor, cache,
        new RewritePipeline.DiskStore() {
          @Override
          public boolean usable() {
            return diskCache != null && diskCache.usable();
          }

          @Override
          public byte[] get(String worldName, int chunkX, int chunkZ, int fingerprint) {
            return diskCache == null ? null : diskCache.get(worldName, chunkX, chunkZ, fingerprint);
          }

          @Override
          public void put(String worldName, int chunkX, int chunkZ, int fingerprint, int encodedBytes,
              java.util.function.Supplier<byte[]> payload) {
            if (diskCache != null) {
              diskCache.put(worldName, chunkX, chunkZ, fingerprint, encodedBytes, payload::get);
            }
          }
        },
        (worldName, chunkX, chunkZ, dimension) ->
            neighborProvider != null && neighborsNeeded(worldName, dimension)
                ? neighborProvider.cached(worldName, chunkX, chunkZ) : null,
        this::rewriteFingerprint,
        ProtocolLibAsyncListener::seed);
    this.book = new ChunkRevealBook(obfuscatedChunkIndex, revealedSet);
    registerQuitHook();
  }

  /** 单条改写缓存的近似字节占用：改写后区块字节 + 伪装坐标（int）+ 整列遮挡负载（null 视为 0）。 */
  private static long cachedChunkBytes(CachedChunk chunk) {
    return chunk.data().length
        + (long) chunk.positions().length * Integer.BYTES
        + (chunk.occlusion() == null ? 0L : chunk.occlusion().length);
  }

  /**
   * 注册玩家退出监听：中途掉线的玩家不再有 FINISHED 包来移除其批次闸门，
   * 必须在退出事件里清理，否则陈旧闸门只能靠超限淘汰兜底。
   */
  private void registerQuitHook() {
    try {
      getPlugin().getServer().getPluginManager().registerEvents(quitListener, getPlugin());
      quitHookRegistered = true;
    } catch (Throwable throwable) {
      logThrottled("玩家退出清理监听注册失败（批次闸门退化为仅靠超限淘汰兜底）", throwable);
    }
  }

  /**
   * 注销本监听器的玩家退出监听（与 {@link #registerQuitHook()} 配对，停用时调用），并清空闸门表。
   */
  public void unregisterBukkitHooks() {
    // 首行置位：此后任何迟到的抓取回调都必须自行放行（见 stopping 字段说明），
    // 否则该区块封包会永久无人 signalOnce（停用期工作池与看门狗均已关闭，不会再有兜底）。
    stopping = true;
    // 仅靠 stopping 还不够：区域调度器在插件停用后可能<b>根本不执行</b>抓取回调，此时上面的检查
    // 永远跑不到。这里主动把「已调度但未入工作池」的抓取任务全部放行（signalOnce 的闸门 CAS
    // 保证与「回调稍后仍执行」这一路恰好一个生效，不会重复放行）。
    for (RewriteTask pending : Set.copyOf(pendingCaptures)) {
      pending.releaseOnTimeout();
    }
    pendingCaptures.clear();
    for (ChunkBatchGate gate : pendingFinishes) {
      gate.forceRelease();
    }
    if (quitHookRegistered) {
      quitHookRegistered = false;
      try {
        HandlerList.unregisterAll(quitListener);
      } catch (Throwable throwable) {
        logThrottled("注销玩家退出清理监听时出现异常（通常可忽略）", throwable);
      }
    }
    batches.clear();
    changeJournal.clear();
    // 补发身份标记随包存活（NetworkMarker），没有需要在这里清理的全局表。
    if (deliveryObserver != null) {
      try {
        deliveryManager.removePacketListener(deliveryObserver);
      } catch (Throwable throwable) {
        logThrottled("区块写出观察监听注销失败", throwable);
      } finally {
        deliveryObserver = null;
        deliveryManager = null;
      }
    }
  }

  /** 在异步改写排队前开窗，实际出站之后才关闭。原包的放行不依赖这个观察器。 */
  public void registerDeliveryObserver(ProtocolManager manager) {
    deliveryManager = manager;
    // 交付信号的占位容器：与任何区块封包无关，全进程共用一个（见 ChunkDeliverySignal 的类注释）。
    // 用它做 ScheduledPacket 的填充物，marker（WeakHashMap 的 value）就不会经由 scheduled 队列反向强引用
    // 被观察的区块包对象——否则写出未到达时这条 value → 弱键引用会让整列一直收不回来。
    PacketContainer placeholder = null;
    try {
      placeholder = manager.createPacket(PacketType.Play.Server.BLOCK_CHANGE);
    } catch (Throwable throwable) {
      // 只降级「交付确认」：占位容器缺失时仍挂一个仅携世界快照的轻量 post 适配器，
      // handleChunk / alreadyObserved 照旧能从 marker 读回上下文。绝不因为这项可选能力拿不到
      // 就让整服 MAP_CHUNK 取不到快照、永久跳过改写。
      logThrottled("区块交付确认不可用（无法创建占位封包），已降级为仅改写："
          + "写出后的定向补发关闭，反矿透改写本身不受影响", throwable);
    }
    // 每个封包都复用它；placeholder 为 null 时走降级路径（只挂上下文载体，不开 ticket）。
    final boolean confirmDelivery = placeholder != null;
    final PacketContainer deliveryFiller = placeholder;
    deliveryObserver = new PacketAdapter(getPlugin(), ListenerPriority.MONITOR,
        PacketType.Play.Server.MAP_CHUNK, PacketType.Play.Server.BLOCK_CHANGE, PacketType.Play.Server.MULTI_BLOCK_CHANGE) {
      @Override
      public void onPacketSending(PacketEvent event) {
        Player player = event.getPlayer();
        if (stopping || player == null || event.isCancelled()) {
          return;
        }
        UUID playerId = player.getUniqueId();
        boolean chunkPacket = event.getPacketType() == PacketType.Play.Server.MAP_CHUNK;
        // 二次同步观察（见 alreadyObserved）：本包已有一次性记账与世界快照，直接早退——
        // 不查世界表、不查配置、不开 ticket。只有 MAP_CHUNK 会在放行时被再派发一次，
        // 所以把这道判定提到业务查表之前不会给其它包类型增加任何成本（多一次枚举比较）。
        if (chunkPacket && alreadyObserved(event)) {
          return;
        }
        // 世界名与上下文取同一次快照：两者来自同一条记录，不会出现「名字是甲、维度是乙」。
        PlayerWorldIndex.WorldContext context = PlayerWorldIndex.context(playerId);
        String world = context == null ? null : context.worldName();
        if (world == null || !worldAllowed(live(), world)
            || (bypassRegistry != null && bypassRegistry.isBypassed(playerId))) {
          return;
        }
        // 登记中途失败时要能把刚开的 ticket 收回去（否则它只会变成一条过期记录，
        // 把「观测缺失」与「淘汰」两个口径同时加一，破坏四类互斥）。
        ChunkChangeJournal.Ticket pending = null;
        try {
          if (!chunkPacket) {
            if (chunkDeliveryHook == null) {
              observeUpdatesWithoutRevealer(event, playerId, world);
            }
            return;
          }
          var coords = event.getPacket().getIntegers();
          Integer x = coords.readSafely(0);
          Integer z = coords.readSafely(1);
          if (x == null || z == null) {
            return;
          }
          if (!confirmDelivery) {
            // 降级：只把世界快照随包固定下来。没有确认通道就无从知道「何时可以补发」，
            // 因此这里绝不 open journal ticket（开了只会堆成过期条目，把统计冲花）。
            event.getNetworkMarker().addPostListener(new ChunkContextCarrier(getPlugin(), context));
            return;
          }
          // 第 5 参是「世界会话代次」：同名世界重连/换维后旧代次的迟到补发会被协调器取消
          // （见 ChunkReplayCoordinator#valid），因此这里必须传与本封包快照同源的 context.session()。
          ChunkChangeJournal.Ticket ticket = changeJournal.open(playerId, world, x, z, context.session());
          pending = ticket;
          // 同一份快照随包固定下来（见 ChunkWriteObserver / ChunkDeliverySignal）：异步回调与写出确认
          // 都从同一个 NetworkMarker 读回，既不重复查表，也不会与「换世界后再查一次」的结果错配。
          //
          // 用 event.schedule(...) 而不是 addPostListener(...)：异步放行路径
          // （AsyncMarker#sendPacket → sendServerPacket(..., false)）里 ProtocolLib 只派发 scheduled 包，
          // post listener 因 NetworkProcessor#invokePostEvent 的 event != null 前提拿不到 event——
          // 按它判「已写出」在真机上永远不会成立（生产 replay 恒 0 即此）。
          event.schedule(new ChunkDeliverySignal(
              new ChunkWriteObserver(context,
                  () -> onChunkWritten(player, playerId, ticket, context),
                  throwable -> logThrottled("区块写出确认回调失败（在途更新按过期收账）", throwable)),
              deliveryFiller, player));
        } catch (Throwable throwable) {
          if (pending != null) {
            changeJournal.finish(pending, false);
          }
          stats.replayUnobserved.increment();
          stats.replaySkipped.increment();
          logThrottled("区块在途更新观察登记失败（原包不受影响）", throwable);
        }
      }
    };
    manager.addPacketListener(deliveryObserver);
  }

  /**
   * 仅携带随包世界快照的 marker 适配器（<b>占位容器不可用时的降级路径</b>）。
   *
   * <p>它只为让 {@link #handleChunk} / {@link #alreadyObserved} 仍能从同一个 {@code NetworkMarker} 读回
   * 「该封包属于哪个世界的哪一份快照」——占位容器拿不到时若连这个载体都不挂，整服 MAP_CHUNK 都会因
   * 「取不到上下文」被即时放行，等于反矿透全线下线。它<b>不</b>登记 journal、<b>不</b>参与补发、
   * <b>不</b>发送任何封包，{@code onPostEvent} 是空实现（该路径没有确认通道）。
   */
  private static final class ChunkContextCarrier extends PacketPostAdapter {

    private final PlayerWorldIndex.WorldContext context;

    private ChunkContextCarrier(Plugin plugin, PlayerWorldIndex.WorldContext context) {
      super(plugin);
      this.context = context;
    }

    PlayerWorldIndex.WorldContext context() {
      return context;
    }

    @Override
    public void onPostEvent(PacketEvent sent) {
      // 只作为 marker 上的上下文载体；交付确认由 ChunkDeliverySignal 完成。
    }
  }

  /**
   * 本封包是否已被本模块的一次同步观察登记过（同一个 marker 上已有本次的 {@link ChunkDeliverySignal}，
   * 或降级路径的 {@link ChunkContextCarrier}）。
   *
   * <p><b>为什么必须判</b>：ProtocolLib 在异步放行时用 {@code sendServerPacket(player, packet, marker, false)}
   * 把包交回注入器，{@code false} 表示「未过滤」——同步监听链（含本 MONITOR 观察器）会被<b>第二次</b>执行，
   * 同一个 {@code NetworkMarker} 会再次抵达观察器。若不早退，就会：① 为同一个包再开一个 journal ticket
   * （{@code open} 会顶掉旧 ticket，旧的一次性记账随之失效）；② 再挂一个载体，而 {@code boundContext}
   * 只能拿其中一个（{@code HashSet} / deque 无序遍历）；③ 新 ticket 会按「此刻」的世界归属，玩家恰在持包
   * 期间换维时就是<b>把旧世界的包记到新世界账上</b>。
   */
  private static boolean alreadyObserved(PacketEvent event) {
    return boundContext(event) != null;
  }

  /**
   * 从封包自己的 {@code NetworkMarker} 上<b>只读</b>读回同步阶段固定的世界快照；观察阶段未登记时返回
   * {@code null}。
   *
   * <p><b>用 static peek 而不是 {@code event.getNetworkMarker()}</b>：后者是「懒创建」——对黑名单世界、
   * 直通玩家、被上游取消等<b>本模块根本不观察</b>的包也会凭空 new 一个 {@code NetworkMarker} 并挂到
   * {@code PacketEvent} 上（多一次分配，且改动了本不该被改的包状态）。{@code NetworkMarker.getNetworkMarker(event)}
   * 直接返回事件当前持有的引用，没有就返回 {@code null}——这正好是「观察阶段没登记过 → 本包不可靠」的判据。
   *
   * <p>同步阶段的 marker 是<b>同一个对象</b>被异步事件复制引用（ProtocolLib 5.3.0 已核实），因此这里读到的
   * 就是同步观察者写进去的那一份；本方法只读，不改动 marker。
   *
   * <p><b>两处载体都要认</b>：正常路径读 {@code scheduledPackets}（{@link ChunkDeliverySignal}；用
   * {@code NetworkMarker#readScheduledPackets} 静态读法，它不初始化队列、不额外分配）；占位容器不可用的
   * 降级路径读 {@code postListeners}（{@link ChunkContextCarrier}）。两者都只认本插件自己的类型：
   * 其它插件的回调即便挂在同一个 marker 上也不参与判定。
   */
  private static PlayerWorldIndex.WorldContext boundContext(PacketEvent event) {
    NetworkMarker marker = NetworkMarker.getNetworkMarker(event);
    if (marker == null) {
      return null;
    }
    Deque<ScheduledPacket> scheduled = NetworkMarker.readScheduledPackets(marker);
    if (scheduled != null && !scheduled.isEmpty()) {
      for (ScheduledPacket entry : scheduled) {
        if (entry instanceof ChunkDeliverySignal signal) {
          return signal.observer().context();
        }
      }
    }
    for (PacketPostListener post : marker.getPostListeners()) {
      if (post instanceof ChunkContextCarrier carrier) {
        return carrier.context();
      }
    }
    return null;
  }

  private void observeUpdatesWithoutRevealer(PacketEvent event, UUID playerId, String world) {
    // 身份快路：本插件自己发出的方块包（区块补发、空气纠正等自建包）不是世界变更，绝不能登记进日志
    // （否则修订号被自己抬高 → 自持补发循环）。判定按随包身份标记，不看坐标/时间——同一格在补发前后
    // 发生的真实变更照常记账。
    // 注意：本分支是「显形未启用」时唯一的记账入口，但自建包与显形开关<b>无关</b>（预显关闭时空气纠正
    // 照样运行），所以这里的早退是那条路径的唯一保障，不能以「两条路径不交叉」为由放宽或下移。
    if (ReplayPackets.isReplay(event)) {
      return;
    }
    var packet = event.getPacket();
    if (event.getPacketType() == PacketType.Play.Server.BLOCK_CHANGE) {
      var position = packet.getBlockPositionModifier().readSafely(0);
      if (position != null) {
        changeJournal.record(playerId, world, position.getX(), position.getY(), position.getZ());
      }
      return;
    }
    var section = packet.getSectionPositions().readSafely(0);
    short[] positions = packet.getShortArrays().readSafely(0);
    if (section != null && positions != null && positions.length > 0
        && changeJournal.isWatching(playerId, world, section.getX(), section.getZ())) {
      int[] cells = new int[positions.length * 3];
      SectionCoords.unpack(section.getX() << 4, section.getY() << 4, section.getZ() << 4, positions, cells);
      changeJournal.recordSection(playerId, world, cells, positions.length);
    }
  }

  /** 与 MAP_CHUNK 同列白名单，才能让批次包走同一条「每玩家有序发送队列」。 */
  private static PacketType[] packetTypes(boolean handleChunkBatch) {
    if (!handleChunkBatch) {
      return new PacketType[] {PacketType.Play.Server.MAP_CHUNK};
    }
    return new PacketType[] {
        PacketType.Play.Server.MAP_CHUNK,
        PacketType.Play.Server.CHUNK_BATCH_START,
        PacketType.Play.Server.CHUNK_BATCH_FINISHED};
  }

  @Override
  public void onPacketSending(PacketEvent event) {
    PacketType type = event.getPacketType();
    // 停用 / 被取消瞬间：先把 CHUNK_BATCH_FINISHED 的残留闸门清掉，再判 isActive。旧实现直接
    // early-return，残留闸门只能靠退出清理 / 下次 START 覆盖 / 超限淘汰兜底——与 handleBatchFinish
    // 「先清闸门再判 appliesTo」同构。活跃路径不改：handleBatchFinish 自己会先 remove 再延迟放行，
    // 若这里抢先 remove，该批次的 FINISHED 就失去了应有的延迟，故清理只放在早退分支里。
    if (event.isCancelled() || !processor.isActive()) {
      if (handleChunkBatch && type == PacketType.Play.Server.CHUNK_BATCH_FINISHED) {
        Player player = event.getPlayer();
        if (player != null) {
          batches.remove(player.getUniqueId());
        }
      }
      return;
    }
    if (handleChunkBatch && type == PacketType.Play.Server.CHUNK_BATCH_START) {
      handleBatchStart(event);
    } else if (handleChunkBatch && type == PacketType.Play.Server.CHUNK_BATCH_FINISHED) {
      handleBatchFinish(event);
    } else if (type == PacketType.Play.Server.MAP_CHUNK) {
      handleChunk(event);
    }
  }

  private void handleChunk(PacketEvent event) {
    Player player = event.getPlayer();
    if (player == null) {
      return;
    }
    UUID playerId = player.getUniqueId();
    // 世界上下文只从「本封包自己的 NetworkMarker」读回：那是同步观察阶段（更早，且是同一个 marker）
    // 在实体所属线程发布后固定下来的不可变快照。相对「异步回调里现读实体世界」它修掉两件事：
    // ① 异步时点读到的世界可能已不是该封包所属世界（跨维度时＝用新世界的档案/高度去编旧世界的字节）；
    // ② 非所有者线程读实体状态属本项目禁止的越界读取（{@code CraftEntity#getWorld()} 本身只是字段返回、
    //    未必抛，但同族实体读取在 Folia 上出现过 No currently ticking region，见 PacketThreadPurityTest）。
    // 于是「用哪份世界数据编码」在整条链路（解码 / 编码 / 登记清单）上永远只有一份。
    PlayerWorldIndex.WorldContext context = boundContext(event);
    if (context == null) {
      // 不可靠取得上下文：原包即时放行，且绝不登记任何处理延迟（由 ProtocolLib 自行放行）。
      // <b>不计数</b>：这条路径同时吸收了「直通玩家 / 黑名单世界 / 观察阶段没登记」等本来就不该改写的
      // 意图，计进 chunksSkipped 会把统计与「本来无需改写＝跳过 − 异常」的算术一起污染；
      // 可观测性由发布侧提供——取不到上下文时 PlayerWorldIndex 会打一次性 WARN，register/capture 失败
      // 另有分类限流日志。这里也绝不为了统计多查一次表（热路径零额外开销）。
      return;
    }
    boolean bypassed = bypassRegistry != null && bypassRegistry.isBypassed(playerId);
    // 纯值取值：以下全部来自同一份快照，判定本身由 RewriteGate 完成（可离线枚举顺序语义）。
    boolean worldPermitted = worldAllowed(live(), context.worldName());

    // 维度由快照里的 Environment 纯枚举映射得到（不触碰世界、不会抛：null 归入主世界）。
    // 维度关闭的世界（默认 dimensions.the_end.enabled=false）必须在构造 accessor / 队列判定 /
    // 取批次闸门之前放行：accessor 构造会做 ProtocolLib 修饰符解析（getSpecificModifier().read(0)），
    // 而这些区块永远进不了缓存（profile 非 active），每包都是纯白付。此路径没有取得任何闸门/延迟，
    // 直接返回由 ProtocolLib 自行放行。
    AntiXrayConfig.Dimension dimension = AntiXrayConfig.Dimension.of(context.environment());
    boolean dimensionEnabled;
    try {
      dimensionEnabled = live().enabledForWorld(context.worldName(), dimension);
    } catch (Throwable throwable) {
      // 配置供应器/世界黑名单异常：按原包放行并记录，绝不把异常冒出异步监听器
      logThrottled("维度开关判定失败，已按原包放行", throwable);
      return;
    }

    AsyncMarker marker = event.getAsyncMarker();
    if (marker == null) {
      return;
    }
    // worldPresent / dimensionPresent 恒传 true：上下文已存在即代表两者都已解析出确定值
    // （世界名来自快照，维度来自 Environment 的纯枚举映射），"拿不到" 的情况在上面的 boundContext 分支里
    // 已经放行，绝不会走到这里。
    RewriteGate.Decision decision = RewriteGate.decide(true, true, bypassed, worldPermitted,
        true, dimensionEnabled, workPool.hasCapacity());
    if (decision != RewriteGate.Decision.PROCEED) {
      if (decision == RewriteGate.Decision.SKIP_QUEUE_FULL) {
        // 队列满：直接放行原包，不登记延迟。必须计数：这是唯一「本区块完全未伪装、矿物以真实状态
        // 下发」的路径，不计数就无法归因（见 RewriteStats#chunksSkippedQueueFull）。
        stats.chunksSkippedQueueFull.increment();
      }
      return;
    }

    ChunkPacketAccessor accessor;
    try {
      accessor = new ChunkPacketAccessor(event.getPacket());
    } catch (Throwable throwable) {
      // 文案必须指向环境问题：绝大多数情况是服务端 NMS 结构变更（如 26.3 移除了构造器/改了字段）
      logThrottled("区块封包结构解析失败（无法定位区块数据字段，服务端 NMS 结构可能已变更），已按原包放行",
          throwable);
      return;
    }

    // 「取闸门 + 登记 chunkStarted」必须是同一次原子操作（见 BatchTable#acquire）：
    // 否则 FINISHED 可能在本线程取到闸门之后、登记之前完成放行，批次节奏被提前。
    ChunkBatchGate gate = batches.acquire(player.getUniqueId());

    // 与 world.getMinHeight() 同一处安全取数点：这两个值都必须在此（网络线程读 Bukkit）取出，
    // 之后只传纯值给任务；worker 线程严禁触碰 Bukkit API。
    //
    // 这段必须包 try/catch：闸门一旦取到就已把该玩家的 pending 计数 +1，而归还它的唯一途径是
    // gate.chunkDone()（正常路径在 delivery 闭包里）。若中途抛异常（Folia 上跨线程读 World、世界
    // 正在卸载等），必须在 catch 里显式归还，否则该玩家的 CHUNK_BATCH_FINISHED 会被拖到看门狗超时
    // （默认 2.5 秒），加载节奏被打断。此处还没登记处理延迟，也不要调 signalOnce（那会多放行一次）。
    RewriteTask task;
    // 后面还要用（看门狗预算 / 邻块判定），故在 try 外声明。
    long timeoutMillis;
    try {
      // 高度与 section 数同样来自快照：与维度、世界名出自同一时刻的同一份数据，因此不存在
      // 「按甲世界的档案解码、按乙世界的高度编码」这种跨维错配。
      int minHeight = context.minHeight();
      int sectionCount = context.sectionCount();
      // 超时实时读「当前」配置：reload 改了 advanced.timeout-millis 必须立即生效（本监听器不随 reload 重建）。
      // 同一区块的任务构造与看门狗注册共用这一个值，保证两者一致。
      timeoutMillis = live().timeoutMillis();
      // 遮挡补丁戳快照必须在这里（持包线程）取：放到 worker 解码之后再取，会把「封包生成 → 解码」
      // 这段（排队 + 区域线程 hop + 解码，常态 1~10 ms）内落库的方块补丁一并收编，随后建表发布时
      // 用「解码时刻的旧几何」把它们覆盖掉（该显示却多藏）。持包时刻取快照后只剩亚毫秒级窗口。
      // 未启用遮挡建表时返回 null（零开销），worker 侧会退化为自行取快照。
      // 原包放行不依赖玩家任务；更新只在出站回调后另行补发。
      Runnable delivery = () -> completeRelease(event, gate);
      task = new RewriteTask(accessor.chunkX(), accessor.chunkZ(),
          context.worldName(), dimension, minHeight, sectionCount, timeoutMillis, delivery,
          processor.capturePatchStamps(context.worldName(), accessor.chunkX(), accessor.chunkZ(),
              minHeight >> 4, sectionCount));
    } catch (Throwable throwable) {
      if (gate != null) {
        gate.chunkDone(); // 归还刚登记的批次计数，等价于本区块从未开始
      }
      logThrottled("区块任务构造失败（世界状态读取异常），已按原包放行", throwable);
      return;
    }

    ScheduledFuture<?> timeout;
    // 延迟登记必须先于看门狗注册（与旧实现顺序对调，行为等价性说明）：
    // 旧实现先 scheduleTimeout 再 incrementProcessingDelay——两步之间若调度线程抢先触发看门狗，
    // task.releaseOnTimeout() 会立刻放行封包，而主线程随后才登记的 +1 延迟计数将无人归还，
    // 在该玩家的异步队列里留下永不返还的延迟额度。对调后「已放行但延迟未登记」的窗口不复存在；
    // 两步对调本身不改变任何成功路径的行为：看门狗在延迟登记后才可能触发，放行仍由
    // RewriteTask#signalOnce 保证「恰好一次」。
    marker.incrementProcessingDelay();
    try {
      timeout = workPool.scheduleTimeout(() -> {
        if (task.releaseOnTimeout()) {
          stats.chunksTimedOut.increment();
        }
        // 看门狗到点即任务终结（不论是否由本线程放行），必须解除「已交给区域调度器、尚未入池」的登记：
        // 区域回调若永不执行（世界卸载 / 区域重建），这枚登记会连同 PacketEvent 和整块区块字节
        // 一起驻留到插件停用为止——封包虽已被放行，内存却泄漏。
        pendingCaptures.remove(task);
      }, timeoutMillis);
    } catch (Throwable throwable) {
      // 已登记延迟但看门狗没注册成功（通常为插件停用中）：走一次放行动作把刚登记的延迟
      // 「用掉」（signalPacketTransmission 即放行本封包），等价于旧实现的「未登记延迟直接放行」。
      // 批次计数已在 batches.acquire 处登记，release 动作里的 gate.chunkDone() 会把它正好归还（净零）。
      logThrottled("超时看门狗登记失败，已按原包放行", throwable);
      task.signalOnce();
      return;
    }

    // 邻块快照未命中：先转主线程 / Folia 区域线程抓取，抓完再交给工作线程
    // （写入权仍在看门狗手里，抓取期间超时照样会放行原包）
    // 只在真的需要时才抓：mode=all 的世界改写不做 6 面遮挡判定（见 ObfuscationProcessor#rewrite），
    // 邻块数据用不到，抓取与随之而来的区域线程调度都是纯开销。
    // 这三个调用都可能抛 Throwable（实时配置读取、邻块缓存查询、区域调度器受理）。此刻延迟已登记、
    // 看门狗已注册，异常一旦漏出去，本封包就只能干等看门狗（默认 2500 ms）才被放行——违反「失败立即
    // fail-open」。故与下面 workPool.execute 的失败分支保持一致：取消看门狗 + 立刻放行原包。
    try {
      if (neighborsNeeded(context.worldName(), dimension)
          && neighborProvider.cached(context.worldName(), accessor.chunkX(), accessor.chunkZ()) == null
          && scheduleCaptureThenRewrite(task, accessor, context.world(), timeout)) {
        return;
      }
    } catch (Throwable throwable) {
      // 本区块以原始（未伪装）状态下发，计入「已处理但未改写」口径；日志走分类限流，异常时不会刷屏。
      stats.chunksSkipped.increment();
      logThrottled("邻区块抓取调度异常，已按原包放行", throwable);
      timeout.cancel(false);
      task.signalOnce();
      return;
    }

    try {
      workPool.execute(task, () -> handleAsync(task, accessor, timeout));
    } catch (Throwable throwable) {
      // 已登记延迟却没能入队：必须立即放行，否则该封包永久卡住。
      // 只有「确实由本次放行」才计入「队列满未伪装」——看门狗可能已在这几微秒里先超时放行，
      // 那时该区块已计入 chunksTimedOut，这里再计一次就是幻影归因（releaseOnTimeout 的 CAS 会区分）。
      if (task.releaseOnTimeout()) {
        stats.chunksSkippedQueueFull.increment();
      }
      logThrottled("区块改写任务入队失败，已按原包放行", throwable);
      timeout.cancel(false);
    }
  }

  /** CHUNK_BATCH_START：打开本玩家的批次闸门。本身不延迟放行（块仍逐个流式下发）。 */
  private void handleBatchStart(PacketEvent event) {
    Player player = event.getPlayer();
    if (player == null || !appliesTo(player.getUniqueId())) {
      return;
    }
    // 闸门表有界：超限时 BatchTable 只淘汰最旧的一个条目（旧实现 clear() 会误清所有玩家的批次）
    batches.open(player.getUniqueId());
  }

  /**
   * CHUNK_BATCH_FINISHED：等本批次内所有区块改写完成后再放行，且只在有配对 START 时额外延迟。
   *
   * <p>即使没有配对 START 也无需担心顺序——批次包与 MAP_CHUNK 同在异步白名单内，
   * ProtocolLib 的每玩家发送队列会拦住未处理完的前序区块包。
   */
  private void handleBatchFinish(PacketEvent event) {
    Player player = event.getPlayer();
    if (player == null) {
      return;
    }

    // 先无条件关闭本玩家的批次闸门，再判「本模块是否影响该玩家」。
    // 玩家可能在 START（当时在可改写世界）与 FINISHED 之间切进黑名单世界 / 被加入直通名单：
    // 若把 remove 放在 appliesTo 之后，这条残留闸门就只能靠退出清理 / 下次 START 覆盖 / 超限淘汰兜底，
    // 与「闸门 = 配对 START/FINISHED 才延迟」的本意不符。对不受影响的路径而言，这一步只做一次有界的
    // 移除——下面立即返回，不回写任何数据、不登记任何延迟，因此「恰好一次放行」不受影响。
    ChunkBatchGate gate = batches.remove(player.getUniqueId());
    if (!appliesTo(player.getUniqueId())) {
      return;
    }
    if (gate == null) {
      return;
    }

    AsyncMarker marker = event.getAsyncMarker();
    if (marker == null) {
      return;
    }

    // 先登记额外延迟，再注册放行动作：保证放行永远发生在延迟登记之后
    marker.incrementProcessingDelay();
    pendingFinishes.add(gate);
    try {
      // 超时实时读「当前」配置（reload 立即生效），与区块路径一致。
      ScheduledFuture<?> timeout = workPool.scheduleTimeout(gate::forceRelease, live().timeoutMillis());
      gate.finish(() -> {
        // 放行必须最先执行，且绝不外抛：闸门的 CAS 在动作<b>之前</b>就已消耗，动作一旦抛出，
        // 超时兜底 forceRelease() 会因 CAS 失败而空转——CHUNK_BATCH_FINISHED 从此永久无人放行，
        // 该玩家异步队列里的所有后续区块包全部滞留（客户端卡在区块加载界面直到重登）。
        try {
          asynchronousManager.signalPacketTransmission(event);
        } catch (Throwable throwable) {
          logThrottled("CHUNK_BATCH_FINISHED 放行失败（连接可能已销毁），不再重试", throwable);
        } finally {
          // 取消看门狗只是收尾：即便取消失败，兜底再触发也只会因闸门已置位而空转，不影响放行语义。
          pendingFinishes.remove(gate);
          cancelQuietly(timeout);
        }
      });
      if (stopping) {
        gate.forceRelease();
      }
    } catch (Throwable throwable) {
      pendingFinishes.remove(gate);
      // 登记失败（例如插件正在停用）：立即归还这次延迟，绝不把批次结束包卡住
      logThrottled("批次闸门登记失败，已立即放行 CHUNK_BATCH_FINISHED", throwable);
      asynchronousManager.signalPacketTransmission(event);
    }
  }

  /** 工作线程：缓存命中 → 直接回填；未命中 → 解码/判定/重编码（邻块快照此时已就绪或按缺失策略处理）。 */
  private void handleAsync(RewriteTask task, ChunkPacketAccessor accessor,
      ScheduledFuture<?> timeout) {
    byte[] source = null;
    ObfuscationProcessor.Result diagnostic = null;
    try {
      if (!canPrepareRewrite(task)) {
        return;
      }
      source = accessor.buffer();
      RewritePipeline.Outcome outcome = pipeline.rewrite(new RewritePipeline.Request(
          task.worldName(), task.chunkX(), task.chunkZ(), task.minHeight(), task.sectionCount(),
          task.dimension(), source, hash(source), task.occlusionStamps()));
      if (outcome.diskRejected()) {
        // 聚合口径不变；子项按同一次解码给出的原因二选一（内容过期 / 信封或数据故障）。
        stats.diskPayloadRejected.increment();
        if (outcome.diskReject().sourceHashMismatch()) {
          stats.diskPayloadRejectedSourceHash.increment();
        } else {
          stats.diskPayloadRejectedEnvelopeFault.increment();
        }
      }
      if (outcome.contentRejected() > 0) {
        // 聚合口径不变；两个子项由 Outcome 派生值给出（之和恒等于 contentRejected），此处只做累加。
        stats.cacheContentRejected.add(outcome.contentRejected());
        stats.cacheRejectedSourceChanged.add(outcome.sourceChanged());
        stats.cacheRejectedOcclusionMissing.add(outcome.occlusionMissing());
      }
      if (!canPrepareRewrite(task)) {
        return;
      }
      if (outcome.hit()) {
        processor.restoreOcclusion(outcome.cached().occlusion(), task.worldName(), task.chunkX(),
            task.minHeight() >> 4, task.chunkZ());
      }
      AntiXrayConfig current = live();
      if (!worldAllowed(current, task.worldName()) || !canPrepareRewrite(task)
          || !task.tryBeginWrite()) {
        return;
      }
      // 只有已经准备完毕的回写才能与看门狗争用提交权。此前的磁盘读取、解码和重编码都可超时。
      if (outcome.hit()) {
        writeBack(accessor, task, outcome.cached().data(), outcome.cached().positions(), current);
      } else {
        finishRewrite(task, accessor, source, outcome.result(), current);
        diagnostic = outcome.result();
      }
    } catch (Throwable throwable) {
      logThrottled("区块改写失败，已放行", throwable);
    } finally {
      cancelQuietly(timeout);
      task.signalOnce();
    }
    if (diagnostic != null && !diagnostic.failed()) {
      logFirstRewriteDiagnostic(task, source, diagnostic);
    }
  }

  private boolean canPrepareRewrite(RewriteTask task) {
    if (task.expired()) {
      if (task.releaseOnTimeout()) {
        stats.chunksTimedOut.increment();
      }
      return false;
    }
    return !stopping && task.isOpen();
  }


  /** 取消看门狗；失败不得阻断放行（看门狗稍后空跑一次，releaseOnTimeout 的 CAS 必然失败）。 */
  private static void cancelQuietly(ScheduledFuture<?> timeout) {
    try {
      timeout.cancel(false);
    } catch (Throwable ignored) {
      // 取消失败只意味着看门狗稍后空跑一次，不影响「恰好放行一次」
    }
  }

  /** 未命中路径的收尾：计数、一次性诊断、写回封包并维护显形索引（缓存已由 pipeline 回填）。 */
  private void finishRewrite(RewriteTask task, ChunkPacketAccessor accessor, byte[] source,
      ObfuscationProcessor.Result result, AntiXrayConfig current) {
    if (result.failed()) {
      // 解码/重编码异常：必须可观测——否则「本该伪装却失败」会被并进「跳过」里，看起来一切正常。
      // 失败结果不写入任何一级缓存（见 resultCacheable）：瞬时故障若被固化，同指纹区块在缓存有效期内
      // 不再重试改写，等于长期裸露。chunksFailed 计数即「失败且未入缓存」的次数，供诊断回显。
      stats.chunksFailed.increment();
      // 口径（与 RewriteStats 的文档一致）：失败区块<b>同时</b>计入 chunksSkipped——它确实未改写。
      // 只计 chunksFailed 会让面板上的「本来就无需改写 = 跳过 − 异常」变成负数，看起来像统计坏了。
      stats.chunksSkipped.increment();
      // 该文案会拼接 result.failure()（内容随异常而变）：用固定分类键限流，避免每出现一个新摘要就多计一条
      logThrottled("区块改写异常", "区块改写异常（已按原包放行，未写入任何缓存）："
          + result.failure(), null);
      // 不提前 return：绝对路径下失败的 data == source 且位置为空（不缓存、writeBack 直接早退），
      // 但「失败了却仍带位置」的边界结果不该被静默吞掉——让它照常走 writeBack 的写回/索引维护，
      // 由那里按既有语义决定写回与否。
    }
    if (result.changed()) {
      stats.chunksRewritten.increment();
      stats.blocksReplaced.add(result.obfuscatedPositions().length);
      // 字节口径统计（P0-1）：只对真正改写的区块采样，原始字节 → 输出字节（节省 = 两者之差）。
      // 未改动/失败放行的区块原样字节恒等，计入只会稀释「省了多少」的比例。
      long originalBytes = source.length;
      long outputBytes = result.data().length;
      stats.bytesOriginal.add(originalBytes);
      stats.bytesOutput.add(outputBytes);
      stats.bytesSaved.add(originalBytes - outputBytes);
      // 位宽直方图（P0-1 诊断）：观察封顶/裁剪/降位的实际效果
      if (result.sectionBits() != null) {
        for (int bits : result.sectionBits()) {
          if (bits >= 0) {
            stats.recordPaletteBits(bits);
          }
        }
      }
    } else if (!result.failed()) {
      // 失败的区块已在上面计入 chunksSkipped（与 chunksFailed 同口径），这里不能再计一次。
      stats.chunksSkipped.increment();
    }


    // 缓存回填（内存 + 磁盘）已由 RewritePipeline 在返回前完成；此处只负责写回与索引维护。
    // 失败结果：data == source 且伪装位置为空 → writeBack 直接返回，原包照常下发（fail-open 语义不变）。
    writeBack(accessor, task, result.data(), result.obfuscatedPositions(), current);
  }

  /**
   * 改写结果是否允许写入缓存（内存 + 磁盘）。
   *
   * <p><b>为什么失败结果绝不入缓存</b>：解码/重编码异常通常是瞬时故障（并发抖动、临时状态）；
   * 若把「原样字节 + 空位置」固化进任一级缓存，同指纹区块就会在内存有效期（默认约 600s）
   * 乃至磁盘过期前都不再重试改写——瞬时故障被永久化，等于该区块一直裸露。
   * 放行语义不受影响：失败时 {@code data == source} 且位置为空，{@code writeBack} 直接跳过。
   *
   * <p>包级可见，便于离线单测（无需实例化整个监听器）。
   */
  static boolean resultCacheable(ObfuscationProcessor.Result result) {
    // 单一实现见 RewritePipeline（缓存回填已移入该管线，判定不允许两处漂移）。
    return RewritePipeline.resultCacheable(result);
  }

  /**
   * 带「遮挡位图必须随负载一起缓存」约束的可缓存判定。
   *
   * <p><b>为什么单看 {@code failed()} 不够</b>：显形的可见性判定走遮挡位图，而
   * {@link BitmapVisibility} 的策略是「缺数据 = 按实心处理 = 不显形」。位图只在改写时由
   * {@code captureOcclusion} 生成并随结果进缓存；若它生成失败（返回 {@code null}）而结果照常入缓存，
   * 该区块就会长期处于「已伪装、但永远没有位图」的状态 —— 玩家挖到那里的矿会一直显示假方块，
   * 直到缓存过期重写。这属于「为了多藏而让玩家漏矿」，是不可接受的方向。
   *
   * <p>因此：启用异步遮挡时，位图缺失的结果一律不入缓存，逼下次重新改写重建位图；代价只是故障期间
   * 该区块每次重发都要重算（故障本身罕见，且已有 {@code captureOcclusion} 的 fail-open 计数可观测）。
   *
   * @param result           改写结果
   * @param occlusionRequired 当前是否启用了异步遮挡（{@code occlusionStores != null}）
   */
  static boolean resultCacheable(ObfuscationProcessor.Result result, boolean occlusionRequired) {
    return RewritePipeline.resultCacheable(result, occlusionRequired);
  }

  /**
   * 「首次改写诊断」：只对<b>第一个进入改写流程的区块</b>打印一次（CAS 抢占），绝不刷屏。
   *
   * <p><b>为什么要它</b>：真机上出现过「自检全绿、计数器全有数，但玩家仍能透视看到真实矿物」。
   * 光看「改写 670、跳过 0」无法区分两种失效，本行日志给出决定性判据：
   * <ul>
   *   <li><b>可能一（一个方块都没匹配到目标）</b>：解码出的状态 id 与配置目标 id 不匹配，
   *       表现为「命中目标方块 0 个」，且「替换 0 个」「输出字节是否变化=否」；</li>
   *   <li><b>可能二（算了但没写回真正的 NMS 对象）</b>：表现为「命中目标方块 K&gt;0」
   *       且「替换 K'&gt;0」「输出字节是否变化=是」——说明匹配/判定/重编码全部正常，
   *       失效只可能发生在写回侧（此时再看「写回失败」计数与客户端实际收到的字节）。</li>
   * </ul>
   *
   * <p>统计走 {@link ObfuscationProcessor#diagnose}（会再解码一次区块），因此只在这一次执行。
   */
  private void logFirstRewriteDiagnostic(RewriteTask task, byte[] source,
      ObfuscationProcessor.Result result) {
    if (!getPlugin().getLogger().isLoggable(Level.FINE)
        || !firstRewriteDiagnosed.compareAndSet(false, true)) {
      return;
    }
    try {
      ObfuscationProcessor.Diagnostic diagnostic =
          processor.diagnose(source, task.sectionCount(), task.worldName(), task.dimension());
      String sections = diagnostic == null
          ? String.valueOf(task.sectionCount()) : String.valueOf(diagnostic.sectionCount());
      String kinds = diagnostic == null ? "解码失败" : String.valueOf(diagnostic.stateKinds());
      String matches = diagnostic == null ? "解码失败" : String.valueOf(diagnostic.targetMatches());
      // 一次性就绪诊断（正常运营信息，降为 FINE）：开服/运行日志只保留必要内容与异常提示。
      getPlugin().getLogger().fine("首次改写诊断：区块 (" + task.chunkX() + "," + task.chunkZ()
          + ") section 数 " + sections
          + "；解码状态种类 " + kinds
          + "；命中目标方块 " + matches + " 个"
          + "；替换 " + result.obfuscatedPositions().length + " 个"
          + "；输出字节是否变化=" + (result.data() != source ? "是" : "否"));
    } catch (Throwable throwable) {
      logThrottled("首次改写诊断生成失败（不影响改写主流程）", throwable);
    }
  }

  /**
   * 让主线程 / Folia 区域线程抓取邻块贴边快照，抓完再把改写交给工作线程。
   *
   * <p>抓取期间**不**取得写入权，因此看门狗超时仍能放行原包（fail-open）；若抓取回调迟于超时执行，
   * 回调会在抓取之前就终止（任务已过期，后续改写注定被 {@link RewriteTask#tryBeginWrite()} 拒绝）。
   *
   * @return true 表示调度成功（放行责任由抓取链路或看门狗承担）；false 表示无法调度，调用方按缺失策略
   *         继续（停用竞态下本方法可能已直接放行该任务，{@link RewriteTask#signalOnce()} 幂等，重复放行无害）
   */
  private boolean scheduleCaptureThenRewrite(RewriteTask task, ChunkPacketAccessor accessor, World world,
      ScheduledFuture<?> timeout) {
    if (world == null) {
      return false;
    }

    Runnable capture = () -> {
      // 首行注销登记：此后该任务的放行责任回到「本回调内部」或「工作池 / 看门狗」，
      // 停用路径不再需要（也不应该）替它放行。
      pendingCaptures.remove(task);
      // 停用中（插件停用 / 热重载）：本回调可能已不再被执行，即便执行也不能再走「先抓取、再入工作池」——
      // 工作池与看门狗都已随停用关闭，入队只会被丢弃。立刻自行放行原包，避免该区块封包永久无人
      // signalOnce（玩家卡在区块加载界面直到重登）。
      if (stopping) {
        // 首行已无条件摘除登记；本回调其余早退分支无需再摘（task 不会在回调执行期间被重新登记）
        timeout.cancel(false);
        task.signalOnce();
        return;
      }
      // 抓取之前先挡掉「已过期」的任务：抓取要做 4 份 ChunkSnapshot（约 0.8 ms）且全落在主线程 /
      // 区域线程上，而超过处理时限的任务随后的改写注定被 tryBeginWrite 拒绝——属纯浪费；工作池饱和时
      // 过期任务会成堆压在区域线程上，正是最该挡住的时候。
      // 这里必须先用 expired() 收窄：releaseOnTimeout() 不是「是否已放行」的查询接口，只要写入权还是
      // OPEN 就会被它抢到并放行原包。对尚未到期的正常任务这么调，等于把每个需要邻块的区块都按原包放行、
      // 彻底跳过抓取与改写，功能直接失效。
      if (task.expired()) {
        // 已到时限：由本回调抢先放行（fail-open 语义本就成立），并沿用看门狗的「超时放行」计数口径；
        // 返回 false 表示看门狗 / 停用兜底已先一步放行，同样不必再抓取。
        if (task.releaseOnTimeout()) {
          stats.chunksTimedOut.increment();
        }
        // 停用竞态兜底：若 stopping 恰在上一处检查之后置位，本次 remove 可能早于 unregisterBukkitHooks
        // 的快照，任务因而不在快照里，而看门狗又会随 close() 一同关闭——此时由本线程放行
        // （signalOnce 幂等，已放行过则什么都不做）。
        if (stopping) {
          task.signalOnce();
        }
        return;
      }
      try {
        neighborProvider.capture(world, task.chunkX(), task.chunkZ());
      } catch (Throwable throwable) {
        logThrottled("邻区块贴边快照抓取失败，已按缺失策略降级", throwable);
      }

      try {
        workPool.execute(task, () -> handleAsync(task, accessor, timeout));
      } catch (Throwable throwable) {
        // 任何意外都必须归还这次延迟，否则该封包永久卡住。抓取路径已跨过一次区域调度往返，
        // 此刻被拒基本就是队列打满，与预判分支同口径计数（同样只在本次真的放行时计）。
        if (task.releaseOnTimeout()) {
          stats.chunksSkippedQueueFull.increment();
        }
        logThrottled("邻区块抓取后的改写调度失败，已按原包放行", throwable);
        timeout.cancel(false);
      }
    };

    try {
      // 登记必须先于调度：调度成功那一刻回调就可能立即执行（Paper 的主线程队列、Folia 的区域线程），
      // 若先调度后登记，回调里的 remove 会晚于随后的 add，把登记永久留在表里。
      pendingCaptures.add(task);
      // 登记后立刻复查 stopping——与 MikuWorkPool#execute「登记后再读一次 closed」是同一套双检协议：
      // 读到 false ⇒ 停用流程尚未置位 ⇒ 其「取登记表快照」一定晚于本次登记 ⇒ 本任务必在快照内，由停用兜底放行；
      // 读到 true ⇒ 本次登记可能正落在「快照之后、clear 之前」，既不在快照里、条目又被 clear 抹掉，而停用期
      // 的 RegionScheduler 还可能把回调整个丢弃 ⇒ 该 RewriteTask 再无任何人 signalOnce，玩家永久卡在区块
      // 加载界面。故这里自行解除登记并立即放行，返回 false 让调用方走「原包放行」分支（信号幂等，重复无害）。
      if (stopping) {
        pendingCaptures.remove(task);
        timeout.cancel(false);
        task.signalOnce();
        return false;
      }
      // RegionScheduler：Paper 上落在主线程、Folia 上落在该区块所属区域线程（同一套 API，无需分支）。
      // 跨区域读取失败会由 provider 按缺失策略降级。
      Bukkit.getRegionScheduler().execute(getPlugin(), world, task.chunkX(), task.chunkZ(), capture);
      return true;
    } catch (Throwable throwable) {
      pendingCaptures.remove(task);
      logThrottled("邻区块抓取调度失败，已按缺失策略降级", throwable);
      return false;
    }
  }

  /**
   * 回填改写结果到封包，并维护显形索引。
   *
   * <p>本接收者在该区块的已显形标记<b>不在</b>这里作废：区块封包此刻还没真正放行（见 {@code handleChunk}
   * 的放行动作），提前作废会留下「放行之前落下的显形标记」被永久保留的竞态（显形包排在区块包之前被
   * 客户端丢弃、标记却留着 → 该坐标不再显形）。作废改在封包放行之后执行，见 {@link #clearRevealedOnDelivery}。
   */
  private void writeBack(ChunkPacketAccessor accessor, RewriteTask task, byte[] data, int[] positions,
      AntiXrayConfig current) {
    if (positions.length == 0) {
      // 本次改写结果「一个坐标都没伪装」（无目标方块 / 矿已被挖空 / 配置变更后不再匹配）：
      // 既不能写回封包，也不能就此返回——该区块若此前登记过坐标，其索引条目与各玩家的已显形标记
      // 会全部变成陈旧数据（继续为「本次并未伪装」的坐标发冗余显形包）。这里显式失效该区块的登记。
      dropChunkRegistration(task);
      return;
    }
    // remove-block-entities 实时读「当前」配置：它直接决定写进封包的字节，reload 切换必须立即生效。
    boolean verified = accessor.update(data, positions, task.minHeight(), current.removeBlockEntities());
    if (!verified) {
      // 「算了但没写」：写回后回读不一致（ProtocolLib 版本/封包结构不符），必须留痕
      stats.writeBackFailures.increment();
      logThrottled("区块改写结果未能写回封包（写回后回读不一致），本轮按原包内容放行", null);
      // 写回未确认生效时，客户端拿到的仍是原始（未伪装）字节，本区块其实没有隐藏任何矿物。
      // 因此这里不仅要跳过本次登记，还要把该区块<b>此前</b>的登记整体作废：否则旧清单会继续
      // 指示邻近显形为「本次根本没伪装」的坐标发冗余包，并让玩家在该区块的已显形标记变成孤儿
      // （标记 ⊆ 清单的不变式被破坏 → 后续「整块跳过」判据失真）。与 positions 为空的分支同一处置。
      stats.indexSkippedOnWriteBackFailure.increment();
      dropChunkRegistration(task);
      return;
    }

    // 清单与标记的维护集中在 ChunkRevealBook：差集 / 容量淘汰 / 孤儿标记在同一个入口处理，
    // 调用方不再成对调用两个索引（历史上漏清一处就会留下孤儿标记 → 漏显形）。
    book.recordChunk(task.worldName(), task.chunkX(), task.chunkZ(), task.minHeight(), positions);
    // 本接收者的标记作废已挪到「封包放行之后」（见 clearRevealedOnDelivery）：放行前清会与周期显形
    // 抢跑，显形包排在区块包之前被客户端丢弃、标记却留下，该坐标直到区块重发才再显形。
  }

  /** 改写完成、超时、停用均可归还发包延迟，不等实体或区域任务。 */
  private void completeRelease(PacketEvent event, ChunkBatchGate gate) {
    try {
      asynchronousManager.signalPacketTransmission(event);
    } finally {
      if (gate != null) {
        gate.chunkDone();
      }
    }
  }

  private void onChunkWritten(Player player, UUID playerId, ChunkChangeJournal.Ticket ticket,
      PlayerWorldIndex.WorldContext bound) {
    // 交付确认已到达：这是「写出动作之后」的唯一正面信号——与「发送前 MONITOR」「固定等若干 tick」
    // 「signalPacketTransmission 已调用」都不同，那些只证明「我们允许它走」，证明不了它进过管线。
    // 契约边界见 ChunkDeliverySignal：它不是 ChannelPromise 成功，更不是客户端 ACK。
    stats.replayDelivered.increment();
    ChunkChangeJournal.Column column = ticket.column;
    // 会话身份按<b>引用相等</b>判定：快照被换过（跨维度 / 退出 / 世界重载）就按过期处理——既不补发，
    // 也不清新会话的已显形标记。同身份重复发布复用同一实例，所以同一世界内的重复事件不会误判。
    // 注意：这里只判定「写出后回调」该不该继续；ticket 的身份语义（写入/补发/摘除）完全不变。
    if (stopping || bound == null || PlayerWorldIndex.context(playerId) != bound) {
      // 离开 / 换世界 / 会话代次已变：这是「取消」，不是「最终缺口」——只收账，不增
      // replayCoverageLost/replaySkipped（缺口口径唯一来源是 Bridge.coverageGap，见 task-54 的分工）。
      // 否则断连与真丢更新会在同一个计数里混着涨，面板上无法区分。
      changeJournal.finish(ticket, false);
      return;
    }
    ChunkChangeJournal.Written written = changeJournal.written(playerId, ticket);
    if (!written.current()) {
      // 被淘汰的旧 MAP_CHUNK 迟到时再次刷新；普通同列替换由协调器直接忽略。
      replayCoordinator.written(player, playerId, ticket, written);
      return;
    }
    clearRevealedOnDelivery(column.world(), column.x(), column.z(), playerId);
    if (!written.dirty()) {
      notifyChunkWritten(player, column);
    } else {
      // 截断由协调器直接整列刷新；普通脏格仍受 256 格 / 8 列预算约束。
      replayCoordinator.written(player, playerId, ticket, written);
    }
  }

  private void notifyChunkWritten(Player player, ChunkChangeJournal.Column column) {
    try {
      ChunkDeliveryHook hook = chunkDeliveryHook;
      if (!stopping && hook != null) {
        hook.onChunkDelivered(player, column.world(), column.x(), column.z());
      }
    } catch (Throwable throwable) {
      logThrottled("区块写出后显形调度失败（周期巡检仍会兜底）", throwable);
    }
  }

  private void scheduleReplay(Player player, UUID playerId, ChunkChangeJournal.Receiver receiver) {
    replayCoordinator.schedule(player, playerId, receiver, 0L);
  }


  /**
   * 区块封包<b>真正放行之后</b>，作废「该接收者在这个区块」的已显形标记。
   *
   * <p><b>为什么必须等放行之后</b>：区块包在异步管线里被扣住，放行前的显形包会排在它前面、被客户端按
   * 「区块未加载」丢弃；若此时标记已写下且不被清掉，该坐标就会一直不显形（直到区块重发或标记过期）。
   * 把作废放在放行动作里，任何在放行前落下的显形标记都会被清掉，下一轮巡检（≤1 个周期）立即补发。
   *
   * <p><b>只作废该玩家</b>：其它玩家的客户端仍显示我们此前发回的真实方块，把它们一并清掉只会让它们
   * 下个周期重复显形一遍（纯浪费带宽与主线程开销）。
   *
   * <p><b>异常必须吞</b>：本方法在封包放行动作里执行，动作一旦抛出就会干扰 {@code signalOnce} 的
   * 恰好一次语义；而清理失败只会让个别坐标多藏一个周期（下次区块重发会再清），属安全方向。
   */
  private void clearRevealedOnDelivery(String worldName, int chunkX, int chunkZ, UUID playerId) {
    if (worldName == null || playerId == null) {
      return;
    }
    try {
      book.clearChunkMarks(worldName, chunkX, chunkZ, playerId);
    } catch (Throwable throwable) {
      // 清理失败只会让个别坐标多藏一个周期（区块重发/标记过期会再清），属安全方向；但必须留痕。
      logThrottled("区块封包放行后作废已显形标记失败（下一轮巡检会重试）", throwable);
    }
  }

  /**
   * 作废某区块的伪装索引条目与<b>所有玩家</b>在该区块的已显形标记（客户端这次拿的是未伪装 / 无伪装内容）。
   *
   * <p>两处调用：① 本次结果没有任何伪装坐标；② 写回未确认生效（客户端收到的是原始字节）。
   * 两种情况下「索引里记着的坐标」都不再是客户端真实看到的伪装结果，必须整体失效，
   * 否则邻近显形会为不存在的伪装发冗余包，并留下孤儿标记（破坏 revealed ⊆ 清单 的不变式）。
   */
  private void dropChunkRegistration(RewriteTask task) {
    // 清单与所有玩家的标记一并作废（单一入口，见 ChunkRevealBook）
    book.invalidateChunk(task.worldName(), task.chunkX(), task.chunkZ());
  }

  /**
   * 把区块内局部坐标编码差集转为「绝对坐标三元组」（{@code x,y,z} 连续存放），供
   * {@link RevealedSet#removePositions} 批量摘除。
   *
   * <p><b>编码必须与另两处互逆</b>：{@link ObfuscatedChunkIndex#removePositions} 的编码
   * （{@code (y-minHeight)<<8 | (z&15)<<4 | (x&15)}）与 {@link ProximityScanner} 的解码
   * （{@code (chunkX<<4)|(local&15)} 等）。{@code relY = local>>8} 恒非负（登记时 {@code y ≥ minHeight}），
   * 故算术移位无符号问题；负 chunkX 经 {@code (chunkX<<4)|低4位} 与 {@code x>>4} 可逆。
   *
   * <p>包级可见，供离线单测直接驱动三方编码互逆性（真实链路依赖封包上下文，离线不可达）。
   */
  static int[] toAbsoluteCoordinates(int chunkX, int chunkZ, int minHeight, int[] removedLocals) {
    return ChunkRevealBook.toAbsolute(chunkX, chunkZ, minHeight, removedLocals);
  }

  /**
   * 该（世界, 维度）的改写是否需要邻块贴边快照。
   *
   * <p>{@code mode=all}（默认）的档案在改写里<b>不做</b> 6 面遮挡判定，邻块数据一位都用不到：
   * 此时连抓取都省掉——抓取要在主线程 / Folia 区域线程逐格读世界，还会让区块封包多一次
   * 区域线程调度往返。{@code mode=enclosed} 的世界照常抓取。
   */
  private boolean neighborsNeeded(String worldName, AntiXrayConfig.Dimension dimension) {
    // neighbors.enabled 实时读「当前」配置：reload 关闭邻块后立即停止抓取（关闭即零开销），重新开启立即恢复。
    return neighborsAvailable && live().neighbors().enabled()
        && processor.needsNeighbors(worldName, dimension);
  }

  /**
   * 该玩家是否受本模块影响（直通名单绕过 + 反矿透世界判定）。
   *
   * <p>世界名只从实体所属线程发布的快照读（封包线程不读实体活状态、也不按名查世界）；没有快照即
   * 「无法判定」→ 不受影响（批次包因此不登记延迟，由 ProtocolLib 自行放行）。
   *
   * <p>黑名单判定必须读「当前」配置（本监听器不随热重载重建）：否则 reload 后纳入黑名单的世界仍会被改写。
   */
  private boolean appliesTo(UUID playerId) {
    PlayerWorldIndex.WorldContext context = PlayerWorldIndex.context(playerId);
    if (context == null) {
      return false;
    }
    if (bypassRegistry != null && bypassRegistry.isBypassed(playerId)) {
      return false;
    }
    return worldAllowed(live(), context.worldName());
  }

  /**
   * 取「当前」的反矿透配置（实时读取，热重载后立即生效）。
   *
   * <p>本监听器<b>不随热重载重建</b>，而 {@link AntiXrayConfig} 实例会被 reload 整体替换。
   * 凡<b>真正热生效</b>的读取——世界黑名单、超时、{@code remove-block-entities}、
   * {@code neighbors.enabled}——都必须走这里；否则 reload 后仍按启动期配置工作。
   * 例外：缓存指纹用启动期配置（见 {@link #rewriteFingerprint}），因为改写规则本身是启动期冻结的。
   */
  private AntiXrayConfig live() {
    return resolveConfig(config, liveConfig);
  }

  /**
   * 改写结果的全部决定因素指纹：<b>启动期</b>反矿透配置指纹
   * + 调色板选项指纹（{@link ObfuscationProcessor#paletteFingerprint()}）
   * + 本次改写实际用到的邻块快照内容指纹（{@link NeighborEdges#contentFingerprint()}）。
   *
   * <p><b>为什么用启动期配置指纹而不是 {@link #live()}</b>：隐藏方块表、伪装权重、分层与遮挡规则都在
   * {@link ObfuscationProcessor#create} 时冻结，热重载不会重建它。若这里读实时指纹，reload 改完规则后
   * 区块仍按<b>旧规则</b>改写、却以<b>新指纹</b>落盘；之后重启（处理器换成新规则）时同指纹命中这批旧
   * 产物，这些区块的配置改动就永久不生效。用启动期指纹则相反：reload 期间沿用旧指纹，重启后指纹才随
   * 新配置变化，旧槽自然不命中、按新规则重写。
   *
   * <p>调色板位宽预算/自检开关由 {@code bandwidth.yml} 决定却直接改变重写字节；enclosed 模式的遮挡判定
   * 依赖邻块贴边快照内容。读、写两侧都走本方法，保证键一致。{@code remove-block-entities} 不参与指纹：
   * 它只作用于写回时的封包方块实体列表（见 {@code writeBack} 按实时开关施加），从不进入缓存的区块字节。
   */
  private int rewriteFingerprint(NeighborEdges neighbors) {
    // 组合逻辑集中在 RewriteFingerprint：新增会改变改写字节的输入时只需改那一处，
    // 不会再出现「读侧加了、写侧漏了」的静默不命中。
    return RewriteFingerprint.of(config.configHash(), processor.paletteFingerprint(),
        neighbors == null ? 0L : neighbors.contentFingerprint(), neighbors != null);
  }

  /**
   * 实时配置解析：{@code liveConfig} 可用且返回非 null 时取它（「当前」配置），否则回落启动期
   * {@code fallback}。供 {@link #live()} 调用，也兼容 {@code liveConfig == null} 的旧调用方/单测。
   *
   * <p>包级可见，便于离线单测直接验证「模拟 reload 替换配置后取到新配置」
   * （无需实例化整个监听器）。
   */
  static AntiXrayConfig resolveConfig(AntiXrayConfig fallback, Supplier<AntiXrayConfig> liveConfig) {
    AntiXrayConfig current = liveConfig == null ? null : liveConfig.get();
    return current == null ? fallback : current;
  }

  /**
   * 世界是否允许反矿透（统一入口判定，可离线单测）：总开关开启 <b>且</b> 世界不在世界黑名单。
   *
   * <p>黑名单世界一律拒绝——改写路径的入口判定即在此处最早返回，不登记延迟、不建任务、
   * 不抓邻块快照、不读写磁盘缓存。黑名单现在是独立配置（{@code blacklist.yml}），对反矿透与
   * 带宽优化<b>同时</b>生效（带宽侧在各自封包热路径上另做同一判定）。
   */
  static boolean worldAllowed(AntiXrayConfig config, String worldName) {
    return config != null && config.antiXrayAppliesTo(worldName);
  }

  /**
   * 使全部<b>派生缓存</b>立即失效（配置热重载时调用）——只清改写缓存与邻块快照。
   *
   * <p><b>为什么绝不能同时清伪装索引 / 已显形集合</b>：索引记录的是「服务端已经发给客户端的伪装坐标」，
   * 而热重载<b>不会</b>让客户端重收已加载区块——客户端里那些区块仍是假矿。清空索引后，邻近显形再也
   * 不知道「哪里是假矿」，玩家挖到也不会还原，直到区块因走远/重登被重发（与 {@code ProximityRevealer}
   * 停止时「热重载必须不清共享索引」的纪律直接矛盾）。
   * <ul>
   *   <li>新配置下重新改写的区块会自行覆盖（{@code recordChunkWithRemovals} 按区块整条替换）对应条目，
   *       旧条目也会在区块卸载时被清，因此保留不会让索引长期偏离新配置；</li>
   *   <li>{@code RevealedSet} 只是「已发过显形包」的去重集合，保留无害；反过来清空会让下一轮巡检把
   *       同一批坐标重新发一遍（热重载瞬间的重复发包风暴）。</li>
   * </ul>
   */
  public void invalidateAll() {
    cache.invalidateAll();
    if (neighborProvider != null) {
      neighborProvider.invalidateAll();
    }
  }

  /** 改写统计计数（供诊断聚合）。 */
  public RewriteStats stats() {
    return stats;
  }

  /** 当前缓存命中数（诊断用）。 */
  public long cacheHits() {
    return cache.hitCount();
  }

  /** 当前缓存未命中数（诊断用）。 */
  public long cacheMisses() {
    return cache.missCount();
  }

  /** 使某个世界的缓存整体失效（世界卸载时调用），同时清掉该世界的显形结构。 */
  public void invalidateWorld(String worldName) {
    // 先放行并摘除该世界「已交给区域调度器、尚未入池」的抓取任务：世界卸载后这些回调可能永不执行
    // （看门狗到点会放行封包，但登记本身也得有出口，否则整条 PacketEvent 引用链滞留到停用）。
    for (RewriteTask pending : Set.copyOf(pendingCaptures)) {
      if (worldName == null || !worldName.equals(pending.worldName())) {
        continue;
      }
      pendingCaptures.remove(pending);
      pending.releaseOnTimeout();
    }
    cache.invalidateWorld(worldName);
    if (neighborProvider != null) {
      neighborProvider.invalidateWorld(worldName);
    }
    // 清单（含墓碑）与标记一并失效：单一入口见 ChunkRevealBook。
    book.invalidateWorld(worldName);
  }

  /** 当前缓存条目数（诊断用）。 */
  public int cacheSize() {
    return cache.size();
  }

  /** 当前缓存条目占用的近似字节数（诊断用；与 {@code cache.maximum-mb} 换算出的字节上限对账）。 */
  public long cacheBytes() {
    return cache.bytes();
  }

  private void logThrottled(String message, Throwable throwable) {
    logThrottled(message, message, throwable);
  }

  /**
   * 按 {@code throttleKey} 分别限流：同一分类最多提示 {@link Constants#MAX_ERROR_LOGS} 次，WARN 级别。
   *
   * <p>把「分类键」与「日志文案」分开，是为了让文案含可变内容（如异常摘要）时仍能按类别限流：
   * 若直接拿整条文案当键，每出现一个新摘要都会多占一个计数条目、限流也形同虚设。
   * 绝大多数调用点的文案本就是字符串字面量，直接以文案为键（见 2 参重载）。
   */
  private void logThrottled(String throttleKey, String message, Throwable throwable) {
    AtomicInteger counter = errorLogCounters.computeIfAbsent(throttleKey, key -> new AtomicInteger());
    if (counter.incrementAndGet() <= Constants.MAX_ERROR_LOGS) {
      getPlugin().getLogger().log(Level.WARNING, message + "（同类错误最多提示 "
          + Constants.MAX_ERROR_LOGS + " 次）", throwable);
    }
  }

  /** 由「世界名 + 区块坐标」推导的确定性种子：同输入必然同结果，缓存可安全复用。 */
  private static long seed(String worldName, int chunkX, int chunkZ) {
    long hash = 0xcbf29ce484222325L;
    hash = (hash ^ worldName.hashCode()) * 0x100000001b3L;
    hash = (hash ^ chunkX) * 0x100000001b3L;
    hash = (hash ^ chunkZ) * 0x100000001b3L;
    return hash;
  }

  /**
   * 区块内容指纹：用于识别「同一区块位置的字节是否已变化」，避免缓存返回过期内容
   * （这是唯一的内容守卫，宁可慢一点也不能弱化）。
   *
   * <p><b>为什么从标量 FNV-1a 换成两个硬件 CRC</b>：本指纹对<b>每个</b>区块封包都要算一次
   * （缓存命中也要算，因为命中判定必须确认字节没变），而标量 FNV-1a 实测只有约 1.3~1.4 GB/s
   * （本机 200 KB 负载约 143 µs/次，见下表）。改用 JDK 内置、带硬件指令实现的
   * {@link java.util.zip.CRC32C} 与 {@link java.util.zip.CRC32}（<b>两个不同多项式</b>，
   * 组合成 64 位，位宽与原实现相同、不发生强度降级）后实测约 22 GB/s：
   * <pre>
   *   负载 20 KB：FNV 15.6 µs → 1.0 µs；60 KB：41.7 → 2.7 µs；200 KB：142.7 → 8.8 µs
   * </pre>
   * 刻意<b>不用</b>「抽样指纹」（只哈希每 N 字节）：那会漏检落在未采样区间里的单字节改动
   * （本机实测可构造出漏检用例），一旦漏检就是「按旧内容改写的新区块」被下发，属不可接受的正确性风险。
   *
   * <p>校验器按线程复用（{@link ThreadLocal}），热路径零分配：{@link java.util.zip.Checksum}
   * 的 {@code update} 与 {@code getValue} 都不持有外部引用，复用安全。
   *
   * <p><b>兼容性说明</b>：算法变更会让现存磁盘缓存条目的指纹判定为「不符」而被拒绝并重写一次
   * （属预期的一次性重建；与配置指纹变更的处理同构）。
   */
  private static long hash(byte[] data) {
    java.util.zip.Checksum[] checksums = CHECKSUMS.get();
    java.util.zip.Checksum crc32c = checksums[0];
    java.util.zip.Checksum crc32 = checksums[1];
    crc32c.reset();
    crc32.reset();
    crc32c.update(data, 0, data.length);
    crc32.update(data, 0, data.length);
    return (crc32c.getValue() << 32) | crc32.getValue();
  }

  /** 每线程两个校验器（CRC32C + CRC32），避免每个区块封包都新建校验对象。 */
  private static final ThreadLocal<java.util.zip.Checksum[]> CHECKSUMS =
      ThreadLocal.withInitial(() -> new java.util.zip.Checksum[] {
          new java.util.zip.CRC32C(), new java.util.zip.CRC32()});
}