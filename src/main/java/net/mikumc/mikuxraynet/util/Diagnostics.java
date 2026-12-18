package net.mikumc.mikuxraynet.util;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import net.mikumc.mikuxraynet.AntiXrayRuntime;
import net.mikumc.mikuxraynet.MikuXrayNet;
import net.mikumc.mikuxraynet.antixray.ChunkPacketAccessor;
import net.mikumc.mikuxraynet.antixray.ObfuscatedChunkIndex;
import net.mikumc.mikuxraynet.antixray.ProximityStats;
import net.mikumc.mikuxraynet.antixray.RevealedSet;
import net.mikumc.mikuxraynet.antixray.RewriteStats;
import net.mikumc.mikuxraynet.bandwidth.BlockUpdateTrace;
import net.mikumc.mikuxraynet.bandwidth.ThrottlePipeline;
import net.mikumc.mikuxraynet.bandwidth.ThrottleStats;
import net.mikumc.mikuxraynet.bootstrap.DependencyGuard;
import net.mikumc.mikuxraynet.bootstrap.PlatformSupport;
import net.mikumc.mikuxraynet.bootstrap.ProtocolLibHook;
import net.mikumc.mikuxraynet.cache.BufferedLinearV3Format;
import net.mikumc.mikuxraynet.cache.DiskCacheStore;
import net.mikumc.mikuxraynet.concurrency.MikuWorkPool;
import net.mikumc.mikuxraynet.config.AntiXrayConfig;
import net.mikumc.mikuxraynet.config.BandwidthConfig;
import net.mikumc.mikuxraynet.config.MikuConfig;
import net.mikumc.mikuxraynet.config.WorldBlacklistConfig;
import net.mikumc.mikuxraynet.occlusion.OcclusionStats;
import org.bukkit.Bukkit;
import org.bukkit.World;

/**
 * 诊断聚合入口：把反矿透与带宽各模块暴露的计数器、依赖状态与配置有效值汇总为中文状态面板与转储文件。
 *
 * <p><b>零额外开销</b>：各模块只维护 {@code LongAdder}-类轻量计数，本类仅在 {@code status}/{@code dump}
 * 被执行、以及周期运行摘要（{@link #summaryLine()}）定时触发时做一次拉取与字符串拼接，
 * 不在封包热路径上做任何统计工作。
 *
 * <p><b>可测</b>：状态/转储的格式化是<b>静态方法</b>（{@link #formatStatus(Snapshot)} /
 * {@link #formatDump(Snapshot, String)}），可给定固定 {@link Snapshot} 直接断言输出；实例方法只负责
 * 拉取实时快照。注意它们会读少量<b>进程级静态状态</b>（活动黑名单、平台判定、依赖存在性），
 * 因此对同一份 {@code Snapshot} 的输出并非严格确定——不是纯函数，详见各自 javadoc。
 */
public final class Diagnostics {

  /**
   * 转储文件名/导出时间的时间戳格式。
   *
   * <p><b>为什么带毫秒</b>：旧实现只到秒，同一秒内连续执行两次 {@code dump} 会用同一个文件名，
   * 后一次<b>静默覆盖</b>前一次——排查「连续两次 dump 对比」时证据就没了。加上毫秒后同秒不再撞名；
   * 极端情况（同一毫秒两次、或系统时钟回拨）由 {@link #newDumpFile} 追加递增序号兜底，绝不覆盖。
   */
  private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

  /**
   * 转储文件的保留上限：目录里最多保留这么多份 {@code dump-*.txt}，超出后按修改时间删除最旧的。
   *
   * <p><b>为什么需要上限</b>：转储是排查工具、不是运行数据，长期反复执行会无限累积（每份几十 KB）。
   * 取 20 份足以覆盖「近期多次排查」的对照需求，同时把目录占用限制在一个可预期的量级。
   */
  static final int MAX_DUMP_FILES = 20;

  /**
   * 全部指标与配置的不可变快照（测试可构造固定值断言格式）。
   *
   * <p><b>为什么拆嵌套 record</b>：旧的 53 参平铺构造在测试里只能靠「数逗号」对位，极易错位；
   * 现按域分组（环境 / 改写 / 邻近显形 / 带宽 / 线程池 / 磁盘缓存），各组自带空对象兜底
   * （{@code EMPTY}），来源模块未启用时快照直接复用零值组，不再逐字段写 {@code ? null : 0}。
   * 格式化输出与拆分前逐字符一致（由 DiagnosticsTest 锁定）。
   */
  public record Snapshot(
      Env env,
      Rewrite rewrite,
      Proximity proximity,
      Index index,
      // 遮挡判定域：位图驻留量、专用池队列深度与判定计数
      Occlusion occlusion,
      Throttle throttle,
      Pool pool,
      DiskCache diskCache,
      // 区块取数域：反矿透区块封包字段定位状态（fail-open 口径可见）
      ChunkAccessor chunkAccessor,
      AntiXrayConfig antiXray,
      // 附加诊断域（缺失来源拆分、丢弃来源拆分、耗时 p99）：单独成组，避免污染既有字段顺序
      Extras extras,
      // 取证域：最近若干条块更新处置（多坐标包 / 丢弃 / 补发 / 合批校验失败）
      Trace trace,
      BandwidthConfig bandwidth) {

    /**
     * 兼容构造：调用方不提供附加诊断与取证环时用零值组。
     *
     * <p>存在的理由：{@link Snapshot} 的既有调用点（含离线用例）只关心主字段，
     * 不应为了新增一个观测字段而全部改写；附加诊断缺失时按「未采集」渲染，不伪造 0。
     */
    public Snapshot(Env env, Rewrite rewrite, Proximity proximity, Index index, Occlusion occlusion,
        Throttle throttle, Pool pool, DiskCache diskCache, ChunkAccessor chunkAccessor,
        AntiXrayConfig antiXray, BandwidthConfig bandwidth) {
      this(env, rewrite, proximity, index, occlusion, throttle, pool, diskCache, chunkAccessor,
          antiXray, Extras.EMPTY, Trace.EMPTY, bandwidth);
    }

    /** 兼容构造：提供附加诊断、但没有取证环的调用点。 */
    public Snapshot(Env env, Rewrite rewrite, Proximity proximity, Index index, Occlusion occlusion,
        Throttle throttle, Pool pool, DiskCache diskCache, ChunkAccessor chunkAccessor,
        AntiXrayConfig antiXray, Extras extras, BandwidthConfig bandwidth) {
      this(env, rewrite, proximity, index, occlusion, throttle, pool, diskCache, chunkAccessor,
          antiXray, extras, Trace.EMPTY, bandwidth);
    }

    /**
     * 取证域：最近若干条块更新处置的<b>预格式化文本</b>（每行一条，最新在前）。
     *
     * <p>为什么不直接持有带宽域的 {@code BlockUpdateTrace.Entry}：诊断层只负责渲染；格式一旦演进
     * （加字段、改措辞）不必穿透到带宽域，同时保持 {@link Snapshot} 可离线构造与断言。
     */
    public record Trace(List<String> lines) {

      /** 未采集时的空环。 */
      public static final Trace EMPTY = new Trace(List.of());

      /** 是否采到了处置记录。 */
      public boolean collected() {
        return !lines.isEmpty();
      }
    }

    /** 配置指纹（取自反矿透配置；无配置时为 0）。 */
    public int configFingerprint() {
      return antiXray == null ? 0 : antiXray.configHash();
    }

    /**
     * 附加诊断域：把「一个大数字拆开」的来源拆分、兜底计数与世界归属计数放进同一处，避免继续膨胀主字段。
     *
     * <p>为什么这些必须拆：实机 dump（45 人 / 16 小时）里「丢弃 62.8 万」「缺遮挡数据 60.2 万」
     * 各只有一个总数，无法判断是正常运营（真切维 / 世界刚加载）还是缺陷（守卫误判 / 段未建表）；
     * 而「视野增量 最大 63.7 ms」与 0.3 ms 预算差两个数量级，单看最大值只会得出错误结论——
     * 最大值被 GC 与线程调度污染，p99 才是算法口径。
     *
     * <p><b>世界归属的几类故障只分列、不合并</b>：入口未知 / 两源冲突是「原包」，冲刷未知是「批次」，
     * 弃旧连接是「原包」，索引纠偏是「次数」——量纲不同，任何汇总数都会让「到底丢没丢更新」失去判据。
     *
     * @param viewChangeP99Millis 视野增量巡检耗时的 p99（毫秒）；{@code NaN} = 无样本，{@code Infinity} = 落在最高档
     */
    public record Extras(long discardedByDimensionEvent, long discardedByPositionSnapshot,
        long discardedByBlacklist, long discardedByFlushSnapshot, long unknownSectionNoStore,
        long unknownSectionNoEntry, double viewChangeP99Millis, long discardRedeemed,
        long mergeVerifyFailed, long sendFailed, long snapshotResync,
        long worldUnknown, long worldConflict, long flushUnknown, long pendingOldSession,
        long indexRepaired) {

      /** 兼容构造（不含世界归属五项，等价于全 0）：旧快照不伪造这些计数。 */
      public Extras(long discardedByDimensionEvent, long discardedByPositionSnapshot,
          long discardedByBlacklist, long discardedByFlushSnapshot, long unknownSectionNoStore,
          long unknownSectionNoEntry, double viewChangeP99Millis, long discardRedeemed,
          long mergeVerifyFailed, long sendFailed, long snapshotResync) {
        this(discardedByDimensionEvent, discardedByPositionSnapshot, discardedByBlacklist,
            discardedByFlushSnapshot, unknownSectionNoStore, unknownSectionNoEntry,
            viewChangeP99Millis, discardRedeemed, mergeVerifyFailed, sendFailed, snapshotResync,
            0L, 0L, 0L, 0L, 0L);
      }

      /** 未采集附加诊断时的零值兜底。 */
      public static final Extras EMPTY =
          new Extras(0L, 0L, 0L, 0L, 0L, 0L, Double.NaN, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);

      /** 是否采到了附加诊断（p99 为 NaN 即未采集，渲染层据此写「未采集」而不是 0 ms）。 */
      public boolean collected() {
        return !Double.isNaN(viewChangeP99Millis);
      }
    }

    /**
     * 区块取数域：反矿透区块封包字段定位状态（可见的 fail-open 口径）。
     *
     * <p><b>为什么要它</b>：MC 26.3 移除区块数据构造器后，若字段定位失败，反矿透会<b>静默</b>
     * fail-open（放行原包、矿物以真实状态下发）——「改写计数看起来正常但玩家仍能透视」无法归因。
     * 把字段定位结果汇总进状态面板，即可一眼区分「字段级全命中 / 降级不剔方块实体 / 完全不可用」。
     *
     * @param state 可打印的中文状态（取自 {@link ChunkPacketAccessor.AccessorState#label()}）
     */
    public record ChunkAccessor(String state) {

      /** 反矿透未启用（未解析）时的零值兜底。 */
      public static final ChunkAccessor EMPTY =
          new ChunkAccessor(ChunkPacketAccessor.AccessorState.UNRESOLVED.label());
    }

    /** 依赖与运行环境（依赖就绪性、平台、直通玩家数、版本标识）。 */
    public record Env(boolean packetEventsReady, boolean protocolLibReady, boolean folia,
        boolean antiXrayActive, int bypassPlayers, String serverVersion, String javaVersion,
        String pluginVersion) {
    }

    /**
     * 区块改写域：改写缓存（按区块共享）、改写计数与字节口径统计（P0-1）。
     *
     * <p>字节口径只统计真正改写的区块：{@code bytesSaved = bytesOriginal − bytesOutput}，
     * 可能为负（升位/扩容时输出更大）。{@code paletteBitsSummary} 为改写 section 的
     * bitsPerBlock 直方图摘要（dump 展示封顶/裁剪/降位效果；无采样为「无采样」）。
     *
     * <p><b>{@code cacheHits} 是「键命中且未过期」，不等于「用上了」</b>：其中被
     * {@code cacheContentRejected}（内容指纹已变）作废的实际等同未命中。要看内存缓存真正起了多少作用，
     * 应看有效命中率 {@code (cacheHits - cacheContentRejected) / (cacheHits + cacheMisses)}
     * （分母即全部查询次数，因为作废的命中是 {@code cacheHits} 的子集）。
     * 另外 {@code cacheMisses + cacheContentRejected = 磁盘查询次数}，可用来和磁盘缓存一行的分母对账。
     *
     * <p><b>{@code cacheContentRejected} 与 {@code replaySkipped} 都是「合计」</b>：前者拆成
     * {@code cacheRejectedSourceChanged}（内容真的变了，正常失效）与 {@code cacheRejectedOcclusionMissing}
     * （缺遮挡位图、被迫重写——持续增长说明遮挡建表在这批区块上失败，而缺位图的区块会一直按「缺数据 = 遮挡」
     * 藏住矿）；后者拆成四类放弃（观测缺失 / 淘汰 / 区域失败 / 覆盖丢失）再加一条正面证据
     * {@code replayDelivered}。只有合计时，「补发没发生」看不出问题在协议、线程还是会话侧。
     *
     * <p><b>{@code replayDelivered} 不是「补发成功数」</b>：它只回答「交付链路通不通」——统计的是「已写出回调
     * 到达」，包含「确认到了、但会话/世界已变而直接返回」这条路径，所以不能当补发成功的分子。四类放弃之和恒等于
     * {@code replaySkipped}，而它与 {@code replayDelivered} 只是不相交，<b>不存在</b>「两者相加 = 总数」的恒等式
     * （同一区块可能确认到达后既有脏格要补、又因会话失效丢失）。
     *
     * <p>{@code indexSkippedOnWriteBackFailure} 是「写回未确认生效 → 连旧索引登记一起作废」的次数
     * （{@code writeBackFailures} 的子集）；{@code occlusionCaptureFailures} /
     * {@code occlusionPublishSkipped} 是遮挡建表的失败与「因期间有方块补丁而跳过覆盖的段数」——
     * 三者都是此前完全静默、却直接决定「矿能不能被还原」的路径。
     */
    public record Rewrite(long cacheHits, long cacheMisses, int cacheEntries, long cacheBytes,
        long cacheContentRejected,
        long chunksRewritten, long blocksReplaced, long chunksSkipped, long chunksFailed,
        long writeBackFailures, long chunksTimedOut, long chunksSkippedQueueFull,
        long bytesOriginal, long bytesOutput, long bytesSaved, String paletteBitsSummary,
        long indexSkippedOnWriteBackFailure, long occlusionCaptureFailures,
        long occlusionPublishSkipped, long replayCells, long replaySkipped,
        // 两个「命中但作废」的子项：内容真的变了（正常失效）与缺遮挡位图（建表回归）处置完全不同
        long cacheRejectedSourceChanged, long cacheRejectedOcclusionMissing,
        // 在途更新的交付确认：成功执行 + 四类放弃（观测缺失 / 淘汰 / 区域失败 / 覆盖丢失）
        long replayDelivered, long replayUnobserved, long replayEvicted, long replayRegionFailures,
        long replayCoverageLost) {

      /**
       * 兼容构造（不含三项新增的「静默路径」计数，等价于全 0）。
       *
       * <p>单测用它构造「旧版快照」形态，验证新增字段缺失时的格式化输出与零值语义。
       */
      public Rewrite(long cacheHits, long cacheMisses, int cacheEntries,
          long cacheContentRejected,
          long chunksRewritten, long blocksReplaced, long chunksSkipped, long chunksFailed,
          long writeBackFailures, long chunksTimedOut, long chunksSkippedQueueFull,
          long bytesOriginal, long bytesOutput, long bytesSaved, String paletteBitsSummary) {
        this(cacheHits, cacheMisses, cacheEntries, 0L, cacheContentRejected, chunksRewritten,
            blocksReplaced, chunksSkipped, chunksFailed, writeBackFailures, chunksTimedOut,
            chunksSkippedQueueFull, bytesOriginal, bytesOutput, bytesSaved, paletteBitsSummary,
            0L, 0L, 0L, 0L, 0L);
      }

      /**
       * 兼容构造（不含「子项拆分」七个计数，等价于全 0）。
       *
       * <p>子项缺失时面板只写「子项与总数分别读取，无法原子比较」（中性口径，不判故障）——见
       * {@code splitInner} 的口径说明。
       */
      public Rewrite(long cacheHits, long cacheMisses, int cacheEntries, long cacheBytes,
          long cacheContentRejected,
          long chunksRewritten, long blocksReplaced, long chunksSkipped, long chunksFailed,
          long writeBackFailures, long chunksTimedOut, long chunksSkippedQueueFull,
          long bytesOriginal, long bytesOutput, long bytesSaved, String paletteBitsSummary,
          long indexSkippedOnWriteBackFailure, long occlusionCaptureFailures,
          long occlusionPublishSkipped, long replayCells, long replaySkipped) {
        this(cacheHits, cacheMisses, cacheEntries, cacheBytes, cacheContentRejected,
            chunksRewritten, blocksReplaced, chunksSkipped, chunksFailed, writeBackFailures,
            chunksTimedOut, chunksSkippedQueueFull, bytesOriginal, bytesOutput, bytesSaved,
            paletteBitsSummary, indexSkippedOnWriteBackFailure, occlusionCaptureFailures,
            occlusionPublishSkipped, replayCells, replaySkipped, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
      }

      /** 反矿透未启用时的零值兜底。 */
      public static final Rewrite EMPTY =
          new Rewrite(0L, 0L, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, "无采样",
              0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);

      /** 真正用上的命中数（键命中且内容指纹一致）；被 {@code cacheContentRejected} 作废的不计入。 */
      public long effectiveCacheHits() {
        return Math.max(0L, cacheHits - cacheContentRejected);
      }
    }

    /**
     * 邻近显形域：显形发包与视锥/射线剔除计数，以及过度显形的抽样统计。
     *
     * <p>{@code rayCulledMissingData} 是 {@code rayCulled} 的<b>子集</b>（上界式归因）：剔除时判定期间
     * 曾触碰过「无位图数据」的 section。位图判定的缺数据规则是「无数据 = 遮挡」，只有这个子集持续
     * 偏高才说明是缺数据在憋住显形；≈0 则表示剔除来自真实遮挡。
     */
    public record Proximity(long revealsSent, long revealsSkipped, long revealsUnregistered,
        long frustumCulled, long rayCulled, long rayCulledMissingData, long overRevealSampled,
        long overRevealWasted, long viewChangeScans, long viewChangeNanos, long viewChangeMaxNanos,
        long viewChangeBudgetExhausted, long passesSkippedNoCapacity, long prefilterDropped,
        long windowFarthestBlocks, long breakSweepSent, long breakSweepBudgetExhausted,
        long periodicVisited, long periodicContinued, long taskRestarts, long breakSweepQueueDropped,
        long miningTargetCorrections, long miningLiveReveals) {

      /** 邻近显形未启用时的零值兜底。 */
      public static final Proximity EMPTY =
          new Proximity(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
              0L, 0L, 0L, 0L, 0L, 0L);
    }

    /** 显形索引域：伪装区块索引（按区块共享）与按玩家的已显形集合的持有量与安全阀计数。 */
    public record Index(int obfuscatedChunkCount, int obfuscatedPositionCount,
        int revealedPositionCount, long revealedRegisteredTotal,
        long indexEvictedByCapacity, long revealedDroppedByCapacity,
        long obfuscatedRegisteredTotal, long obfuscatedInvalidatedTotal) {

      /** 显形索引未启用时的零值兜底。 */
      public static final Index EMPTY = new Index(0, 0, 0, 0L, 0L, 0L, 0L, 0L);
    }

    /**
     * 遮挡判定域：位图驻留量与专用池队列深度，以及判定计数（提交 / 完成 / 超时丢弃 / 队列满拒收 /
     * 判定异常 / 遮挡数据缺失）与射线累计耗时。
     *
     * <p><b>为什么「缺遮挡数据」必须单列</b>：它是「区块没被建过表」的覆盖率观测点——只要它持续偏高，
     * 就说明大量区块查不到位图（射线一律按不遮挡放行，实体只是少藏、不会误藏）。真机调优时它比
     * 「隐藏数」更能说明遮挡判定是否真的覆盖到了玩家周围的区块。
     *
     * <p><b>为什么「判定异常」必须单列</b>：单条判定在工作线程内抛异常会被就地吞掉（不改变显示状态，
     * 方向安全），但若这类输入持续出现，说明射线链路存在越界/畸形坐标等异常输入；这一计数不落盘、
     * 不进日志，若此处不回显便完全不可观测（故障会表现为「部分判定静默丢失」而无人知晓）。
     *
     * @param active          遮挡判定引擎是否已真正接线（引擎已起 + 数据源可用）
     * @param sectionsResident 当前驻留的遮挡 section 条目总数（跨世界求和）
     * @param queueDepth      专用池当前排队的判定数（持续接近队列上限说明引擎线程跟不上）
     * @param patchFailures   补丁失败（拿不到新方块口径）的格数（这些格已被置为「不遮挡」，属「少藏」方向）
     * @param computeFailures 单条判定在工作线程内抛异常被就地吞掉的次数（持续非 0 = 存在异常输入，需定位）
     * @param stateIdFallbacks 补丁「拿不到状态 id、回落 Material 级近似」的格数（&gt;0 说明补丁暂时无法与
     *                        位图逐状态一致，只能按方块级近似）
     */
    public record Occlusion(boolean active, int sectionsResident, int queueDepth, long submitted,
        long computed, long timeoutDiscarded, long rejectedQueueFull, long computeFailures,
        long unknownSection, long nanosTotal, long patched, long patchFailures,
        long stateIdFallbacks) {

      /** 遮挡判定未接线时的零值兜底。 */
      public static final Occlusion EMPTY =
          new Occlusion(false, 0, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
    }

    /**
     * 带宽域：零位移取消、变更合并、实体剔除（含复检与视锥口径）与 AFK / 降视距计数。
     *
     * @param entityMovePackets       三种实体更新包各自的到达次数（纯位移 / 位移+朝向 / 朝向）
     * @param entityMoveShapeMismatch 纯位移包因位移字段数不足 3 被放行的次数（布局与预期不符的信号）
     * @param frustumHidden             因「视野锥外 + 超出距离门」被隐藏的实体数（视锥剔除子项）
     * @param frustumShown              转头后经复检恢复的视锥隐藏实体数（视锥剔除子项的恢复侧）
     */
    public record Throttle(long entityPacketsCancelled, long entityPacketsPassed,
        long entityMovePackets, long entityMoveRotPackets, long entityLookPackets,
        long entityMoveShapeMismatch,
        long blockMergeBatches, long blockChangesMerged, long blockChangesPassed,
        long blockChangesDiscarded,
        long entitiesHidden, long entitiesShown, int entitiesHiddenNow,
        long recheckSubmitted, long recheckHidden, long recheckShown,
        long frustumHidden, long frustumShown,
        int afkPlayers, long afkEntered, long afkPacketsDropped,
        long viewDistanceReduced, long viewDistanceRestored,
        long blockMergeFlushes, long blockMergeFlushNanos, boolean cleanupIncomplete,
        long motionSkips, Recheck recheck) {

      /**
       * 实体复检的<b>通道拆分</b>与账本瞬时量（{@code EntityCuller#recheck} 的观测口径）。
       *
       * <p><b>为什么必须单列</b>：只有 {@code recheckSubmitted} 一个合计值时，「复检」这个数字既可能是
       * 「轮转在推进真实实体」，也可能是「通道①在全量扫描已卸载实体留下的死条目」——两者的处置方向完全
       * 相反（前者正常、后者要查为什么摘不掉）。拆开之后「扫描 / 摘除失效 / 保留」三条口径可对账，
       * 且 {@code scanned = alive + stale} 恒成立。
       *
       * @param firstPassScanned 通道①（已隐藏账本）本周期遍历到的条目数
       * @param firstPassStale   通道①其中判定为「实体已移除 / 已卸载」并就地摘除的条数
       * @param batchScanned     通道②（轮转队列）本周期取出的批条目数
       * @param batchStale       通道②其中判定为已失效并摘除的条数
       * @param nearSkipped      通道②因「处于强制可见距离内（通道①同拍已处理）」而整段跳过的实体数
       * @param rotationLength   全部玩家的轮转队列总长（瞬时值）
       * @param hiddenAlive      隐藏账本中存活条目数（瞬时值）
       * @param hiddenStale      隐藏账本中已失效条目数（瞬时值）
       */
      public record Recheck(long firstPassScanned, long firstPassStale,
          long batchScanned, long batchStale, long nearSkipped,
          int rotationLength, int hiddenAlive, int hiddenStale) {

        /** 复检计数未接线时的零值兜底。 */
        public static final Recheck EMPTY = new Recheck(0L, 0L, 0L, 0L, 0L, 0, 0, 0);

        /**
         * 通道①本周期<b>保留</b>下来的条目数（= 扫描 − 已失效）。
         *
         * <p>两个 {@code LongAdder} 分别求和，热路径正在自增时可能出现极小的负差；按 0 兜底，
         * 面板不显示负数。
         */
        public long firstPassAlive() {
          return Math.max(0L, firstPassScanned - firstPassStale);
        }
      }

      /**
       * 兼容构造（不含 {@code cleanupIncomplete}，等价于「清理完整」）。
       *
       * <p>单测用它构造「旧版快照」形态，验证新增字段缺失时的格式化输出与零值语义。
       */
      public Throttle(long entityPacketsCancelled, long entityPacketsPassed,
          long entityMovePackets, long entityMoveRotPackets, long entityLookPackets,
          long entityMoveShapeMismatch,
          long blockMergeBatches, long blockChangesMerged, long blockChangesPassed,
          long entitiesHidden, long entitiesShown, int entitiesHiddenNow,
          long recheckSubmitted, long recheckHidden, long recheckShown,
          long frustumHidden, long frustumShown,
          int afkPlayers, long afkEntered, long afkPacketsDropped,
          long viewDistanceReduced, long viewDistanceRestored,
          long blockMergeFlushes, long blockMergeFlushNanos) {
        this(entityPacketsCancelled, entityPacketsPassed, entityMovePackets, entityMoveRotPackets,
            entityLookPackets, entityMoveShapeMismatch, blockMergeBatches, blockChangesMerged,
            blockChangesPassed, 0L, entitiesHidden, entitiesShown, entitiesHiddenNow, recheckSubmitted,
            recheckHidden, recheckShown, frustumHidden, frustumShown, afkPlayers, afkEntered,
            afkPacketsDropped, viewDistanceReduced, viewDistanceRestored, blockMergeFlushes,
            blockMergeFlushNanos, false, 0L, Recheck.EMPTY);
      }

      /** 带宽优化未启用时的零值兜底。 */
      public static final Throttle EMPTY = new Throttle(
          0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0,
          0L, 0L, 0L, 0L, 0L, 0, 0L, 0L, 0L, 0L, 0L, 0L, false, 0L, Recheck.EMPTY);
    }

    /** 工作线程池域：线程数、活动数与队列占用。 */
    public record Pool(int threads, int active, int queueSize, int queueCapacity) {

      /** 工作线程池未启用时的零值兜底。 */
      public static final Pool EMPTY = new Pool(0, 0, 0, 0);
    }

    /**
     * 磁盘缓存域：命中、持有量、打开的区域文件数与「为什么没命中 / 命中了却没用上」的拆解计数。
     *
     * <p>{@code expiredRemoved} / {@code configMismatchRemoved} / {@code payloadRejected} / {@code rejectedBy*}
     * 是排查「命中率异常」的关键：
     * 过期清理说明条目活不过配置的 expire-seconds（配短了等于关掉缓存），
     * <b>配置指纹清理</b>说明条目是旧配置改写的（升级 / 改过会影响改写结果的配置后必然出现一大批，
     * 属正常的「缓存整体重建」），
     * 写入被拒说明容量/文件大小上限在拦，{@code payloadRejected} 说明读到的负载与本次要改写的字节不符
     * （内容真变了，或信封损坏）——这两类由 {@code payloadRejectedSourceHash}（内容过期，正常失效）与
     * {@code payloadRejectedEnvelopeFault}（负载损坏 / 容器格式与代码不一致）分开计数：前者无需处置，
     * 后者持续增长就要清缓存并查盘。
     *
     * <p><b>注意 {@code hits} 是「读到了条目」，不等于「用上了」</b>：其中被 {@code payloadRejected}
     * 拒掉的（内容指纹不符）实际等同于未命中（会回退整块重写）。要判断磁盘缓存真正起了多少作用，
     * 应看有效命中率 {@code (hits - payloadRejected) / (hits + misses)}
     * （分母即全部查询次数，因为被拒的命中是 {@code hits} 的子集）。
     */
    public record DiskCache(boolean running, long hits, long misses, int entries, int openFiles,
        long expiredRemoved, long configMismatchRemoved, long payloadRejected,
        long rejectedByCapacity, long rejectedBySize, long rejectedByBacklog, long errors,
        // 「读到了但用不上」的两个子项：内容过期（正常失效）与信封/数据故障（负载损坏或格式不符）
        long payloadRejectedSourceHash, long payloadRejectedEnvelopeFault) {

      /** 旧调用提供的是已装配缓存的计数；缺少实例使用 EMPTY，不从零计数猜运行状态。 */
      public DiskCache(long hits, long misses, int entries, int openFiles, long expiredRemoved,
          long configMismatchRemoved, long payloadRejected, long rejectedByCapacity,
          long rejectedBySize, long rejectedByBacklog, long errors, long payloadRejectedSourceHash,
          long payloadRejectedEnvelopeFault) {
        this(true, hits, misses, entries, openFiles, expiredRemoved, configMismatchRemoved,
            payloadRejected, rejectedByCapacity, rejectedBySize, rejectedByBacklog, errors,
            payloadRejectedSourceHash, payloadRejectedEnvelopeFault);
      }

      /** 兼容构造（不含两个子项，等价于全 0）：面板只写「无法原子比较」的中性口径，不判故障。 */
      public DiskCache(long hits, long misses, int entries, int openFiles, long expiredRemoved,
          long configMismatchRemoved, long payloadRejected, long rejectedByCapacity,
          long rejectedBySize, long rejectedByBacklog, long errors) {
        this(hits, misses, entries, openFiles, expiredRemoved, configMismatchRemoved, payloadRejected,
            rejectedByCapacity, rejectedBySize, rejectedByBacklog, errors, 0L, 0L);
      }

      /** 磁盘缓存未启用时的零值兜底。 */
      public static final DiskCache EMPTY =
          new DiskCache(false, 0L, 0L, 0, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);

      /** 真正用上的命中数（读到条目且负载可用）；被 {@code payloadRejected} 拒掉的不计入。 */
      public long effectiveHits() {
        return Math.max(0L, hits - payloadRejected);
      }
    }
  }

  private final MikuXrayNet plugin;

  public Diagnostics(MikuXrayNet plugin) {
    this.plugin = plugin;
  }

  /** 拉取实时指标并生成状态面板（全中文，顺序稳定）。 */
  public List<String> statusLines() {
    return formatStatus(snapshot());
  }

  /**
   * 拉取实时指标并生成「单行运行摘要」（{@code bandwidth.yml: diagnostics.interval-seconds} 驱动的
   * 周期日志用）：复用 {@link #snapshot()}，只输出最关键的计数，绝不输出整个状态面板刷屏。
   */
  public String summaryLine() {
    return formatSummaryLine(snapshot());
  }

  /** 单行运行摘要格式化（纯函数，恒为一行，不含换行）。 */
  public static String formatSummaryLine(Snapshot s) {
    return "运行摘要：反矿透 " + (s.env().antiXrayActive() ? "生效" : "未生效")
        + "｜区块改写 " + s.rewrite().chunksRewritten() + "（异常 " + s.rewrite().chunksFailed()
        + "，超时放行 " + s.rewrite().chunksTimedOut() + "）"
        + "｜显形发送 " + s.proximity().revealsSent() + "，坐标跳过 " + s.proximity().revealsSkipped()
        + "，周期续扫 " + s.proximity().periodicContinued()
        // 与状态面板/转储用同一口径：合并计的是「原包数」而非「合并结果的条数」
        + "｜变更合并 " + s.throttle().blockMergeBatches()
        + "（合并 " + s.throttle().blockChangesMerged() + " 个原包）"
        + "｜实体隐藏 " + s.throttle().entitiesHidden() + "/恢复 " + s.throttle().entitiesShown()
        + "（当前隐藏中 " + s.throttle().entitiesHiddenNow() + "）"
        // 遮挡判定只带最关键的三个量（是否接线 / 队列积压 / 缺数据），避免单行摘要被塞满
        + "｜磁盘缓存命中 " + s.diskCache().hits() + "，条目约 " + s.diskCache().entries()
        + "｜遮挡判定 " + (s.occlusion().active() ? "已接线" : "未接线")
        + "（位图 " + s.occlusion().sectionsResident() + "，队列 " + s.occlusion().queueDepth()
        + "，缺数据 " + s.occlusion().unknownSection() + "）"
        + "｜队列 " + s.pool().queueSize() + "/" + s.pool().queueCapacity();
  }

  /** 拉取实时指标并生成转储文本。 */
  /**
   * 运行环境 / 模块接线 / 最近告警 / 最近重载 / 磁盘目录（实例方法：需要读 Bukkit 与插件状态）。
   *
   * <p>只收集数据、不下结论：这些值由人（或分析工具）在拿到 dump 后判断。
   * 任何一项读取失败只影响该行，不中断整份转储。
   *
   * <p><b>必须在全局区域线程调用</b>：{@code Bukkit#getTPS} / {@code getWorlds} / {@code getOnlinePlayers}
   * 在部分服务端分支（如 Shiroha）会校验调用线程，在异步线程读到的是「读取失败」。
   */
  public String runtimeSection() {
    StringBuilder sb = new StringBuilder(3072);
    sb.append('\n').append("---- 运行环境 ----\n");
    try {
      sb.append("在线人数：").append(Bukkit.getOnlinePlayers().size()).append('\n');
    } catch (Throwable ignored) {
      sb.append("在线人数：（读取失败）\n");
    }
    try {
      double[] tps = Bukkit.getTPS();
      sb.append("TPS（1m/5m/15m）：")
          .append(String.format(Locale.ROOT, "%.2f / %.2f / %.2f", tps[0], tps[1], tps[2]));
    } catch (Throwable ignored) {
      sb.append("TPS：（读取失败）");
    }
    // 先取值再拼串：getAverageTickTime 抛异常时若已 append 了前缀，会出现「平均 tick：；平均 tick：（读取失败）」
    double mspt;
    try {
      mspt = Bukkit.getAverageTickTime();
    } catch (Throwable ignored) {
      mspt = -1.0D;
    }
    sb.append("；平均 tick：")
        .append(mspt < 0 ? "（读取失败）" : String.format(Locale.ROOT, "%.2f ms", mspt))
        .append('\n');
    try {
      sb.append("视距：view=").append(Bukkit.getViewDistance())
          .append("，simulation=").append(Bukkit.getSimulationDistance())
          .append("；世界数=").append(Bukkit.getWorlds().size()).append('\n');
    } catch (Throwable ignored) {
      sb.append("视距：（读取失败）\n");
    }
    Runtime runtime = Runtime.getRuntime();
    long mb = 1024L * 1024L;
    sb.append("堆内存：已用 ").append((runtime.totalMemory() - runtime.freeMemory()) / mb)
        .append(" MB / 已分配 ").append(runtime.totalMemory() / mb)
        .append(" MB / 上限 ").append(runtime.maxMemory() / mb).append(" MB")
        .append("；活动线程：").append(Thread.activeCount()).append('\n');
    sb.append("系统：").append(System.getProperty("os.name", "?")).append(' ')
        .append(System.getProperty("os.arch", "?")).append("；CPU：")
        .append(runtime.availableProcessors()).append(" 核；Java：")
        .append(System.getProperty("java.version", "?")).append('\n');
    try {
      long uptime = ManagementFactory.getRuntimeMXBean().getUptime() / 1000L;
      sb.append("运行时长（JVM）：").append(formatDuration(uptime)).append('\n');
    } catch (Throwable ignored) {
      sb.append("运行时长：（读取失败）\n");
    }
    try {
      int normal = 0;
      int nether = 0;
      int end = 0;
      int other = 0;
      for (World world : Bukkit.getWorlds()) {
        int players = world.getPlayers().size();
        switch (world.getEnvironment()) {
          case NORMAL -> normal += players;
          case NETHER -> nether += players;
          case THE_END -> end += players;
          default -> other += players;
        }
      }
      sb.append("玩家分布（按维度）：主世界 ").append(normal).append(" / 地狱 ").append(nether)
          .append(" / 末地 ").append(end).append(" / 其它 ").append(other).append('\n');
    } catch (Throwable ignored) {
      sb.append("玩家分布：（读取失败）\n");
    }
    try {
      org.bukkit.plugin.Plugin[] plugins = Bukkit.getPluginManager().getPlugins();
      StringBuilder list = new StringBuilder();
      int printed = 0;
      for (org.bukkit.plugin.Plugin installed : plugins) {
        if (printed >= 40) {
          list.append("…");
          break;
        }
        if (printed > 0) {
          list.append('、');
        }
        String version;
        try {
          version = installed.getPluginMeta().getVersion();
        } catch (Throwable ignored) {
          version = "?";
        }
        list.append(installed.getName()).append('=').append(version);
        printed++;
      }
      sb.append("插件（共 ").append(plugins.length).append(" 个）：").append(list).append('\n');
      appendInstalledVersion(sb, "ProtocolLib");
      appendInstalledVersion(sb, "packetevents");
      appendInstalledVersion(sb, "ViaVersion");
      appendInstalledVersion(sb, "ViaBackwards");
      appendInstalledVersion(sb, "Geyser-Spigot");
    } catch (Throwable ignored) {
      sb.append("插件列表：（读取失败）\n");
    }

    sb.append('\n').append("---- 模块接线 ----\n");
    try {
      AntiXrayRuntime runtimeState = plugin.antiXrayRuntime();
      if (runtimeState == null) {
        sb.append("反矿透：未装配\n");
      } else {
        sb.append("反矿透：ProtocolLib=").append(yesNo(runtimeState.protocolLibHook() != null))
            .append("，工作池=").append(yesNo(runtimeState.workPool() != null))
            .append("，磁盘缓存=").append(yesNo(runtimeState.diskCacheStore() != null))
            .append("，邻近显形=").append(yesNo(runtimeState.proximityStats() != null))
            .append("，遮挡仓库=").append(yesNo(runtimeState.occlusionStores() != null)).append('\n');
      }
      ThrottlePipeline pipeline = plugin.bandwidthPipeline();
      sb.append("带宽：").append(pipeline == null ? "未装配" : "已装配").append('\n');
    } catch (Throwable ignored) {
      sb.append("模块接线：（读取失败）\n");
    }

    sb.append('\n').append("---- 最近告警（插件日志，最新在前，最多 32 条）----\n");
    List<String> warnings = LogBuffer.recent(32);
    if (warnings.isEmpty()) {
      sb.append("（无）\n");
    } else {
      for (String line : warnings) {
        sb.append(line).append('\n');
      }
    }

    sb.append('\n').append("---- 最近一次热重载 ----\n");
    try {
      long at = plugin.lastReloadAt();
      if (at <= 0) {
        sb.append("本次启动后未执行\n");
      } else {
        sb.append("时间：").append(java.time.LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(at), java.time.ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append('\n');
        for (String line : plugin.lastReloadResult()) {
          sb.append(line).append('\n');
        }
      }
    } catch (Throwable ignored) {
      sb.append("（读取失败）\n");
    }

    sb.append('\n').append("---- 磁盘缓存目录 ----\n");
    Path cache = plugin.getDataFolder().toPath().resolve("cache");
    sb.append("路径：").append(cache).append('\n');
    long files = 0L;
    long bytes = 0L;
    boolean capped = false;
    try (java.util.stream.Stream<Path> stream = Files.walk(cache)) {
      Iterator<Path> iterator = stream.iterator();
      while (iterator.hasNext()) {
        Path path = iterator.next();
        if (!Files.isRegularFile(path)) {
          continue;
        }
        files++;
        try {
          bytes += Files.size(path);
        } catch (Throwable ignored) {
          // 单个文件读不到只少算这一份
        }
        if (files >= 20000) {
          capped = true;
          break;
        }
      }
    } catch (Throwable ignored) {
      // 目录不存在 / 无权限：下面按已知信息输出
    }
    sb.append("文件数：").append(files).append(capped ? "（已截断，实际更多）" : "")
        .append("；总大小：")
        .append(String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))).append('\n');
    try {
      Path marker = cache.resolve("plugin-version.txt");
      sb.append("版本标记：")
          .append(Files.isRegularFile(marker) ? Files.readString(marker).trim() : "（无）")
          .append("；容器格式版本：0x")
          .append(String.format(Locale.ROOT, "%02x", BufferedLinearV3Format.VERSION)).append('\n');
    } catch (Throwable ignored) {
      sb.append("版本标记：（读取失败）\n");
    }
    return sb.toString();
  }

  /** 事故时长：秒 → 「X 天 Y 小时 Z 分」。 */
  private static String formatDuration(long seconds) {
    long days = seconds / 86400L;
    long hours = (seconds % 86400L) / 3600L;
    long minutes = (seconds % 3600L) / 60L;
    if (days > 0) {
      return days + " 天 " + hours + " 小时 " + minutes + " 分";
    }
    if (hours > 0) {
      return hours + " 小时 " + minutes + " 分";
    }
    return minutes + " 分";
  }

  private static String yesNo(boolean value) {
    return value ? "是" : "否";
  }

  /** 已知前置插件的版本（未安装则不输出）。 */
  private static void appendInstalledVersion(StringBuilder sb, String pluginName) {
    try {
      org.bukkit.plugin.Plugin installed = Bukkit.getPluginManager().getPlugin(pluginName);
      if (installed != null) {
        sb.append("前置 ").append(pluginName).append('=')
            .append(installed.getPluginMeta().getVersion()).append('\n');
      }
    } catch (Throwable ignored) {
      // 单个前置读取失败不影响其它行
    }
  }

  /**
   * 采样点：一次运行状态快照里「随时间变化」的关键量。
   *
   * <p>用于 {@code /mxnet dump} 的 10 秒采样：单点快照只能说「累计多少」，采样能给出「每秒多少、
   * 峰值多高、期间有没有掉 TPS」——后者才是判断卡顿/漏显形规模的关键。
   */
  public record Sample(double tps, double mspt, int players,
      long rewritten, long blocksReplaced, long revealsSent, long rayMissing,
      long entitiesHidden, long entitiesShown, long occlusionComputed,
      long diskHits, long diskMisses, long diskPayloadRejected,
      int queueSize, int queueCapacity, int poolActive,
      int indexPositions, int revealedPositions, int sectionsResident) {
  }

  /** 取一个采样点（在全局区域线程调用；只读计数器与 TPS，不触发任何计算）。 */
  public Sample sample() {
    Snapshot s = snapshot();
    double tps;
    double mspt;
    try {
      tps = Bukkit.getTPS()[0];
    } catch (Throwable ignored) {
      tps = -1.0D;
    }
    try {
      mspt = Bukkit.getAverageTickTime();
    } catch (Throwable ignored) {
      mspt = -1.0D;
    }
    int players;
    try {
      players = Bukkit.getOnlinePlayers().size();
    } catch (Throwable ignored) {
      players = -1;
    }
    return new Sample(tps, mspt, players,
        s.rewrite().chunksRewritten(), s.rewrite().blocksReplaced(), s.proximity().revealsSent(),
        s.proximity().rayCulledMissingData(), s.throttle().entitiesHidden(),
        s.throttle().entitiesShown(), s.occlusion().computed(), s.diskCache().hits(),
        s.diskCache().misses(), s.diskCache().payloadRejected(),
        s.pool().queueSize(), s.pool().queueCapacity(), s.pool().active(),
        s.index().obfuscatedPositionCount(), s.index().revealedPositionCount(),
        s.occlusion().sectionsResident());
  }

  /**
   * 把采样序列格式化成一段报告（纯函数，可离线单测）。
   *
   * <p>计数类输出「首末差 + 每秒速率」；水位类输出「最小 / 平均 / 最大」。
   * 计数在窗口内变小（插件热重载重建了模块）时标注「计数被重置」，不给错误的负增量。
   */
  static String formatSamples(List<Sample> samples, long durationMillis, boolean reloadDuring) {
    if (samples == null || samples.size() < 2) {
      return "\n---- 运行采样 ----\n样本不足（<2），无法计算增量。\n";
    }
    double seconds = Math.max(0.001D, durationMillis / 1000.0D);
    Sample first = samples.get(0);
    Sample last = samples.get(samples.size() - 1);
    StringBuilder sb = new StringBuilder(1024);
    sb.append("\n---- 运行采样 ----\n");
    sb.append("窗口：").append(String.format(Locale.ROOT, "%.1f", seconds)).append(" 秒（")
        .append(samples.size()).append(" 个样本，间隔约 ")
        .append(String.format(Locale.ROOT, "%.0f", durationMillis / (double) (samples.size() - 1)))
        .append(" ms）\n");
    sb.append("TPS（1m）：最小 ").append(fmt(tpsMin(samples))).append(" / 平均 ")
        .append(fmt(avg(samples, Sample::tps))).append(" / 最大 ").append(fmt(tpsMax(samples)))
        .append("；平均 tick：最小 ").append(fmt(msptMin(samples))).append(" / 平均 ")
        .append(fmt(avg(samples, Sample::mspt))).append(" / 最大 ").append(fmt(msptMax(samples)))
        .append(" ms\n");
    sb.append("在线人数：最小 ").append(intMin(samples, Sample::players)).append(" / 最大 ")
        .append(intMax(samples, Sample::players)).append('\n');

    appendDelta(sb, "改写区块", first.rewritten(), last.rewritten(), seconds);
    appendDelta(sb, "替换方块", first.blocksReplaced(), last.blocksReplaced(), seconds);
    appendDelta(sb, "显形发送", first.revealsSent(), last.revealsSent(), seconds);
    appendDelta(sb, "射线剔除中缺数据", first.rayMissing(), last.rayMissing(), seconds);
    appendDelta(sb, "实体隐藏", first.entitiesHidden(), last.entitiesHidden(), seconds);
    appendDelta(sb, "实体恢复", first.entitiesShown(), last.entitiesShown(), seconds);
    appendDelta(sb, "遮挡判定", first.occlusionComputed(), last.occlusionComputed(), seconds);
    appendDelta(sb, "磁盘命中", first.diskHits(), last.diskHits(), seconds);
    appendDelta(sb, "磁盘未命中", first.diskMisses(), last.diskMisses(), seconds);
    appendDelta(sb, "磁盘载荷被拒", first.diskPayloadRejected(), last.diskPayloadRejected(), seconds);

    sb.append("线程池队列：最小 ").append(intMin(samples, Sample::queueSize)).append(" / 平均 ")
        .append(String.format(Locale.ROOT, "%.1f", avgInt(samples, Sample::queueSize)))
        .append(" / 最大 ").append(intMax(samples, Sample::queueSize))
        .append("（上限 ").append(last.queueCapacity()).append("）；活动线程：最小 ")
        .append(intMin(samples, Sample::poolActive)).append(" / 最大 ")
        .append(intMax(samples, Sample::poolActive)).append('\n');
    sb.append("伪装坐标：最小 ").append(intMin(samples, Sample::indexPositions)).append(" / 最大 ")
        .append(intMax(samples, Sample::indexPositions)).append("；已显形标记：最小 ")
        .append(intMin(samples, Sample::revealedPositions)).append(" / 最大 ")
        .append(intMax(samples, Sample::revealedPositions)).append("；位图 section：最小 ")
        .append(intMin(samples, Sample::sectionsResident)).append(" / 最大 ")
        .append(intMax(samples, Sample::sectionsResident)).append('\n');
    sb.append("期间发生过热重载：").append(reloadDuring ? "是" : "否").append('\n');
    return sb.toString();
  }

  private static void appendDelta(StringBuilder sb, String label, long first, long last,
      double seconds) {
    long delta = last - first;
    if (delta < 0) {
      sb.append(label).append("：计数在窗口内被重置（").append(first).append(" → ").append(last)
          .append("），增量不可用\n");
      return;
    }
    sb.append(label).append("：+").append(delta).append("（")
        .append(String.format(Locale.ROOT, "%.1f", delta / seconds)).append("/s）\n");
  }

  private static String fmt(double value) {
    return value < 0 ? "不可用" : String.format(Locale.ROOT, "%.2f", value);
  }

  private static double tpsMin(List<Sample> samples) {
    double min = Double.MAX_VALUE;
    for (Sample sample : samples) {
      if (sample.tps() >= 0) {
        min = Math.min(min, sample.tps());
      }
    }
    return min == Double.MAX_VALUE ? -1 : min;
  }

  private static double tpsMax(List<Sample> samples) {
    double max = -1;
    for (Sample sample : samples) {
      max = Math.max(max, sample.tps());
    }
    return max;
  }

  private static double msptMin(List<Sample> samples) {
    double min = Double.MAX_VALUE;
    for (Sample sample : samples) {
      if (sample.mspt() >= 0) {
        min = Math.min(min, sample.mspt());
      }
    }
    return min == Double.MAX_VALUE ? -1 : min;
  }

  private static double msptMax(List<Sample> samples) {
    double max = -1;
    for (Sample sample : samples) {
      max = Math.max(max, sample.mspt());
    }
    return max;
  }

  private static double avg(List<Sample> samples, java.util.function.ToDoubleFunction<Sample> getter) {
    double sum = 0;
    int count = 0;
    for (Sample sample : samples) {
      double value = getter.applyAsDouble(sample);
      if (value >= 0) {
        sum += value;
        count++;
      }
    }
    return count == 0 ? -1 : sum / count;
  }

  private static int intMin(List<Sample> samples, java.util.function.ToIntFunction<Sample> getter) {
    int min = Integer.MAX_VALUE;
    for (Sample sample : samples) {
      min = Math.min(min, getter.applyAsInt(sample));
    }
    return min == Integer.MAX_VALUE ? 0 : min;
  }

  private static int intMax(List<Sample> samples, java.util.function.ToIntFunction<Sample> getter) {
    int max = Integer.MIN_VALUE;
    for (Sample sample : samples) {
      max = Math.max(max, getter.applyAsInt(sample));
    }
    return max == Integer.MIN_VALUE ? 0 : max;
  }

  private static double avgInt(List<Sample> samples, java.util.function.ToIntFunction<Sample> getter) {
    long sum = 0;
    for (Sample sample : samples) {
      sum += getter.applyAsInt(sample);
    }
    return samples.isEmpty() ? 0 : sum / (double) samples.size();
  }

  /** 在全局区域线程冻结同一窗口的状态。异步线程只做格式化和写盘。 */
  public record DumpWindow(Snapshot state, List<Sample> samples, long durationMillis,
      String runtimeSection) {
    public DumpWindow {
      samples = samples == null ? List.of() : List.copyOf(samples);
    }

    String render(String timestamp, boolean reloadDuring, String sparkSection) {
      return formatDump(state, timestamp) + formatSamples(samples, durationMillis, reloadDuring)
          + trailingSections(sparkSection, runtimeSection);
    }
  }

  /**
   * 转储文本（采样段插在状态面板之后；Spark 段与运行环境段依次跟在采样段之后）。
   *
   * <p><b>段序是纪律</b>：状态面板（此刻的累计值）→ 运行采样（窗口内的速率/峰值）→ Spark 采样
   * （同一窗口的性能记录链接）→ 运行环境。前三段说的是同一段时间，必须挨着读；运行环境是静态背景，
   * 放最后不会把「读数」与「背景」混在一起。
   *
   * @param sparkSection   Spark 段（自带标题的一段中文）；{@code null}/空白 = 本次没有 Spark 段
   * @param runtimeSection 运行环境段，由调用方在区域线程预先采集（异步线程读 TPS/世界列表会失败）
   */
  public String dumpText(String timestamp, List<Sample> samples, long durationMillis,
      boolean reloadDuring, String sparkSection, String runtimeSection) {
    return new DumpWindow(snapshot(), samples, durationMillis, runtimeSection)
        .render(timestamp, reloadDuring, sparkSection);
  }

  /** 兼容调用（无 Spark 段）：等价于 {@code sparkSection = null}。 */
  public String dumpText(String timestamp, List<Sample> samples, long durationMillis,
      boolean reloadDuring, String runtimeSection) {
    return dumpText(timestamp, samples, durationMillis, reloadDuring, null, runtimeSection);
  }

  /**
   * 采样段之后的两段：Spark 段 + 运行环境段（纯函数，可离线单测段序与规整）。
   *
   * <p>单列成方法是为了让「段序」本身可被断言：Spark 段必须在运行环境<b>之前</b>，否则「这段时间的
   * 性能记录」会被静态背景切断，读的人要在几百行里来回找。
   */
  static String trailingSections(String sparkSection, String runtimeSection) {
    return normalizeSparkSection(sparkSection) + (runtimeSection == null ? "" : runtimeSection);
  }

  /**
   * 把 Spark 段规整成「以恰好一个换行开头、以恰好一个换行结尾」的一段。
   *
   * <p><b>为什么要规整</b>：Spark 段来自插件层的异步回调（其前后换行由实现方决定），而 dump 的其余段
   * 都以 {@code "\n---- 标题 ----\n"} 起头。两边各写一半换行必然会出现「标题贴着上一段」或段间空两行；
   * 这里统一收敛一次，拼接结果与调用方是否自带换行无关（幂等）。
   */
  static String normalizeSparkSection(String section) {
    if (section == null) {
      return "";
    }
    String body = section.strip();
    return body.isEmpty() ? "" : "\n" + body + "\n";
  }

  /**
   * Spark 段：<b>未请求</b>时的自解释文案（{@code dump local} 与「未安装 Spark」都走这里）。
   *
   * <p>不写「无数据」而写清原因：dump 的价值在于拿到文件的人能自己判断，留一段空壳等于让他回头问人。
   *
   * @param reason 中文原因（{@code null}/空白时给通用文案）
   */
  public static String sparkSectionNotRequested(String reason) {
    String detail = reason == null || reason.isBlank() ? "本次未请求 Spark 性能记录" : reason;
    return "\n---- Spark 采样 ----\n未请求：" + detail + "\n";
  }

  /** Spark 段：等待超时（本地 dump 照写，只是没有链接）。 */
  public static String sparkSectionTimeout(long waitedSeconds) {
    return "\n---- Spark 采样 ----\n超时：等待 " + Math.max(0L, waitedSeconds)
        + " 秒仍未取到结果，本次 dump 不含 Spark 链接（本地采样段完整，未上传任何内容）。\n";
  }

  /** Spark 段：请求失败（Spark 在但采样没能起来）。 */
  public static String sparkSectionFailed(String reason) {
    String detail = reason == null || reason.isBlank() ? "原因未知" : reason;
    return "\n---- Spark 采样 ----\n失败：" + detail
        + "（本地采样段完整；本次没有可分享的 Spark 链接）\n";
  }

  /**
   * 写入带采样段的转储文件，返回文件对象（目录不存在会自动创建；超出保留上限时清理最旧的转储）。
   * 运行环境段由调用方在主线程预先采集（异步线程读 Bukkit 指标会失败）。
   *
   * @param samples        采样点（至少 2 个才有增量；不足时报告里会注明）
   * @param durationMillis 采样窗口（毫秒）
   * @param reloadDuring   窗口内是否发生过热重载（计数被重置时用于解释）
   */
  public File writeDump(List<Sample> samples, long durationMillis, boolean reloadDuring,
      String runtimeSection) throws IOException {
    return writeDump(samples, durationMillis, reloadDuring, null, runtimeSection);
  }

  /**
   * 写入带「运行采样 + Spark 采样」两段的转储文件。
   *
   * <p><b>一次调用 = 一次文件</b>：调用方必须自己保证只调一次（会话层的 exactly-once 收口）。这里不做
   * 去重也不做延迟重写——转储是一次现场取证，迟到的一方再补写一份会让「哪份才是这次 dump」失去答案。
   *
   * @param sparkSection Spark 段（{@code null}/空白 = 本次没有 Spark 段）
   */
  public File writeDump(List<Sample> samples, long durationMillis, boolean reloadDuring,
      String sparkSection, String runtimeSection) throws IOException {
    return writeDump(new DumpWindow(snapshot(), samples, durationMillis, runtimeSection),
        reloadDuring, sparkSection);
  }

  public File writeDump(DumpWindow window, boolean reloadDuring, String sparkSection) throws IOException {
    String stamp = LocalDateTime.now().format(FILE_STAMP);
    File folder = plugin.getDataFolder();
    if (!folder.isDirectory() && !folder.mkdirs() && !folder.isDirectory()) {
      throw new IOException("无法创建数据目录：" + folder.getAbsolutePath());
    }
    File file = writeNewDump(folder, stamp, window.render(stamp, reloadDuring, sparkSection));
    int removed = pruneOldDumps(folder, MAX_DUMP_FILES);
    if (removed > 0) {
      // 只做一次 INFO：清理是正常行为，不需要 WARN 级别的噪音
      plugin.getLogger().info("诊断转储保留最近 " + MAX_DUMP_FILES + " 份，已清理最旧的 " + removed + " 份");
    }
    return file;
  }

  /**
   * 生成本次转储的文件对象（不写入），文件名形如 {@code dump-<stamp>.txt}。
   *
   * <p>同名已存在时追加 {@code -1}、{@code -2}… 直到不冲突：毫秒戳已基本消除同秒撞名，这里是兜底，
   * 保证任何情况下都<b>不会覆盖</b>已有转储。
   */
  /**
   * 以「独占创建」写出一份新转储：同名已存在就换下一个序号，绝不覆盖已有转储。
   *
   * <p><b>为什么不用 {@link #newDumpFile} 的「先查后写」</b>：检查与写入之间存在竞态——同一毫秒内
   * 并发两次转储（或系统时钟回拨）可能都判定「不冲突」，后写的一方把先写的那份覆盖掉。这里改用
   * {@code CREATE_NEW} 让文件系统保证独占，撞名只重试下一序号。
   */
  private static File writeNewDump(File folder, String stamp, String text) throws IOException {
    for (int suffix = 0; suffix < 1000; suffix++) {
      File file = new File(folder,
          suffix == 0 ? "dump-" + stamp + ".txt" : "dump-" + stamp + "-" + suffix + ".txt");
      try {
        Files.writeString(file.toPath(), text, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        return file;
      } catch (FileAlreadyExistsException collision) {
        // 同毫秒并发转储撞名：换下一个序号（绝不覆盖已有转储）
      }
    }
    throw new IOException("无法分配唯一的转储文件名：" + stamp);
  }

  /**
   * 只算出「本次不该冲突的文件名」，不落盘。
   *
   * <p><b>生产路径已不再使用</b>：{@code writeDump()} 改走 {@link #writeNewDump}（{@code CREATE_NEW}
   * 原子占名）。本方法保留仅供单测验证命名规则与序号回退，不要在新的写盘路径里调用它
   * （先查后写存在竞态，同毫秒并发会互相覆盖）。
   */
  static File newDumpFile(File folder, String stamp) {
    File file = new File(folder, "dump-" + stamp + ".txt");
    int suffix = 1;
    while (file.exists()) {
      file = new File(folder, "dump-" + stamp + "-" + suffix++ + ".txt");
    }
    return file;
  }

  /**
   * 把目录里的 {@code dump-*.txt} 控制在 {@code keep} 份以内，按修改时间删除最旧的。
   *
   * <p>fail-open：只处理本插件命名的转储文件（不碰其它文件），删除失败也不抛异常（最多晚一轮再清）。
   *
   * @return 实际删除的份数
   */
  static int pruneOldDumps(File folder, int keep) {
    int limit = Math.max(1, keep);
    File[] dumps = folder.listFiles(
        (dir, name) -> name.startsWith("dump-") && name.endsWith(".txt"));
    if (dumps == null || dumps.length <= limit) {
      return 0;
    }
    Arrays.sort(dumps, Comparator.comparingLong(File::lastModified).thenComparing(File::getName));
    int removed = 0;
    for (int i = 0; i < dumps.length - limit; i++) {
      if (dumps[i].delete()) {
        removed++;
      }
    }
    return removed;
  }

  /** 从插件各模块拉取一次实时快照；任何缺失模块按 0 / 未启用处理（各组空对象兜底）。 */
  public Snapshot snapshot() {
    // 反矿透侧组件集中在 AntiXrayRuntime（B1 拆分后主类不再直接持有这些字段）
    AntiXrayRuntime runtime = plugin.antiXrayRuntime();
    ProtocolLibHook hook = runtime == null ? null : runtime.protocolLibHook();
    ThrottlePipeline pipeline = plugin.bandwidthPipeline();
    ProximityStats proximityStats = runtime == null ? null : runtime.proximityStats();
    BypassRegistry bypass = runtime == null ? null : runtime.bypassRegistry();
    MikuWorkPool pool = runtime == null ? null : runtime.workPool();
    DiskCacheStore diskCache = runtime == null ? null : runtime.diskCacheStore();
    ObfuscatedChunkIndex chunkIndex = runtime == null ? null : runtime.obfuscatedChunkIndex();
    RevealedSet revealedSet = runtime == null ? null : runtime.revealedSet();
    MikuConfig config = plugin.mikuConfig();
    ThrottleStats throttleStats = pipeline == null ? null : pipeline.stats();
    OcclusionStats occlusionStats = pipeline == null ? null : pipeline.occlusionStats();

    // 各域来源未启用时直接复用空对象，快照构造里不再出现逐字段的「? null : 0」
    RewriteStats rewriteStats = hook == null ? null : hook.stats();
    Snapshot.Rewrite rewrite = rewriteStats == null ? Snapshot.Rewrite.EMPTY
        : new Snapshot.Rewrite(hook.cacheHits(), hook.cacheMisses(), hook.cacheSize(),
            hook.cacheBytes(), rewriteStats.cacheContentRejected.sum(),
            rewriteStats.chunksRewritten.sum(), rewriteStats.blocksReplaced.sum(),
            rewriteStats.chunksSkipped.sum(), rewriteStats.chunksFailed.sum(),
            rewriteStats.writeBackFailures.sum(), rewriteStats.chunksTimedOut.sum(),
            rewriteStats.chunksSkippedQueueFull.sum(),
            rewriteStats.bytesOriginal.sum(), rewriteStats.bytesOutput.sum(),
            rewriteStats.bytesSaved.sum(), rewriteStats.paletteBitsSummary(),
            rewriteStats.indexSkippedOnWriteBackFailure.sum(),
            rewriteStats.occlusionCaptureFailures.sum(),
            rewriteStats.occlusionPublishSkipped.sum(), rewriteStats.replayCells.sum(),
            rewriteStats.replaySkipped.sum(),
            rewriteStats.cacheRejectedSourceChanged.sum(),
            rewriteStats.cacheRejectedOcclusionMissing.sum(),
            rewriteStats.replayDelivered.sum(), rewriteStats.replayUnobserved.sum(),
            rewriteStats.replayEvicted.sum(), rewriteStats.replayRegionFailures.sum(),
            rewriteStats.replayCoverageLost.sum());
    Snapshot.Proximity proximity = proximityStats == null ? Snapshot.Proximity.EMPTY
        : new Snapshot.Proximity(proximityStats.revealsSent.sum(), proximityStats.revealsSkipped.sum(),
            proximityStats.unregistered.sum(), proximityStats.revealsFrustumCulled.sum(),
            proximityStats.revealsRayCulled.sum(), proximityStats.revealsRayCulledMissingData.sum(),
            proximityStats.overRevealSampled.sum(), proximityStats.overRevealWasted.sum(),
            proximityStats.viewChangeScans.sum(), proximityStats.viewChangeNanos.sum(),
            proximityStats.viewChangeMaxNanos.get(), proximityStats.viewChangeBudgetExhausted.sum(),
            proximityStats.passesSkippedNoCapacity.sum(), proximityStats.prefilterDropped.sum(),
            proximityStats.windowFarthestBlocks(), proximityStats.breakSweepSent.sum(),
            proximityStats.breakSweepBudgetExhausted.sum(), proximityStats.periodicVisited.sum(),
            proximityStats.periodicContinued.sum(), proximityStats.taskRestarts.sum(),
            proximityStats.breakSweepQueueDropped.sum(), proximityStats.miningTargetCorrections.sum(),
            proximityStats.miningLiveReveals.sum());
    Snapshot.Index index = chunkIndex == null && revealedSet == null ? Snapshot.Index.EMPTY
        : new Snapshot.Index(
            chunkIndex == null ? 0 : chunkIndex.chunkCount(),
            chunkIndex == null ? 0 : chunkIndex.positionCount(),
            revealedSet == null ? 0 : revealedSet.positionCount(),
            revealedSet == null ? 0L : revealedSet.registeredTotal(),
            chunkIndex == null ? 0L : chunkIndex.evictedByCapacity(),
            revealedSet == null ? 0L : revealedSet.droppedByCapacity(),
            chunkIndex == null ? 0L : chunkIndex.registeredChunks(),
            chunkIndex == null ? 0L : chunkIndex.invalidatedChunks());
    Snapshot.Throttle throttle = pipeline == null ? Snapshot.Throttle.EMPTY
        : new Snapshot.Throttle(throttleStats.entityPacketsCancelled.sum(),
            throttleStats.entityPacketsPassed.sum(),
            throttleStats.entityMovePackets.sum(), throttleStats.entityMoveRotPackets.sum(),
            throttleStats.entityLookPackets.sum(), throttleStats.entityMoveShapeMismatch.sum(),
            throttleStats.blockMergeBatches.sum(),
            throttleStats.blockChangesMerged.sum(), throttleStats.blockChangesPassed.sum(),
            throttleStats.blockChangesDiscarded.sum(),
            throttleStats.entitiesHidden.sum(), throttleStats.entitiesShown.sum(),
            pipeline.hiddenEntityCount(), throttleStats.recheckSubmitted.sum(),
            throttleStats.recheckHidden.sum(), throttleStats.recheckShown.sum(),
            throttleStats.frustumHidden.sum(), throttleStats.frustumShown.sum(),
            pipeline.afkPlayerCount(), throttleStats.afkEntered.sum(),
            throttleStats.afkPacketsDropped.sum(), throttleStats.viewDistanceReduced.sum(),
            throttleStats.viewDistanceRestored.sum(), throttleStats.blockMergeFlushes.sum(),
            throttleStats.blockMergeFlushNanos.sum(), pipeline.cleanupIncomplete(),
            throttleStats.motionSkips.sum(),
            // 复检通道拆分（累计）+ 账本瞬时量（由 EntityCuller#hiddenCount 在读取时刷新）
            new Snapshot.Throttle.Recheck(throttleStats.recheckFirstPassScanned.sum(),
                throttleStats.recheckFirstPassStale.sum(),
                throttleStats.recheckBatchScanned.sum(), throttleStats.recheckBatchStale.sum(),
                throttleStats.recheckSkippedNear.sum(),
                throttleStats.rotationLength, throttleStats.hiddenEntriesAlive,
                throttleStats.hiddenEntriesStale));
    Snapshot.Pool poolSnapshot = pool == null ? Snapshot.Pool.EMPTY
        : new Snapshot.Pool(pool.poolSize(), pool.activeCount(), pool.queueSize(),
            pool.queueCapacity());
    Snapshot.DiskCache diskCacheSnapshot = diskCache == null ? Snapshot.DiskCache.EMPTY
        : new Snapshot.DiskCache(diskCache.usable(), diskCache.stats().hits.sum(), diskCache.stats().misses.sum(),
            diskCache.entries(), diskCache.openRegionFiles(),
            diskCache.stats().expiredRemoved.sum(),
            diskCache.stats().configMismatchRemoved.sum(),
            // 「读到但被拒」由改写侧统计（负载解封与字节指纹比对在那里做）：此处借用同一次快照的数值
            rewriteStats == null ? 0L : rewriteStats.diskPayloadRejected.sum(),
            diskCache.stats().rejectedByCapacity.sum(), diskCache.stats().rejectedBySize.sum(),
            diskCache.stats().rejectedByBacklog.sum(),
            diskCache.stats().errors.sum(),
            // 两个子项来自改写侧（负载解封与指纹比对在 RewritePipeline 里做），与聚合值同源
            rewriteStats == null ? 0L : rewriteStats.diskPayloadRejectedSourceHash.sum(),
            rewriteStats == null ? 0L : rewriteStats.diskPayloadRejectedEnvelopeFault.sum());

    return new Snapshot(
        new Snapshot.Env(DependencyGuard.isPacketEventsPresent(),
            DependencyGuard.isProtocolLibPresent(), PlatformSupport.isFolia(),
            runtime != null && runtime.antiXrayActive(), bypass == null ? 0 : bypass.size(),
            Bukkit.getName() + " " + Bukkit.getMinecraftVersion(),
            System.getProperty("java.version", "未知"),
            pluginVersion(plugin)),
        rewrite,
        proximity,
        index,
        occlusionSnapshot(pipeline, occlusionStats, runtime),
        throttle,
        poolSnapshot,
        diskCacheSnapshot,
        chunkAccessorSnapshot(runtime),
        config == null ? null : config.antiXray(),
        extrasSnapshot(throttleStats, occlusionStats, proximityStats),
        traceSnapshot(pipeline),
        config == null ? null : config.bandwidth());
  }

  /**
   * 组装附加诊断域（丢弃/缺数据的来源拆分 + 视野增量 p99）。
   *
   * <p>各计数为 {@code null} 时按 0 处理：字段缺失只影响「拆分」这一层，不能让整份 dump 抛异常。
   */
  /**
   * 组装取证域：最近若干条块更新处置（最新在前，上限 32 条）。
   *
   * <p>只做渲染，不做判定：合并器未接线（缺 ProtocolLib / 配置关闭）时返回空环，dump 里写
   * 「未采集」而不是伪造记录——一份看着有内容、其实是空壳的取证段比没有更误导。
   */
  private static Snapshot.Trace traceSnapshot(ThrottlePipeline pipeline) {
    BlockUpdateTrace trace = pipeline == null ? null : pipeline.blockUpdateTrace();
    if (trace == null) {
      return Snapshot.Trace.EMPTY;
    }
    List<BlockUpdateTrace.Entry> entries = trace.snapshot();
    if (entries.isEmpty()) {
      return Snapshot.Trace.EMPTY;
    }
    List<String> lines = new ArrayList<>(entries.size());
    for (BlockUpdateTrace.Entry entry : entries) {
      lines.add(entry.line());
    }
    return new Snapshot.Trace(lines);
  }

  private static Snapshot.Extras extrasSnapshot(ThrottleStats throttle, OcclusionStats occlusion,
      ProximityStats proximity) {
    double p99 = proximity == null ? Double.NaN
        : ProximityStats.percentileMillis(proximity.viewChangeBucketSnapshot(), 0.99D);
    return new Snapshot.Extras(
        throttle == null ? 0L : throttle.discardedByDimensionEvent.sum(),
        throttle == null ? 0L : throttle.discardedByPositionSnapshot.sum(),
        throttle == null ? 0L : throttle.discardedByBlacklist.sum(),
        throttle == null ? 0L : throttle.discardedByFlushSnapshot.sum(),
        occlusion == null ? 0L : occlusion.unknownSectionNoStore.sum(),
        occlusion == null ? 0L : occlusion.unknownSectionNoEntry.sum(),
        p99,
        throttle == null ? 0L : throttle.discardRedeemed.sum(),
        throttle == null ? 0L : throttle.mergeVerifyFailed.sum(),
        throttle == null ? 0L : throttle.sendFailed.sum(),
        throttle == null ? 0L : throttle.snapshotResync.sum(),
        throttle == null ? 0L : throttle.worldUnknown.sum(),
        throttle == null ? 0L : throttle.worldConflict.sum(),
        throttle == null ? 0L : throttle.flushUnknown.sum(),
        throttle == null ? 0L : throttle.pendingOldSession.sum(),
        throttle == null ? 0L : throttle.indexRepaired.sum());
  }

  /**
   * 组装区块取数域快照：反矿透未生效时直接复用零值组。
   *
   * <p>取真实字段定位状态（{@link ChunkPacketAccessor#accessorState()}）：字段级取数失败会静默
   * fail-open（放行原包、矿物真实下发），这一状态是「计数正常却仍能透视」的决定性判据，必须如实回显。
   * 反矿透未生效时即便启动期解析过也不代表当前在用，故按「未解析」兜底。
   */
  private static Snapshot.ChunkAccessor chunkAccessorSnapshot(AntiXrayRuntime runtime) {
    if (runtime == null || !runtime.antiXrayActive()) {
      return Snapshot.ChunkAccessor.EMPTY;
    }
    return new Snapshot.ChunkAccessor(ChunkPacketAccessor.accessorState().label());
  }

  /**
   * 组装遮挡判定域快照。
   *
   * <p>{@code active} 取自「引擎已起 + 数据源可用」这一真实接线状态：引擎属于带宽管线，管线未建成时
   * 必然为 false（此时射线遮挡判定整体跳过、仅做视锥剔除），回显如实反映。
   *
   * <p><b>但计数与位图驻留量不能跟着回落 0</b>：{@code OcclusionStats} 与位图表由反矿透侧持有
   * （插件级唯一实例、跨热重载复用），{@code OcclusionPatchListener} 随反矿透装配，带宽管线装配失败时
   * 它仍在持续写入。旧实现「pipeline == null 即整组 EMPTY」会把「位图补丁正常工作」显示成
   * 「未接线、补丁 0 格」，恰好在排查带宽装配失败时给出相反结论，故计数改从反矿透侧兜底取。
   */
  private static Snapshot.Occlusion occlusionSnapshot(ThrottlePipeline pipeline,
      OcclusionStats pipelineStats, AntiXrayRuntime runtime) {
    OcclusionStats stats = pipelineStats;
    if (stats == null && runtime != null) {
      stats = runtime.occlusionStats();
    }
    boolean active = pipeline != null && pipeline.asyncOcclusionActive();
    int sectionsResident = pipeline != null
        ? pipeline.occlusionSectionsResident()
        : (runtime == null ? 0 : runtime.occlusionSectionsResident());
    int queueDepth = pipeline == null ? 0 : pipeline.occlusionQueueDepth();
    if (stats == null) {
      return new Snapshot.Occlusion(active, sectionsResident, queueDepth,
          0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
    }
    return new Snapshot.Occlusion(active, sectionsResident, queueDepth, stats.submitted.sum(),
        stats.computed.sum(), stats.timeoutDiscarded.sum(), stats.rejectedQueueFull.sum(),
        stats.computeFailures.sum(), stats.unknownSection.sum(), stats.nanosTotal.sum(),
        stats.patched.sum(), stats.patchFailures.sum(), stats.stateIdFallbacks.sum());
  }

  /**
   * 状态面板格式化。
   *
   * <p><b>并非严格纯函数</b>：文本里有三处读进程级静态状态——①「世界黑名单」一行读活动名单
   * （{@link WorldBlacklistConfig#current()}），同一份 {@link Snapshot} 在名单发布前后会格式化出不同结果；
   * ②「带宽开关」一行经 {@code ThrottlePipeline.plan()} 读平台判定（{@link PlatformSupport#isFolia()}）；
   * ③「带宽开关」的接线结论读快照的 {@code Env} / {@code Occlusion}（不再二次探测 Bukkit），
   * 但平台判定与「各模块 start 是否成功」仍不在快照里——要让本方法真正纯，需把这些也放进
   * {@code Snapshot}。
   */
  public static List<String> formatStatus(Snapshot s) {
    List<String> lines = new ArrayList<>();
    lines.add("==== MikuXrayNet 运行状态"
        + (s.env().pluginVersion().isEmpty() ? "" : "（v" + s.env().pluginVersion() + "）") + " ====");
    lines.add("依赖：PacketEvents " + (s.env().packetEventsReady() ? "就绪" : "缺失")
        + "｜ProtocolLib " + (s.env().protocolLibReady() ? "就绪" : "缺失")
        + "｜平台 " + (s.env().folia() ? "Folia" : "Paper/Spigot"));
    lines.add("反矿透：" + (s.env().antiXrayActive() ? "已生效" : "未生效")
        + "｜直通玩家 " + s.env().bypassPlayers() + " 名"
        // 区块取数字段定位状态必须可见：字段级取数失败会静默 fail-open（放行原包、矿物真实下发），
        // 只凭「改写计数正常」无法区分「算了但没生效」，此行给出决定性判据（见 Snapshot.ChunkAccessor）。
        + "｜区块取数=" + s.chunkAccessor().state());
    lines.add("世界黑名单：" + worldBlacklistSummary());
    // 「命中」是「键命中且未过期」，与「有效命中」分列：内容指纹已变的那些其实等于未命中（必须重新改写）。
    // 另给出「磁盘查询」= 内存未命中 + 内容不符 —— 它与磁盘缓存一行的分母（命中 + 未命中）必然相等，
    // 两行互相对账即可发现「某类查询没有计数」这类统计缺口。
    // 「内容已变」是两类成因的合计：内容真的变了（正常失效，重写覆盖即可）与缺遮挡位图
    // （建表回归：该区块会一直按「缺数据 = 遮挡」藏住矿，玩家挖到的矿始终是假方块）。
    String contentRejectedSplit = splitInner(s.rewrite().cacheContentRejected(),
        new long[] {s.rewrite().cacheRejectedSourceChanged(),
            s.rewrite().cacheRejectedOcclusionMissing()},
        "源字节已变", "缺位图");
    lines.add("改写缓存：命中 " + s.rewrite().cacheHits()
        + "（有效 " + s.rewrite().effectiveCacheHits() + "，内容已变 "
        + s.rewrite().cacheContentRejected()
        + (contentRejectedSplit.isEmpty() ? "" : "：" + contentRejectedSplit) + "）"
        + "，未命中 " + s.rewrite().cacheMisses()
        + "，命中率 " + hitRate(s.rewrite().cacheHits(), s.rewrite().cacheMisses())
        // 有效命中率的分母仍是「全部查询次数」= 有效命中 + 未命中 + 内容已变（三者互斥、恰好划分全体员工），
        // 只把分子里的作废命中剔除；等价于 hitRate(有效, hits + misses − 有效)。
        + "，有效命中率 " + hitRate(s.rewrite().effectiveCacheHits(),
            s.rewrite().cacheMisses() + s.rewrite().cacheContentRejected())
        + "，条目 " + s.rewrite().cacheEntries()
        // 字节预算是「条目数」之外的第二个上限：不显示占用时，管理员只能看到条目数远没到顶、
        // 却已经在按字节淘汰（缓存命中率莫名下降），这条给出决定性的对照值。
        + "，字节 " + bytesHuman(s.rewrite().cacheBytes())
        // 上限是**启动期固化**的（RewriteCache 只在 startAntiXray 里构造一次），reload 改
        // cache.maximum-mb 只改配置不改这里；标注「重启生效」避免管理员被实时配置值误导。
        + (s.antiXray() == null ? ""
            : " / 上限 " + bytesHuman(s.antiXray().cacheMaximumBytes()) + "（重启生效）")
        + "，磁盘查询 " + (s.rewrite().cacheMisses() + s.rewrite().cacheContentRejected()));
    lines.add("区块改写：改写 " + s.rewrite().chunksRewritten() + "，替换方块 " + s.rewrite().blocksReplaced()
        // 「写回失败」后面跟的括号是它的子集：写回未生效时，旧的伪装索引会被整条作废（否则会一直
        // 为「客户端根本没收到伪装」的坐标发冗余显形包）。两者口径不同，必须写清归属关系。
        + "，写回失败 " + s.rewrite().writeBackFailures()
        + "（其中作废旧索引 " + s.rewrite().indexSkippedOnWriteBackFailure() + "）");
    // 遮挡建表的两条静默路径必须可见：① 建表失败 → 该区块没有位图，显形侧按「缺数据 = 遮挡」
    // 永久藏住玩家眼前的矿，且失败结果不进缓存（每次重发重算）；② 发布时跳过 → 说明这期间有方块
    // 补丁落库、必须保留活位图（正确性要求，但偏高说明建表窗口内变更很频繁）。
    lines.add("遮挡建表：失败 " + s.rewrite().occlusionCaptureFailures()
        + " 次（该区块无位图：矿可能一直显示假方块，且每次重发都要重算）"
        + "，发布跳过 " + s.rewrite().occlusionPublishSkipped()
        + " 段（期间有方块补丁，保留活位图）");
    // 最终缺口与「触发过兜底」分开：后者可能随后刷新成功，不能继续算作未完成。
    String replaySkippedSplit = splitInner(s.rewrite().replaySkipped(),
        new long[] {s.rewrite().replayUnobserved(), s.rewrite().replayCoverageLost()},
        "观测缺失", "覆盖丢失");
    String replayNote = s.rewrite().replayDelivered() <= 0L && replaySkippedSplit.isEmpty() ? ""
        : "（写出确认 " + s.rewrite().replayDelivered() + " 次"
            + (replaySkippedSplit.isEmpty() ? "" : "；" + replaySkippedSplit)
            + "；异常兜底：淘汰 " + s.rewrite().replayEvicted()
            + " / 区域 " + s.rewrite().replayRegionFailures() + "）";
    lines.add("在途更新：区块写出后定向补发 " + s.rewrite().replayCells()
        + " 格，最终覆盖缺口 " + s.rewrite().replaySkipped() + " 次" + replayNote);
    // 「未改写」按原始计数器分列，并写明各自的归属关系：chunksSkipped 是「已处理但原包放行」的<b>总量</b>，
    // chunksFailed 是它的子集；而「队列满」与「超时放行」都在各自的提前返回分支里计数、并不计入
    // chunksSkipped。任何用减法（如 跳过 − 异常）去推算「本来就无需改写」的写法都会漏掉这两条路径，
    // 因此这里只给原值、不做推算。
    lines.add("未改写：跳过 " + s.rewrite().chunksSkipped()
        + "（已处理但原包放行，无目标方块 / 无改动 / 异常均计入）"
        + "，其中异常 " + s.rewrite().chunksFailed()
        // 「因队列满整块未伪装」意味着该区块的矿物以真实状态下发（对透视端可见），是本模块唯一的
        // 功能性静默失效，必须与「跳过」分开看；它不在「跳过」内，故单列并注明。
        + "，队列满未伪装 " + s.rewrite().chunksSkippedQueueFull() + "（不计入「跳过」，该区块完全未伪装）"
        + "，超时放行 " + s.rewrite().chunksTimedOut() + "（不计入「跳过」，原包按时限放行）");
    // 字节口径（P0-1）：只统计真正改写的区块（未改动/失败放行的原样字节不采样，避免稀释比例）。
    // 节省比例 = 节省字节 / 原始字节；开启 palette.width-budget 后这一行应体现「封顶+裁剪」的收益。
    lines.add(bytesLine(s.rewrite()));
    lines.add(footprintLine(s));
    // 注意「坐标跳过」与「整块跳过」是两件事：前者是候选坐标因区块未加载 / 发包失败被跳过，
    // 后者是「整块都已显形」的区块被整体略过（只出现在一次性「首次显形诊断」日志里）。
    // 只写「跳过」会被误读成「整块跳过为 0 → 整块跳过没生效」，故此处写明「坐标跳过」。
    lines.add("邻近显形：发送 " + s.proximity().revealsSent() + "，坐标跳过 " + s.proximity().revealsSkipped()
        + "，变更注销 " + s.proximity().revealsUnregistered() + "，视锥剔除 " + s.proximity().frustumCulled()
        // 射线剔除后的括号是它的子集口径：位图判定「缺数据 = 遮挡」，只有这里偏高才说明是「没建过表 /
        // 位图被降级」在憋住显形；≈0 则剔除确实来自真实遮挡（否则「射线剔除很大」无法区分成因）。
        + "，射线剔除 " + s.proximity().rayCulled() + "（其中缺数据 "
        + s.proximity().rayCulledMissingData() + "）"
        + "，过度显形（抽样） " + s.proximity().overRevealWasted() + " / 抽样 "
        + s.proximity().overRevealSampled()
        // 视野增量巡检：次数 + 平均/最大耗时 + 预算耗尽次数。三者合起来判断「是否被高频触发、预算是否偏小」。
        + "｜视野增量 扫描 " + s.proximity().viewChangeScans()
        + "，平均 " + averageFlushMillis(s.proximity().viewChangeScans(),
            s.proximity().viewChangeNanos())
        // 最大值的口径必须写明：它是墙钟，天然被 GC / 调度抖动污染（实机 dump 里 63.7 ms vs 预算 0.3 ms），
        // 判断「预算是否配小、算法是否超支」只能看 p99；两者并列显示，避免用最大值下错结论。
        + " ms，p99 " + p99Text(s.extras().viewChangeP99Millis())
        + "，最大 " + formatMillis(s.proximity().viewChangeMaxNanos()) + " ms（墙钟，含 GC 抖动）"
        + "，预算耗尽 " + s.proximity().viewChangeBudgetExhausted() + " 次"
        // 工作池无容量时周期巡检会整轮跳过（显形完全不发生）；必须可见，否则「什么都不还原」无法归因。
        + "｜整轮跳过（工作池满） " + s.proximity().passesSkippedNoCapacity()
        + "｜周期巡检 访问 " + s.proximity().periodicVisited() + " 格，续扫 "
        + s.proximity().periodicContinued() + " 轮，预筛排除 " + s.proximity().prefilterDropped()
        + "，历史最远入选候选 " + s.proximity().windowFarthestBlocks() + " 格（非覆盖率）"
        + "｜Folia 任务换新 " + s.proximity().taskRestarts() + " 次"
        + "｜破坏邻域 发送 " + s.proximity().breakSweepSent() + " 格，顺延 "
        + s.proximity().breakSweepBudgetExhausted() + " 次，淘汰破坏点 "
        + s.proximity().breakSweepQueueDropped() + " 个"
        + "｜挖掘目标纠正 " + s.proximity().miningTargetCorrections() + " 次，破口预显 "
        + s.proximity().miningLiveReveals() + " 格");
    // 口径说明：这里刻意分列「实时坐标数」与「累计登记数」——前者随登出 / 过期 / 区块失效归零，
    // 后者只增不减。若只显示实时值，玩家中途重登或走远后被清理时会看到「发送 N 但已显形 0」，
    // 极易被误读成「显形路径没有登记」（实际登记在发包成功后必然发生）。
    // 伪装索引的口径必须与「累计登记 / 卸载清理」一起显示：它只随区块卸载清理（不再按时间过期），
    // 玩家走开后会归零。若只显示实时值，「改写 N 但伪装区块 0」会被误读成「索引没记上、反矿透失效」。
    // 累计登记按「不同区块」去重（同一区块反复改写只计一次），因此三个数可对账：
    //   累计登记 − 卸载清理 − 安全阀淘汰 = 当前驻留（正常运营下安全阀为 0）。
    lines.add("显形索引：伪装区块 " + s.index().obfuscatedChunkCount() + "（当前驻留；累计登记 "
        + s.index().obfuscatedRegisteredTotal() + "，卸载清理 " + s.index().obfuscatedInvalidatedTotal()
        + "，坐标 " + s.index().obfuscatedPositionCount()
        + "）｜已显形 坐标 " + s.index().revealedPositionCount() + "（当前在线）｜累计登记 "
        + s.index().revealedRegisteredTotal()
        + "｜安全阀触发 " + s.index().indexEvictedByCapacity() + "/" + s.index().revealedDroppedByCapacity()
        + "（正常运营下应为 0，触发即说明有 bug）");
    // 「过期清理 / 配置指纹清理 / 负载被拒 / 写入被拒 / 异常」是「命中率为什么异常」的自证口径：
    // 过期清理 > 0 说明文件的 expire-seconds 比两次启动的间隔还短（条目全死）；
    // 配置指纹清理 > 0 说明条目是旧配置改写的（升级 / 改过会影响改写结果的配置后必然出现一大批，
    //   属正常的「缓存整体重建」）——没这一项时，管理员只看到命中率骤降而「过期清理 0」，无从归因；
    // 负载被拒 > 0 说明读到的负载与本次要改写的字节不符（内容真变了或信封损坏），
    // 写入被拒 > 0 说明容量/单文件上限在拦（新区块没进缓存），异常 > 0 见日志。
    // 「命中」写的是「读到条目」，与「有效命中」分列：被负载被拒掉的那些其实等于未命中（会回退重写），
    // 只报命中率会把「读到但全废」的磁盘缓存显示成 1.5% 而非 0%，从而被误判为「缓存基本正常」。
    // 「无数据」与「未启用」必须分开：前者是空缓存（首次启动、或刚被配置指纹整体清理），
    // 后者是管理员关掉了 disk-cache.enabled——旧文案把两者混成一个词，排查命中率时无法区分
    // 「功能正常但还没积累」与「功能压根没开」。
    String diskRejectSplit = splitInner(s.diskCache().payloadRejected(),
        new long[] {s.diskCache().payloadRejectedSourceHash(),
            s.diskCache().payloadRejectedEnvelopeFault()},
        "源指纹不一致", "信封/数据故障");
    lines.add("磁盘缓存：" + diskCacheState(s)
        + "｜命中 " + s.diskCache().hits() + "（有效 " + s.diskCache().effectiveHits() + "）"
        + "，未命中 " + s.diskCache().misses()
        + "，命中率 " + hitRate(s.diskCache().hits(), s.diskCache().misses())
        // 分母仍是全部查询次数（= 有效命中 + 未命中 + 负载被拒），只把分子里的作废命中剔除。
        + "，有效命中率 " + hitRate(s.diskCache().effectiveHits(),
            s.diskCache().misses() + s.diskCache().payloadRejected())
        + "，条目约 " + s.diskCache().entries() + "，打开区域文件 " + s.diskCache().openFiles()
        + "｜过期清理 " + s.diskCache().expiredRemoved()
        + "，配置指纹不符清理 " + s.diskCache().configMismatchRemoved()
        // 「负载被拒」拆两类：源指纹不一致是区块内容真变了（正常失效、照常重写覆盖），
        // 信封/数据故障说明负载损坏或容器格式与代码不一致——两者处置完全不同，合计看不出来。
        + "，负载被拒 " + s.diskCache().payloadRejected()
        + (diskRejectSplit.isEmpty() ? "" : "（" + diskRejectSplit + "）")
        + "，写入被拒 " + (s.diskCache().rejectedByCapacity() + s.diskCache().rejectedBySize())
        // 积压被拒单列：它不代表配置上限在拦，而是磁盘线程跟不上（压缩/落盘成瓶颈），
        // 处理方式与调容量上限完全不同，因此不与「写入被拒」合并。
        + "，积压被拒 " + s.diskCache().rejectedByBacklog()
        // 该计数混合了「读超时按未命中降级」（属于设计内的 fail-open，不代表故障）与真实读写异常，
        // 只看数字会把正常的超时降级当成故障，故在文案里写明口径。
        + "，异常 " + s.diskCache().errors() + "（含读超时降级与真实异常）");
    List<String> diskHints = s.antiXray() == null || !s.diskCache().running() || !s.antiXray().diskCache().enabled() ? List.of()
        : diskWatermarkHints(s.diskCache().openFiles(), s.antiXray().diskCache().maxOpenFiles(),
            s.antiXray().diskCache().maxEntries(), s.antiXray().diskCache().maxRegionFiles());
    if (!diskHints.isEmpty()) {
      lines.add("磁盘缓存提示：" + String.join("；", diskHints));
    }
    lines.add("带宽：零位移取消 " + s.throttle().entityPacketsCancelled()
        // 括号内先给「放行」总数（与旧口径兼容），再给到达口径三分 + 字段形态口径：
        // 「取消 0」必须能区分「没有纯位移包」「位移从不为 0」「包没到达」「字段布局变了」四种成因，
        // 否则该功能看起来永远无效而无法定位（见 ThrottleStats 说明）。
        + "（放行 " + s.throttle().entityPacketsPassed()
        + "；到达 纯位移 " + s.throttle().entityMovePackets()
        + "／位移+朝向 " + s.throttle().entityMoveRotPackets()
        + "／朝向 " + s.throttle().entityLookPackets()
        + "，字段形态不符 " + s.throttle().entityMoveShapeMismatch() + "），合并批次 "
        + s.throttle().blockMergeBatches()
        // 「个原包」而非「条」：blockChangesMerged 计的是被合并掉的<b>原始封包数</b>（add(held.size())），
        // 与「合并后发出的包数」（= 合并批次）不是一回事，写「条」极易被读成合并结果的条数。
        + "（合并 " + s.throttle().blockChangesMerged() + " 个原包，放行 "
        + s.throttle().blockChangesPassed()
        // 丢弃单列：切维 / 进黑名单世界时整批原包被刻意丢弃（既不合并也不放行，客户端暂时收不到
        // 那几次变更）。不计数就等于「这些包从未存在」，排查「切维后方块不更新」时没有依据。
        + "，丢弃（切维/黑名单）" + s.throttle().blockChangesDiscarded()
        // 「冲刷前比对」含两个取点（封存判定 + 送出前 stillSameWorld 复核），同一批只命中其中一个，
        // 因此它是原包口径的和，与处置环的记录条数不是一一对应：封存判定命中时即使丢弃 0 个也会留痕
        // （环里可能出现「丢弃 0 个原包」的行），环容量固定 32、只留最近若干条并与 MERGE/PASS/VERIFY_FAIL
        // 混排，所以条数与计数在任何情况下都不能对账。
        // 四源拆分：只有一个总数时无法区分「玩家真的切了世界」与「守卫误判」——后者会让客户端停在
        // 旧方块上直到区块重发。正常态「切维事件」应占绝对多数；若「快照比对 / 冲刷前比对」占比高即为缺陷
        + "（切维事件 " + s.extras().discardedByDimensionEvent()
        + " / 快照比对 " + s.extras().discardedByPositionSnapshot()
        + " / 黑名单 " + s.extras().discardedByBlacklist()
        + " / 冲刷前比对 " + s.extras().discardedByFlushSnapshot() + "）"
        // 取消即欠账的两条兜底：本应丢弃但世界没变 → 改为补发；合并包坐标内容对不上 → 退回逐条补发。
        // 两者正常运营恒为 0；持续非 0 说明丢弃判定或协议字段布局出了问题。
        + "｜同世界补发 " + s.extras().discardRedeemed()
        + "，合批校验失败 " + s.extras().mergeVerifyFailed()
        // 最后一道防线：逐条补发仍失败的条数。它与「合批校验失败」不同——后者已被逐条补发救回，
        // 而这个数字代表客户端<b>确实</b>缺了这些方块更新，非 0 必须查协议字段与连接状态。
        + "，单条补发失败 " + s.extras().sendFailed()
        // 快照与索引矛盾：不丢更新（照常交付），但说明位置刷新任务已停——冻结快照会让近身判定
        // 把所有变更判成「远」，是「假方块挖不掉」的直接成因。正常运营恒为 0。
        // 该计数的旧名「快照重同步」已不适用：它只在冲刷判定为「两源冲突」时自增一次（批次，
        // 按不丢交付并保留快照），并不重置快照；名字保留是为了不打断既有日志口径。
        + "，快照重同步 " + s.extras().snapshotResync() + "（冲刷两源冲突，按不丢交付；非重置快照）"
        // 单线程冲刷的「次数 + 累计耗时」：极端配置下的延迟瓶颈靠它观测（累计/次数 = 平均一次的成本）
        + "；单线程冲刷 " + s.throttle().blockMergeFlushes() + " 次（累计 "
        + formatMillis(s.throttle().blockMergeFlushNanos()) + " ms，平均 "
        + averageFlushMillis(s.throttle().blockMergeFlushes(), s.throttle().blockMergeFlushNanos())
        + " ms/次）"
        + "，实体隐藏 " + s.throttle().entitiesHidden() + "/恢复 " + s.throttle().entitiesShown()
        + "（当前隐藏中 " + s.throttle().entitiesHiddenNow()
        + "；两者之差 = 死亡/卸载被服务端自然回收 + 仍在隐藏）");
    // 世界归属的故障量纲不同：入口未知/冲突是「原包」，冲刷未知是「批次」，弃旧连接是「原包」，
    // 索引纠偏是「次数」。合成一个总数会让「到底有没有丢更新」失去判据，故各带单位分列。
    lines.add("带宽：世界判定 入口未知 " + s.extras().worldUnknown() + " 原包 / 两源冲突 "
        + s.extras().worldConflict() + " 原包（均即时放行）"
        + "｜冲刷未知 " + s.extras().flushUnknown() + " 批次（证据不足，按不丢交付）"
        + "｜弃旧连接原包 " + s.extras().pendingOldSession() + "（同计入合并）"
        + "｜索引纠偏 " + s.extras().indexRepaired() + " 次（正常恒 0）");
    // 「复检」单列：累计隐藏混合了「入场即被遮挡」与「周期复检发现新遮挡」两条来源，
    // 只看总数无法判断「先可见、之后才被挡住」的实体是否真被收敛到隐藏（本次缺陷的观测口径）。
    lines.add("带宽：实体复检 " + s.throttle().recheckSubmitted()
        + "（复检致隐藏 " + s.throttle().recheckHidden() + "，复检致恢复 " + s.throttle().recheckShown()
        + "，静止跳过 " + s.throttle().motionSkips()
        // 视锥剔除单列：它的失效模式是「转头后实体迟一步出现」，与射线剔除（该看见的被藏）完全不同，
        // 分列后管理员据此判断该不该调大 frustum.min-distance 或关掉该子项。
        + "）｜视锥剔除 隐藏 " + s.throttle().frustumHidden() + "/恢复 " + s.throttle().frustumShown());
    // 复检的<b>通道拆分</b>：合计值区分不了「轮转在推进真实实体」与「通道①在全量扫描已卸载实体的死条目」，
    // 而两者的处置方向相反。「扫描 = 保留 + 摘除失效」恒成立，可直接对账；「近距跳过」是通道② 不再重复
    // 做通道① 同拍已做完的近距恢复（它只会让 recheckSubmitted 变小，不改变任何可见性结论）。
    Snapshot.Throttle.Recheck recheck = s.throttle().recheck();
    lines.add("带宽：复检分通道 通道① 扫描 " + recheck.firstPassScanned()
        + "（保留 " + recheck.firstPassAlive() + "，摘除失效 " + recheck.firstPassStale() + "）"
        + "｜通道② 批量 " + recheck.batchScanned()
        + "（摘除失效 " + recheck.batchStale() + "）"
        + "｜近距跳过 " + recheck.nearSkipped());
    // 账本的瞬时量：只看「当前隐藏中」一个总数时，修复前那些「实体早已卸载、条目还留着」的死条目无法与
    // 「此刻真的被隐藏着」区分。存活应约等于真实隐藏量，已失效正常态应趋近 0；轮转长度是「每周期配额被
    // 死条目占掉多少」的直接读数（它只增不减时，真实实体的再评估周期会被越拖越长）。
    lines.add("带宽：隐藏账本 存活 " + recheck.hiddenAlive() + "，已失效 " + recheck.hiddenStale()
        + "（读取时判定；末影龙部件跨区域判不出，计入存活）｜轮转长度 " + recheck.rotationLength());
    // 遮挡判定单列：它取代了实体线程上的原生命中射线，其「是否接线 / 位图覆盖 / 是否积压」必须独立
    // 观测；「缺遮挡数据」持续偏高说明区块没被建表（射线一律放行）。
    lines.add("遮挡判定：" + (s.occlusion().active() ? "已接线" : "未接线（仅做视锥剔除）")
        + "｜位图 section " + s.occlusion().sectionsResident()
        + "，队列 " + s.occlusion().queueDepth()
        + "｜判定 提交 " + s.occlusion().submitted() + "，完成 " + s.occlusion().computed()
        + "，超时丢弃 " + s.occlusion().timeoutDiscarded()
        + "，队列满拒收 " + s.occlusion().rejectedQueueFull()
        // 判定异常单列：单条判定抛异常被就地吞掉（不改变显示状态，方向安全），但持续非 0 说明射线链路
        // 收到越界/畸形坐标等异常输入，会导致部分判定静默丢失——必须可见才能定位。
        + "，判定异常 " + s.occlusion().computeFailures()
        + "，缺遮挡数据 " + s.occlusion().unknownSection() + " 次"
        // 两类来源：世界级（整张表为空：世界刚加载 / 已卸载）与段级（该段没建表或被补丁跳过）。
        // 前者应随运行时间趋零，后者会稳定存在——只给总数时无法判断「该等」还是「该查」。
        // 括号刻意放在「次」之后：既有的「缺遮挡数据 N 次」口径必须保持连续（面板对账脚本与用例都靠它）
        + "（世界无表 " + s.extras().unknownSectionNoStore()
        + " / 段无条目 " + s.extras().unknownSectionNoEntry() + "）"
        + "，方块补丁 " + s.occlusion().patched() + " 格（失败 " + s.occlusion().patchFailures()
        // 补丁的「状态id回落」单列：>0 说明补丁暂时拿不到逐状态 id、退回了 Material 级近似，此时
        // 补丁与位图可能对「同方块不同状态」结论不同——必须可见，否则该残余差异无从察觉。
        + " 格，状态id回落 " + s.occlusion().stateIdFallbacks()
        + " 格）"
        + "，射线耗时 " + formatMillis(s.occlusion().nanosTotal()) + " ms");
    lines.add("带宽：AFK 玩家 " + s.throttle().afkPlayers() + "（累计进入 " + s.throttle().afkEntered()
        + "），AFK 丢包 " + s.throttle().afkPacketsDropped() + "，降视距 " + s.throttle().viewDistanceReduced()
        + "/还原 " + s.throttle().viewDistanceRestored());
    lines.add(bandwidthSwitches(s.bandwidth(), s.env().protocolLibReady(),
        s.env().antiXrayActive(), s.occlusion().active()));
    if (s.throttle().cleanupIncomplete()) {
      // 停用期有子模块清理失败：监听器/任务可能仍挂在旧实例上（停用后计数还会涨、重新启用后
      // 同一封包被处理两遍）。这类「静默残留」平时完全看不出来，必须显式点名。
      lines.add("带宽：上次停用有子模块清理失败（可能有监听器/任务残留，建议重启服务端）");
    }
    lines.add("线程池：线程 " + s.pool().threads() + "，活动 " + s.pool().active()
        + "，队列 " + s.pool().queueSize() + "/" + s.pool().queueCapacity());
    return lines;
  }

  /**
   * 插件版本号（纯读取，绝不抛异常）：状态面板第一行回显，供「同一份日志到底是哪个构建」对照。
   * 读取失败时返回空串（面板不显示版本，绝不因此报错）。本项目只支持 Paper 系，与主类同口径。
   */
  private static String pluginVersion(MikuXrayNet plugin) {
    if (plugin == null) {
      return "";
    }
    try {
      return plugin.getPluginMeta().getVersion();
    } catch (Throwable ignored) {
      return "";
    }
  }

  /**
   * 世界黑名单回显（中文；status 与 dump 共用）。空列表明确写「未配置」。
   *
   * <p><b>注意不是纯函数</b>：读的是进程级活动名单（{@link WorldBlacklistConfig#current()}），
   * 同一份 {@link Snapshot} 在名单发布前后会格式化成不同文本。
   */
  private static String worldBlacklistSummary() {
    WorldBlacklistConfig current = WorldBlacklistConfig.current();
    if (current == null) {
      return "配置未加载";
    }
    if (current.isEmpty()) {
      return "未配置（所有世界都启用反矿透与带宽优化）";
    }
    return current.patterns().size() + " 项：" + String.join(", ", current.patterns())
        + "（名单内世界同时不使用反矿透与带宽优化）";
  }

  /**
   * 字节口径行（P0-1）：「区块字节：原始 X → 输出 Y（省 Z 字节 / P.P%）」。
   * 无采样（尚无改写区块）与零/负节省（升位或扩容）都有明确的中文表述，避免被误读成统计失效。
   */
  /**
   * 人类可读的字节数（诊断用，只求量级可比）：{@code B / KB / MB / GB}，一位到两位小数。
   *
   * <p>固定 {@link Locale#ROOT}：状态面板会被写进日志与转储，不能因服务器的默认区域设置
   * 出现「1234,5 KB」这类小数点随 Locale 变化的输出（与本类其它格式化同一纪律）。
   */
  private static String bytesHuman(long bytes) {
    if (bytes < 1024L) {
      return bytes + " B";
    }
    double kilobytes = bytes / 1024.0D;
    if (kilobytes < 1024.0D) {
      return String.format(Locale.ROOT, "%.1f KB", kilobytes);
    }
    double megabytes = kilobytes / 1024.0D;
    if (megabytes < 1024.0D) {
      return String.format(Locale.ROOT, "%.1f MB", megabytes);
    }
    return String.format(Locale.ROOT, "%.2f GB", megabytes / 1024.0D);
  }

  private static String bytesLine(Snapshot.Rewrite rewrite) {
    if (rewrite.bytesOriginal() <= 0L) {
      return "区块字节：无采样（尚无改写区块）";
    }
    if (rewrite.bytesSaved() > 0L) {
      return "区块字节：原始 " + rewrite.bytesOriginal() + " → 输出 " + rewrite.bytesOutput()
          + "（省 " + rewrite.bytesSaved() + " 字节 / "
          + String.format(Locale.ROOT, "%.1f%%", rewrite.bytesSaved() * 100.0D / rewrite.bytesOriginal())
          + "）";
    }
    return "区块字节：原始 " + rewrite.bytesOriginal() + " → 输出 " + rewrite.bytesOutput()
        + "（无节省" + (rewrite.bytesSaved() < 0L
            ? "，增加 " + (-rewrite.bytesSaved()) + " 字节（升位/扩容）" : "")
        + "）";
  }

  /** 配置可热重读，磁盘实例只能重启时装配。显示实况，并单列与配置不一致的情况。 */
  private static String diskCacheState(Snapshot s) {
    boolean running = s.diskCache().running();
    if (s.antiXray() == null) {
      return running ? "已启用（配置未加载）" : "配置未加载";
    }
    boolean configured = s.antiXray().diskCache().enabled();
    if (!running) {
      return configured ? "未运行（配置已启用；请查启动日志）" : "未启用（disk-cache.enabled=false）";
    }
    if (!configured) {
      return "仍在运行（配置已关闭，重启生效）";
    }
    return s.diskCache().openFiles() > 0 || s.diskCache().entries() > 0 ? "已启用" : "已启用（尚无数据）";
  }

  /** 视野增量 p99 的渲染：未采集写「未采集」，落在最高档写「≥100 ms」，绝不伪造具体数字。 */
  private static String p99Text(double millis) {
    if (Double.isNaN(millis)) {
      return "未采集";
    }
    if (Double.isInfinite(millis)) {
      return "≥100 ms";
    }
    return (Math.round(millis * 100.0D) / 100.0D) + " ms";
  }

  /** 每个伪装坐标在索引里的估算字节（打包 long + 每区块条目数组的摊销头）。 */
  static final long FOOTPRINT_BYTES_PER_INDEX_POSITION = 8L;
  /** 每个驻留位图段的估算字节（4096 位 = 512 B，另加段对象与键的开销）。 */
  static final long FOOTPRINT_BYTES_PER_BITMAP_SECTION = 576L;
  /** 每个已显形标记的估算字节（玩家 × 区块的标记对象 + 坐标数组摊销）。 */
  static final long FOOTPRINT_BYTES_PER_REVEALED_MARK = 48L;

  /**
   * 本插件自身常驻内存的粗估（字节）：只算能归因到本插件的四块，绝不算其它插件。
   *
   * <p><b>为什么需要</b>：实机 dump 只报了「堆已用 14.2 GB / 上限 24.6 GB」，而本插件可归因的部分
   * 只有改写缓存 263.9 MB + 133 万坐标 + 8.2 万位图段——把整份堆都算到本插件头上，会让人去调错对象。
   * 这里是<b>估算</b>：按每坐标/每段/每标记的固定摊销值折算，用于「同一台服前后对比」，
   * 不作为精确内存测量（精确值要看 JFR 或 heap dump）。
   */
  static long estimatePluginHeapBytes(long cacheBytes, long indexPositions, long bitmapSections,
      long revealedPositions) {
    long cache = Math.max(0L, cacheBytes);
    long index = Math.max(0L, indexPositions) * FOOTPRINT_BYTES_PER_INDEX_POSITION;
    long bitmaps = Math.max(0L, bitmapSections) * FOOTPRINT_BYTES_PER_BITMAP_SECTION;
    long revealed = Math.max(0L, revealedPositions) * FOOTPRINT_BYTES_PER_REVEALED_MARK;
    return cache + index + bitmaps + revealed;
  }

  /** 自身占用估算的一行渲染（含四块拆分，便于判断是哪一块在涨）。 */
  private static String footprintLine(Snapshot s) {
    long cache = s.rewrite().cacheBytes();
    long index = s.index().obfuscatedPositionCount();
    long bitmaps = s.occlusion().sectionsResident();
    long revealed = s.index().revealedPositionCount();
    long total = estimatePluginHeapBytes(cache, index, bitmaps, revealed);
    return "自身占用估算：约 " + bytesHuman(total) + "（改写缓存 " + bytesHuman(cache)
        + " / 显形索引 " + bytesHuman(index * FOOTPRINT_BYTES_PER_INDEX_POSITION)
        + " / 遮挡位图 " + bytesHuman(bitmaps * FOOTPRINT_BYTES_PER_BITMAP_SECTION)
        + " / 已显形标记 " + bytesHuman(revealed * FOOTPRINT_BYTES_PER_REVEALED_MARK)
        + "；不含其它插件，仅供参考趋势）";
  }

  /**
   * 把「一个大数」拆成子项的内联渲染（纯函数）：总数与子项都为 0（没发生过）时返回空串，不占版面。
   *
   * <p><b>只给「无法原子比较」这个中性结论，不判故障</b>：聚合值来自一个 {@code LongAdder}，子项来自另外
   * 几个，格式化时只能分别 {@code sum()}——{@code LongAdder} 不保证线性一致快照，工作线程正在自增时
   * 完全可能出现「子项合计 ≠ 总数」，此时接线是对的。因此子项更少时只写「子项与总数分别读取，无法原子比较」；
   * 若把它写成「接线不完整」这类故障口径，生产面板会周期性误报，反而稀释真问题。
   * （离线兼容构造的子项恒为 0，也会落在这条中性文案上——那里同样不是故障。）
   *
   * <p>不为格式化引入采样锁/双读重试：诊断文本只在 {@code status}/{@code dump} 时生成，为它加锁或重读
   * 会把一次只读渲染变成与热路径争用的同步点，代价与收益完全不成比例。
   *
   * @param parts  子项计数（按展示顺序）
   * @param labels 与 {@code parts} 一一对应的中文标签
   */
  private static String splitInner(long total, long[] parts, String... labels) {
    long sum = 0L;
    for (long part : parts) {
      sum += part;
    }
    if (total <= 0L && sum <= 0L) {
      return "";
    }
    if (sum < total) {
      return "子项与总数分别读取，无法原子比较";
    }
    StringBuilder text = new StringBuilder(64);
    for (int index = 0; index < parts.length; index++) {
      if (index > 0) {
        text.append(" / ");
      }
      text.append(labels[index]).append(' ').append(parts[index]);
    }
    return text.toString();
  }

  /**
   * 磁盘缓存水位提示（纯函数）：只在「已经会明显掉收益」或「完全没有上限」时各给一条，
   * 正常态返回空列表（面板不增长）。
   *
   * <p><b>只比同量纲</b>：{@code openFiles} / {@code maxOpenFiles} 都是「常驻的区域文件句柄」，
   * 到 90% 才意味着要开始逐出重开——这是真实水位（生产 dump 实测 43/128，未饱和，面板不出提示；
   * 该读数来自 1.34.13 的现网 dump，不是本工作区版本的结论）。
   * {@code bucket-cache-size} 是<b>每个</b>已打开文件缓存的桶 LRU 槽位数（内存旋钮，安全上限 64），
   * 与句柄上限不是同一量纲：谁大谁小既不说明桶索引被重读，也不说明常驻内存够不够（常驻内存约等于
   * 「同时打开的句柄数 × 每文件桶数」，不是两者的比较结果）。旧实现在 {@code bucket-cache-size <
   * max-open-files} 时建议「取同值或更大」，照做会把每文件驻留内存放大到 4 倍且没有任何收益，
   * 该提示已删除，不参与判定。
   */
  static List<String> diskWatermarkHints(int openFiles, int maxOpenFiles,
      int maxEntries, int maxRegionFiles) {
    List<String> hints = new ArrayList<>();
    // 句柄与句柄比：到 90% 才会开始逐出重开（先关最久未用的句柄，文件仍留在盘上）
    if (maxOpenFiles > 0 && openFiles * 10 >= maxOpenFiles * 9) {
      hints.add("打开区域文件 " + openFiles + "/" + maxOpenFiles + " 已到 90% 水位：再涨会开始逐出重开，"
          + "磁盘命中率随之下降，建议把 max-open-files 调到 " + Math.max(maxOpenFiles * 2, 128)
          // 该参数属启动期固化（DiskCacheStore 只在 startAntiXray 里构造一次，见 ReloadCoordinator），
          // 面板若不说清，管理员改完 reload 会以为已生效。
          + "（重启生效）");
    }
    if (maxEntries <= 0 && maxRegionFiles <= 0) {
      hints.add("max-entries 与 max-region-files 均为 0（不限制）：磁盘只能靠 expire-seconds 过期回收，"
          + "建议按盘容量设上限");
    }
    return hints;
  }

  /** 缺封包通道时三项模块的统一原因（只用于零位移取消 / 变更合并 / AFK 降级）。 */
  private static final String MISSING_PROTOCOL_LIB = "缺少 ProtocolLib，需要封包通道";

  /**
   * 带宽开关回显（一行）：前半句是配置，后半句是「按配置能否工作」。
   *
   * <p>只有零位移取消 / 变更合并 / AFK 降级要封包通道（{@code ThrottlePipeline} 在 manager==null 时跳过
   * 它们）；实体剔除与高延迟降视距不看该前置。另两处前置写在各自片段里：调色板压缩需区块改写，
   * 射线遮挡需遮挡数据（{@code occlusionWired}）。{@code plan()} 只按配置推导、不是装配结果，
   * 因此本行不做「已生效」断言。
   */
  private static String bandwidthSwitches(BandwidthConfig c, boolean protocolLibReady,
      boolean chunkRewriteActive, boolean occlusionWired) {
    if (c == null) {
      return "带宽开关：配置未加载";
    }
    String configured = "带宽开关：总开关 " + c.enabled()
        // 零位移取消必须同时回显「行为开关」：只打模块总开关时，把 skip-zero-movement 配成 false
        // 会显示成「零位移取消 true」，而实际一个包都不会取消（且「放行」计数也不再增长，
        // 因为提前返回不做计数）——正是「看起来在生效但毫无效果」的经典误读场景。
        + "｜零位移取消 " + c.entityPackets().enabled()
        + (c.entityPackets().enabled()
            ? "（skip-zero-movement " + c.entityPackets().skipZeroMovement() + "）" : "")
        + "｜变更合并 " + c.blockChanges().enabled()
        + "｜调色板压缩 " + paletteSwitch(c.palette())
        + paletteWiring(c.palette(), c.enabled(), chunkRewriteActive)
        + "｜实体剔除 " + entityCullingSwitch(c.entityCulling(), occlusionWired)
        + "｜AFK 降级 " + afkSwitch(c.afk())
        + "｜高延迟降视距 " + c.latency().enabled();
    if (!c.enabled()) {
      // 总开关关闭是全部模块共同且唯一的原因；不能换成「缺少 ProtocolLib」这种归因错误的统一原因。
      return configured + "｜实际未注册：全部模块（带宽总开关关闭）";
    }
    ThrottlePipeline.ModulePlan plan = ThrottlePipeline.plan(c);
    List<String> notWired = new ArrayList<>(3);
    if (c.entityPackets().enabled() && !(protocolLibReady && plan.entityPackets())) {
      notWired.add("零位移取消（" + (protocolLibReady
          ? ThrottlePipeline.entityPacketsDisabledReason(c) : MISSING_PROTOCOL_LIB) + "）");
    }
    if (c.blockChanges().enabled() && !(protocolLibReady && plan.blockChanges())) {
      notWired.add("变更合并（" + (protocolLibReady
          ? "block-changes.merge=false" : MISSING_PROTOCOL_LIB) + "）");
    }
    if (c.afk().enabled() && !protocolLibReady) {
      notWired.add("AFK 降级（" + MISSING_PROTOCOL_LIB + "）");
    }
    if (c.entityCulling().enabled() && !plan.entityCulling()) {
      notWired.add("实体剔除（raycast 与 frustum.enabled 均为 false）");
    }
    if (notWired.isEmpty()) {
      return configured;
    }
    String suffix = "｜实际未注册：" + String.join("、", notWired);
    if (!protocolLibReady) {
      // 缺前置只影响上面三项：另两项能否工作按配置判断，射线遮挡另需遮挡数据。
      String others = null;
      if (c.entityCulling().enabled() && plan.entityCulling()) {
        others = "实体剔除（射线遮挡" + (occlusionWired ? "可用" : "不可用：缺遮挡数据") + "）";
      }
      if (c.latency().enabled()) {
        others = others == null ? "高延迟降视距" : others + "、高延迟降视距";
      }
      if (others != null) {
        suffix = suffix + "；不需 ProtocolLib 的还有：" + others;
      }
    }
    return configured + suffix;
  }

  /** 调色板压缩的前置：它只在区块改写编码时生效（自身关闭时不追加任何文字）。 */
  private static String paletteWiring(BandwidthConfig.Palette palette, boolean bandwidthOn,
      boolean chunkRewriteActive) {
    if (!palette.enabled() || !palette.widthBudget() || (bandwidthOn && chunkRewriteActive)) {
      return "";
    }
    return bandwidthOn
        ? "（需区块改写：反矿透未接线，本项不生效）"
        : "（需区块改写：带宽总开关关闭，本项不生效）";
  }

  /**
   * 实体剔除的开关回显。
   *
   * <p><b>为什么要把射线与视锥两个子项都写出来</b>：只打印 {@code entityCulling().enabled()} 会出现
   * 「实体剔除 true」这种极易被误读为「射线遮挡剔除在生效」的输出——实际上 {@code raycast=false} 时
   * 只做视锥剔除，两者失效模式完全不同，必须一次说清。
   *
   * <p><b>射线遮挡另有前提</b>：判据是遮挡位图（反矿透解码时旁路生成），位图没接线时该子路径整体
   * 跳过（方向是「少藏」）。本模块不依赖 ProtocolLib，因此缺数据时既不写「未注册」，也不写「射线遮挡」。
   *
   * @param occlusionWired 遮挡判定是否已接线（引擎已起 + 数据源可用）
   */
  private static String entityCullingSwitch(BandwidthConfig.EntityCulling culling,
      boolean occlusionWired) {
    if (!culling.enabled()) {
      return "关闭（模块未启用）";
    }
    boolean raycast = culling.raycast();
    BandwidthConfig.EntityCulling.Frustum frustum = culling.frustum();
    boolean frustumOn = frustum != null && frustum.enabled();
    if (!raycast && !frustumOn) {
      return "关闭（raycast 与 frustum.enabled 均为 false，本模块不注册）";
    }
    StringBuilder sb = new StringBuilder("启用（");
    if (raycast) {
      // 只用一条与成因无关的条件：未接线可能来自反矿透未起、引擎创建失败或无管线，点名单一成因会误判。
      sb.append(occlusionWired ? "射线遮挡" : "射线遮挡不可用（缺遮挡数据）");
    } else {
      sb.append("不做射线遮挡");
    }
    sb.append(" + 视锥剔除");
    if (frustumOn) {
      // 显示「有效距离门」而非配置原值：实际门槛是 max(min-distance, force-visible-distance)。
      // 只印配置值会出现「配了 24 却从 32 格才生效」的误读（与启动日志的有效值不一致），
      // 这里与 dump 的 frustum.有效距离 保持同一口径。
      sb.append("（距离门 ").append(frustumEffectiveDistance(culling)).append(" 格，FOV ")
          .append(frustum.fov()).append("°）");
    } else {
      sb.append("关");
    }
    return sb.append("）").toString();
  }

  /**
   * 视锥剔除的<b>有效距离门</b>（格）= {@code max(frustum.min-distance, force-visible-distance)}。
   *
   * <p>强制可见距离内一律不剔除是既有的安全策略，因此距离门不可能小于它；配置值比它小时不产生
   * 额外效果。status 与 dump 都按此有效值回显，避免「读到的配置值」与「真正生效的门槛」不一致。
   */
  private static double frustumEffectiveDistance(BandwidthConfig.EntityCulling culling) {
    BandwidthConfig.EntityCulling.Frustum frustum = culling.frustum();
    if (frustum == null) {
      return culling.forceVisibleDistance();
    }
    return Math.max(frustum.minDistance(), culling.forceVisibleDistance());
  }

  /**
   * 调色板压缩的开关回显。
   *
   * <p><b>为什么按「实际是否发生收缩/降级」回显</b>：调色板模块有「总开关」与「行为开关 width-budget」
   * 两层，真正的收缩/降级只由 {@code width-budget} 决定（默认 true）。只打印模块总开关会出现
   * 「调色板压缩 true」这种极易被误读为「已在收缩」的输出，因此这里把两层的实际效果合成一句无歧义的中文。
   */
  private static String paletteSwitch(BandwidthConfig.Palette palette) {
    if (!palette.enabled()) {
      return "关闭（模块未启用，不做任何收缩/降级）";
    }
    if (!palette.widthBudget()) {
      return "关闭（模块启用但 width-budget=false，不做任何收缩/降级）";
    }
    return "启用（改写后收缩 + 单值/低位宽降级）";
  }

  /**
   * AFK 降级的开关回显。
   *
   * <p><b>为什么不直接打印 {@code afk.enabled()}</b>：AFK 模块有「总开关」与「丢弃类型」两层，
   * 两个 drop-* 开关全为 false 时模块仍在跑（跟踪并统计 AFK 状态），但<b>不丢任何包</b>。
   * 只打印总开关会出现「AFK 降级 true」这种容易被读成「丢包已生效」的输出，故按实际丢弃类型回显。
   */
  private static String afkSwitch(BandwidthConfig.Afk afk) {
    if (!afk.enabled()) {
      return "关闭（模块未启用）";
    }
    List<String> dropped = new ArrayList<>(2);
    if (afk.dropParticles()) {
      dropped.add("世界粒子");
    }
    if (afk.dropBlockBreakAnimation()) {
      dropped.add("方块破坏动画");
    }
    if (dropped.isEmpty()) {
      return "启用（仅统计 AFK 状态、不丢弃任何包：drop-particles 与 drop-block-break-animation 均为 false）";
    }
    return "启用（丢弃 " + String.join("、", dropped) + "）";
  }

  /**
   * 转储文本格式化：状态面板 + 环境信息 + 配置项有效值。
   *
   * <p>与 {@link #formatStatus(Snapshot)} 一样<b>并非严格纯函数</b>（内含状态面板，会读进程级活动名单与
   * 平台 / 依赖判定），详见后者的 javadoc。
   */
  public static String formatDump(Snapshot s, String timestamp) {
    StringBuilder sb = new StringBuilder();
    sb.append("MikuXrayNet 诊断转储\n");
    sb.append("导出时间：").append(timestamp).append('\n');
    sb.append("服务端：").append(s.env().serverVersion())
        .append(s.env().folia() ? "（Folia 系，区域化多线程）" : "（Paper 系，单主线程）").append('\n');
    sb.append("JVM：").append(s.env().javaVersion()).append('\n');
    sb.append("插件版本：").append(s.env().pluginVersion()).append('\n');
    sb.append("配置指纹：").append(s.configFingerprint()).append('\n');
    for (String line : formatStatus(s)) {
      sb.append(line).append('\n');
    }
    // 位宽直方图（P0-1 可选项）：改写 section 的 bitsPerBlock 分布，观察「封顶+裁剪」的降位效果
    sb.append("调色板位宽分布（改写 section 累计）：").append(s.rewrite().paletteBitsSummary()).append('\n');
    appendBlockUpdateTrace(sb, s.trace());
    sb.append('\n').append("---- 配置项有效值 ----\n");
    appendAntiXray(sb, s.antiXray());
    appendBandwidth(sb, s.bandwidth());
    return sb.toString();
  }

  /**
   * 追加「最近块更新处置」取证段（最多 32 行）。
   *
   * <p><b>为什么放在 dump 而不是状态面板</b>：它是逐条流水，面板要保持一眼可读；而排查「门只开一半」
   * 这类问题时，服主导出一份 dump 就能把「那两片方块各自走了哪条路」一并带走，不必再让人盯着现场
   * 反复开关门。没有记录时明确写「未采集」并给出成因，不写空段。
   */
  private static void appendBlockUpdateTrace(StringBuilder sb, Snapshot.Trace trace) {
    sb.append('\n').append("---- 最近块更新处置（最新在前，最多 32 条）----\n");
    if (trace == null || !trace.collected()) {
      sb.append("未采集（方块变更合并未接线，或窗口内没有多坐标包 / 丢弃 / 补发 / 合批校验失败）\n");
      return;
    }
    for (String line : trace.lines()) {
      sb.append(line).append('\n');
    }
  }

  private static void appendAntiXray(StringBuilder sb, AntiXrayConfig c) {
    sb.append("[antixray]\n");
    if (c == null) {
      sb.append("未加载（可能缺少 PacketEvents 或配置解析失败）\n");
      return;
    }
    sb.append("enabled=").append(c.enabled()).append('\n');
    sb.append("world-blacklist（独立文件 blacklist.yml）=").append(worldBlacklistSummary())
        .append('\n');
    if (c.dimensionsMissing()) {
      sb.append("dimensions=缺少该段（已使用内置默认运行，请重新生成配置）\n");
    }
    // 各维度生效值（mode / 隐藏项数 / 伪装表 / 是否启用 / 高度范围 / use-block-below）
    for (AntiXrayConfig.Dimension dimension : AntiXrayConfig.Dimension.values()) {
      AntiXrayConfig.EffectiveObfuscation effective = c.dimensionEffective(dimension);
      sb.append("dimensions.").append(dimension.key())
          .append("（").append(dimension.label()).append("）：启用=").append(c.dimensionEnabled(dimension))
          .append("，mode=").append(effective.mode())
          .append("，hide-blocks=").append(effective.hideBlocks().size()).append(" 种：")
          .append(String.join(", ", effective.hideBlocks()))
          .append("，replacement-weights=").append(effective.replacementWeights())
          .append("，replacement-bands=").append(effective.replacementBands().isEmpty()
              ? "未配置（回落 replacement-weights）" : effective.replacementBands())
          .append("，min-y=").append(effective.minY() == Integer.MIN_VALUE ? "不限制" : effective.minY())
          .append("，max-y=").append(effective.maxY() == Integer.MAX_VALUE ? "不限制" : effective.maxY())
          .append("，use-block-below=").append(effective.useBlockBelow())
          .append('\n');
    }
    if (c.worldOverrides().isEmpty()) {
      sb.append("world-overrides=未配置（各世界用其维度的生效值）\n");
    } else {
      sb.append("world-overrides（最高优先级，按世界名）：\n");
      for (int i = 0; i < c.worldOverrides().size(); i++) {
        sb.append("  ").append(c.worldOverrides().get(i).pattern()).append('\n');
        for (AntiXrayConfig.Dimension dimension : AntiXrayConfig.Dimension.values()) {
          sb.append("    ").append(dimension.key()).append(" → ")
              .append(c.overrideEffective(i, dimension)).append('\n');
        }
      }
    }
    sb.append("layer-obfuscation=").append(c.layerObfuscation())
        .append("，remove-block-entities=").append(c.removeBlockEntities()).append('\n');
    sb.append("occlusion.extra-occluding=").append(c.occlusion().extraOccluding())
        .append("，extra-non-occluding=").append(c.occlusion().extraNonOccluding()).append('\n');
    sb.append("neighbors.enabled=").append(c.neighbors().enabled())
        .append("，missing-policy=").append(c.neighbors().missingPolicy())
        .append("，cache-maximum-size=").append(c.neighbors().cacheMaximumSize()).append('\n');
    sb.append("proximity.keep-exposed-ores=").append(c.proximity().keepExposedOres()).append('\n');
    sb.append("proximity.instant-reveal.enabled=").append(c.proximity().instantReveal().enabled())
        .append("，radius=").append(c.proximity().instantReveal().radius())
        .append("，max-per-tick=").append(c.proximity().instantReveal().maxPerTick())
        .append("，pre-reveal-on-dig=").append(c.proximity().preRevealOnDig()).append('\n');
    sb.append("proximity.instant-reveal.break-sweep.enabled=")
        .append(c.proximity().instantReveal().breakSweep().enabled())
        .append("，radius=").append(c.proximity().instantReveal().breakSweep().radius())
        .append("，max-per-tick=").append(c.proximity().instantReveal().breakSweep().maxPerTick())
        .append('\n');
    sb.append("proximity.view-change.enabled=").append(c.proximity().viewChange().enabled())
        .append("，budget-ms=").append(c.proximity().viewChange().budgetMs())
        .append("，cooldown-ticks=").append(c.proximity().viewChange().cooldownTicks())
        .append("，radius=").append(c.proximity().viewChange().radius()).append('\n');
    sb.append("proximity.over-reveal-sampling=").append(c.proximity().overRevealSampling())
        .append("，batch-reveal-sends=").append(c.proximity().batchRevealSends()).append('\n');
    sb.append("proximity.enabled=").append(c.proximity().enabled())
        .append("，distance-chunks=").append(c.proximity().distanceChunks())
        .append("，reveal-on-chunk-send=").append(c.proximity().revealOnChunkSend())
        .append("，interval-ticks=").append(c.proximity().intervalTicks())
        .append("，max-reveals-per-tick=").append(c.proximity().maxRevealsPerTick())
        .append("，expire-seconds=").append(c.proximity().expireSeconds()).append('\n');
    sb.append("proximity.max-positions=").append(c.proximity().maxPositions())
        .append("，max-positions-per-player=").append(c.proximity().maxPositionsPerPlayer()).append('\n');
    sb.append("proximity.frustum.enabled=").append(c.proximity().frustumEnabled())
        .append("，fov=").append(c.proximity().frustumFov())
        .append("，min-distance=").append(c.proximity().frustumMinDistance())
        .append("，raycast.enabled=").append(c.proximity().raycastEnabled())
        .append("，raycast.samples=").append(c.proximity().raycastSamples()).append('\n');
    // 配置项被安全下限抬升时明示（否则管理员会以为 dump 里的值是自己配的，或怀疑读错配置）
    if (!c.floorAdjustments().isEmpty()) {
      sb.append("配置安全下限已抬升：").append(String.join("、", c.floorAdjustments())).append('\n');
    }
    // 配置项被安全上限回落时同样明示（邻近显形距离 / 邻块与改写缓存容量）
    if (!c.ceilingAdjustments().isEmpty()) {
      sb.append("配置安全上限已回落：").append(String.join("、", c.ceilingAdjustments())).append('\n');
    }
    // 「写法无法识别」的键（布尔写成引号、权重写成小数、高度写成字符串等）只在**首次**加载时 WARN 一次；
    // 之后管理员再改错一处，控制台是静默的，dump 是唯一还能看出「你写的值没被采纳」的地方。
    if (!c.typeAdjustments().isEmpty()) {
      sb.append("配置写法未被识别、已按安全值处理：").append(String.join("、", c.typeAdjustments()))
          .append('\n');
    }
    sb.append("disk-cache.enabled=").append(c.diskCache().enabled())
        .append("，max-entries=").append(c.diskCache().maxEntries())
        .append("，max-file-size-mb=").append(c.diskCache().maxFileSizeMb())
        .append("，max-region-files=").append(c.diskCache().maxRegionFiles())
        .append("，max-open-files=").append(c.diskCache().maxOpenFiles())
        .append("，expire-seconds=").append(c.diskCache().expireSeconds()).append('\n');
    sb.append("disk-cache.bucket-cache-size=").append(c.diskCache().bucketCacheSize())
        .append("，idle-close-seconds=").append(c.diskCache().idleCloseSeconds())
        .append("，maintenance-interval-seconds=").append(c.diskCache().maintenanceIntervalSeconds())
        .append("，compact-per-pass=").append(c.diskCache().compactPerPass())
        .append("，queue-capacity=").append(c.diskCache().queueCapacity()).append('\n');
    // zstd 前置（含新键 zstd-sha256）：回显是否已配置校验，而非打印完整哈希——
    // 哈希本身不是密钥，但整串打进 dump 只是噪声，管理员只需知道「有没有开校验」。
    sb.append("disk-cache.zstd.auto-download=").append(c.diskCache().zstdAutoDownload())
        .append("，download-url=").append(zstdDownloadUrlSummary(c.diskCache().zstdDownloadUrl()))
        .append("，timeout-seconds=").append(c.diskCache().zstdTimeoutSeconds())
        .append("，zstd-sha256=").append(c.diskCache().zstdSha256().isEmpty() ? "未配置（不校验）" : "已配置")
        .append('\n');
    // 内存改写缓存是「条目数 + MB 上限」双上限：只回显条目数时，改大 maximum-mb 或观察大区块占满
    // 预算都无从判断。这里回显两个上限的生效值（配置侧单位是 MB，内部按字节记账）。
    sb.append("cache.maximum-size=").append(c.cacheMaximumSize())
        .append("，maximum-mb=").append(c.cacheMaximumMb())
        .append("，expire-after-access-seconds=").append(c.cacheExpireAfterAccessSeconds()).append('\n');
    sb.append("advanced.platform=").append(c.platform())
        .append("，threads=").append(c.threads())
        .append("，timeout-millis=").append(c.timeoutMillis())
        .append("，queue-capacity=").append(c.queueCapacity()).append('\n');
    sb.append("config-hash=").append(c.configHash()).append('\n');
  }

  /**
   * zstd 下载源只回显「是否已配置」，<b>绝不打印完整 URL</b>：URL 内可能内嵌镜像凭据
   * （如 {@code https://user:token@mirror}），整串写进 dump 就等同于把凭据落盘。
   * 与同行 {@code zstd-sha256} 同口径——管理员只需知道「用的是自定义源还是内置默认」。
   */
  private static String zstdDownloadUrlSummary(String url) {
    return url == null || url.isBlank() || AntiXrayConfig.DEFAULT_ZSTD_DOWNLOAD_URL.equals(url)
        ? "未配置（用内置默认）" : "已配置";
  }

  private static void appendBandwidth(StringBuilder sb, BandwidthConfig c) {
    sb.append("[bandwidth]\n");
    if (c == null) {
      sb.append("未加载（配置解析失败）\n");
      return;
    }
    sb.append("enabled=").append(c.enabled()).append('\n');
    sb.append("entity-packets.enabled=").append(c.entityPackets().enabled())
        .append("，skip-zero-movement=").append(c.entityPackets().skipZeroMovement())
        .append("，whitelist=").append(c.entityPackets().whitelist()).append('\n');
    sb.append("block-changes.enabled=").append(c.blockChanges().enabled())
        .append("，merge=").append(c.blockChanges().merge())
        .append("，merge-radius=").append(c.blockChanges().mergeRadius())
        .append("，max-per-packet=").append(c.blockChanges().maxPerPacket())
        .append("，merge-window-millis=").append(c.blockChanges().mergeWindowMillis())
        .append("，immediate-radius=").append(c.blockChanges().immediateRadius())
        .append("，resend-on-overflow=").append(c.blockChanges().resendOnOverflow())
        .append("，max-pending-entries=").append(c.blockChanges().maxPendingEntries()).append('\n');
    sb.append("palette.enabled=").append(c.palette().enabled())
        .append("，strict-verify=").append(c.palette().strictVerify())
        .append("，width-budget=").append(c.palette().widthBudget());
    if (!c.palette().strictVerify()) {
      // 自检关闭时，改写结果里「状态与调色板不匹配」不会回退整块，而是照常编码下发。
      // 1.34.1 的「成片错方块」正是在这个组合下全程静默——把风险直接印在 dump 里，比藏在注释里有用。
      sb.append("（注意：自检关闭，改写后状态错配不会回退整块；要最严校验请设 strict-verify=true）");
    }
    sb.append('\n');
    sb.append("entity-culling.enabled=").append(c.entityCulling().enabled())
        .append("，raycast=").append(c.entityCulling().raycast())
        .append("，force-visible-distance=").append(c.entityCulling().forceVisibleDistance())
        .append("，update-interval-ticks=").append(c.entityCulling().updateIntervalTicks())
        .append("，ray-samples=").append(c.entityCulling().raySamples())
        // 视锥子项与「有效距离门」一并回显：有效门 = max(frustum.min-distance, force-visible-distance)，
        // 只打印配置值会让「配了 24 却从 32 格才生效」看起来像读错配置。
        .append("，frustum.enabled=").append(c.entityCulling().frustum() != null
            && c.entityCulling().frustum().enabled())
        .append("，frustum.fov=").append(c.entityCulling().frustum() == null
            ? "无" : c.entityCulling().frustum().fov())
        .append("，frustum.min-distance=").append(c.entityCulling().frustum() == null
            ? "无" : c.entityCulling().frustum().minDistance())
        .append("，frustum.有效距离=").append(c.entityCulling().frustum() == null
            ? "无" : frustumEffectiveDistance(c.entityCulling()))
        .append('\n');
    // 异步遮挡的全部调优键：它们直接决定射线成本与「多藏」倾向，dump 里缺任一项，
    // 排查「实体为什么迟迟不显示 / 隐藏得太久」时就只能靠猜配置。
    BandwidthConfig.EntityCulling.AsyncOcclusion async = c.entityCulling().asyncOcclusion();
    sb.append("entity-culling.occlusion-time-budget-ms=")
        .append(async == null ? "无" : async.timeBudgetMillis())
        .append("，occlusion-threads=").append(async == null ? "无" : async.threads())
        .append("，max-occluding-blocks=").append(async == null ? "无" : async.maxOccludingBlocks())
        .append("，occlusion-timeout-cycles=").append(async == null ? "无" : async.timeoutCycles())
        .append("，occlusion-hysteresis-cycles=").append(async == null ? "无" : async.hysteresisCycles())
        .append('\n');
    sb.append("afk.enabled=").append(c.afk().enabled())
        .append("，seconds=").append(c.afk().seconds())
        .append("，distance=").append(c.afk().distance())
        .append("，drop-particles=").append(c.afk().dropParticles())
        .append("，drop-block-break-animation=").append(c.afk().dropBlockBreakAnimation()).append('\n');
    sb.append("latency.enabled=").append(c.latency().enabled())
        .append("，threshold-millis=").append(c.latency().thresholdMillis())
        .append("，sustain-seconds=").append(c.latency().sustainSeconds())
        .append("，reduce-view-distance=").append(c.latency().reduceViewDistance())
        .append("，min-view-distance=").append(c.latency().minViewDistance())
        .append("，check-interval-seconds=").append(c.latency().checkIntervalSeconds()).append('\n');
    sb.append("diagnostics.interval-seconds=").append(c.diagnostics().intervalSeconds()).append('\n');
    // bandwidth.yml 的两类「配置被改写」明细：此前只在加载时 WARN 一次、dump 完全查不到，
    // 管理员第二次改错（或改了没生效）时没有任何可观测入口。
    if (!c.clampAdjustments().isEmpty()) {
      sb.append("配置超出安全区间已钳制：").append(String.join("、", c.clampAdjustments())).append('\n');
    }
    if (!c.typeAdjustments().isEmpty()) {
      sb.append("配置写法未被识别、已按安全值处理：").append(String.join("、", c.typeAdjustments()))
          .append('\n');
    }
  }

  /** 缓存命中率文本；无采样时为 0.0%。 */
  private static String hitRate(long hits, long misses) {
    long total = hits + misses;
    if (total <= 0L) {
      return "0.0%";
    }
    return String.format(Locale.ROOT, "%.1f%%", hits * 100.0D / total);
  }

  /** 纳秒 → 毫秒文本（一位小数）；纯观测计数用。 */
  private static String formatMillis(long nanos) {
    return String.format(Locale.ROOT, "%.1f", Math.max(0L, nanos) / 1_000_000.0D);
  }

  /** 平均一次冲刷的毫秒文本（次数为 0 时为 0.0）；纯观测计数用。 */
  private static String averageFlushMillis(long flushes, long nanos) {
    if (flushes <= 0L) {
      return "0.0";
    }
    return String.format(Locale.ROOT, "%.2f", Math.max(0L, nanos) / 1_000_000.0D / flushes);
  }
}
