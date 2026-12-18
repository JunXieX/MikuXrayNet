package net.mikumc.mikuxraynet.antixray;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import net.mikumc.mikuxraynet.codec.Chunk;
import net.mikumc.mikuxraynet.codec.ChunkCodec;
import net.mikumc.mikuxraynet.codec.ChunkSection;
import net.mikumc.mikuxraynet.config.AntiXrayConfig;
import net.mikumc.mikuxraynet.occlusion.EmptyOcclusion;
import net.mikumc.mikuxraynet.occlusion.OcclusionPayload;
import net.mikumc.mikuxraynet.occlusion.OcclusionStore;
import net.mikumc.mikuxraynet.occlusion.OcclusionStores;
import net.mikumc.mikuxraynet.occlusion.SectionOcclusion;
import net.mikumc.mikuxraynet.registry.BlockStateRegistry;

/**
 * 反矿透核心：对单个区块做「6 面正交遮挡判定 + 按权重随机替换」，并可顺带做调色板压缩与位宽预算封顶
 * （改写后裁剪失效条目、按状态数降位宽、并在可能时降级为单值/间接调色板表示）。
 *
 * <p><b>判定语义</b>：由 {@code dimensions.<维度>.mode} 选择（<b>按维度独立</b>）——
 * <ul>
 *   <li>{@code enclosed}（旧行为）：只有当目标方块的上下左右前后 6 个正交方向全部被遮挡
 *       （即该方块在客户端「不可见」）时才替换为伪装方块；任一方向未遮挡——包括世界上下界之外、
 *       以及 section 缺失——都按「暴露」处理并保持原样。对角方向的方块不参与遮挡判定。</li>
 *   <li>{@code all}（默认）：目标方块一律伪装。开启 keep-exposed-ores 后，仅对指定矿物做六面判定，
 *       保留暴露的矿物。其它目标由邻近显形在玩家靠近且可见时还原（见 {@code ProximityRevealer}）。</li>
 * </ul>
 *
 * <p><b>区块边界</b>：越过本区块的 6 个面时改查 {@link NeighborEdges}（邻块贴边一层快照）。
 * 邻块数据缺失时按 {@code antixray.yml: neighbors.missing-policy} 处理，默认 {@code hide}
 * （宁可多伪装，也不留下沿 16×16 网格线的泄漏）。
 *
 * <p><b>按维度配置</b>：{@code dimensions.<维度>} 为主世界/地狱/末地各自指定 hide-blocks /
 * replacement-weights / replacement-bands / min-y / max-y / mode / use-block-below；
 * {@code world-overrides}（按世界名，最高优先级）可覆盖其中任意键。维度由
 * {@code World#getEnvironment()} 判定（不依赖世界名）。各维度档案与覆盖档案在启动期解析为
 * {@link WorldProfile}（含方块状态 id 解析与权重表预构建），运行期按（世界名 + 维度）取用：
 * 无覆盖段时 O(1) 直取维度档案，有覆盖段时按世界名在该维度的缓存表里解析一次。
 *
 * <p><b>按 Y 分区伪装（P0-3）</b>：{@code replacement-bands} 按「第一个覆盖该高度的分段」选择
 * 候选表，无覆盖时回落 {@code replacement-weights}；每段的累计权重表启动期预构建为 int 数组，
 * 热路径零装箱、零 HashMap。
 *
 * <p><b>位宽预算封顶（P0-1）</b>：改写每个 section 前把「所有候选表合计将引入的新状态数」与当前
 * 位宽容量（{@code 1 << bitsPerBlock} − 已有条目数）对账，超预算时各候选表只保留已在调色板内的
 * 伪装方块（避免升位）；改写后裁剪引用计数为 0 的失效条目（被替换掉的矿）并在可能时降位宽，
 * 位宽<b>单调不增</b>；再对被引用状态数只剩 1 的节降级为单值调色板、对 ≤256 状态的直接调色板
 * 降级为间接调色板。仅当调色板内候选完全耗尽才允许 grow（逃生口）——
 * <b>红线：宁可包体大，不可漏伪装</b>；任何裁剪失败只放弃体积优化，不回滚已完成的替换。
 *
 * <p><b>关键优化</b>：
 * <ul>
 *   <li>按绝对高度范围、全空气标记和调色板依次预筛，命中时把目标格与整段引用计数一次收齐。</li>
 *   <li>在首次改写前按原始几何筛掉暴露目标，只为密集段按需建立本段的伪装遮挡位图。</li>
 *   <li>整块区块无改动时返回原字节，部分改动时由 codec 原样搬运未改动段。</li>
 *   <li>候选表与跨分段去重后的候选状态在档案构建时预计算，预算充足时直接共享。</li>
 * </ul>
 *
 * <p>本类不做任何 Bukkit 访问，可在工作线程安全运行。
 */
public final class ObfuscationProcessor {

  private static final int[] NO_POSITIONS = new int[0];

  /** 建表失败的一次性中文提示闸门：建表对每个区块都跑，异常一旦成片会刷屏淹没真日志。 */
  private static final AtomicBoolean CAPTURE_FAILURE_WARNED = new AtomicBoolean();

  /**
   * 单段目标达到此数量时，用本段位图做六面判定。稀疏段按需读取原始方块即可。
   */
  private static final int BITMAP_FACE_MIN_TARGETS = 128;
  /** 与包内其它类同名的日志通道（本类不持有插件实例，只借同名 logger 输出一次性提示）。 */
  private static final Logger LOGGER = Logger.getLogger("MikuXrayNet");

  /** 调色板选项：压缩收缩 + 自检 + 位宽预算封顶（含单值/低位宽降级）。 */
  public record PaletteOptions(boolean strictVerify, boolean widthBudget) {
  }

  /** 候选段的目标位置和调色板引用计数。高度范围只裁剪位置，计数仍覆盖整段。 */
  private static final class TargetList implements IntConsumer {
    private final int firstIndex;
    private final int endIndex;
    final int[] counts;
    int[] values = NO_POSITIONS;
    int size;

    TargetList(int firstIndex, int endIndex, int[] counts) {
      this.firstIndex = firstIndex;
      this.endIndex = endIndex;
      this.counts = counts;
    }

    @Override
    public void accept(int index) {
      if (index < firstIndex || index >= endIndex) {
        return;
      }
      if (size == values.length) {
        values = size == 0 ? new int[64] : Arrays.copyOf(values, size << 1);
      }
      values[size++] = index;
    }
  }

  /**
   * 改写结果。
   *
   * @param data                改写后的 section 字节（未改动时即为入参 {@code source}）
   * @param obfuscatedPositions 被伪装的方块位置，编码为 {@code y << 8 | z << 4 | x}（区块内相对坐标）
   * @param failure             {@code null} 表示正常；非 null 为「解码/重编码异常」的摘要
   *                            （此时已 fail-open 放行原包，调用方应计数并告警，勿与「无目标方块」混淆）
   * @param sectionBits         各 section 改写后的每方块位宽（未改写的 section 为 -1；无任何改写为 null）。
   *                            供「位宽直方图」诊断观察封顶/降位效果
   * @param occlusion           本区块整列的遮挡数据负载（见 {@code OcclusionPayload}）；仅在启用
   *                            异步实体遮挡时为非 null。调用方把它随改写结果一并缓存，使缓存命中的区块
   *                            也能恢复遮挡数据（否则命中路径不解码、拿不到位图）。
   */
  public record Result(byte[] data, int[] obfuscatedPositions, String failure, int[] sectionBits,
      byte[] occlusion) {

    /** 是否真的改动了字节。 */
    public boolean changed() {
      return obfuscatedPositions.length > 0;
    }

    /** 是否因解码/重编码异常而放弃改写（fail-open）。 */
    public boolean failed() {
      return failure != null;
    }
  }

  /** 下标 0 是回落表，后续按 band 的声明顺序排列。表构建后只读。 */
  private record ReplacementTable(int[] ids, int[] cumulative) {
    private static final ReplacementTable EMPTY = new ReplacementTable(new int[0], new int[0]);
  }

  /**
   * 单个世界的改写档案（P0-2/P0-3）：目标位图、伪装候选表（回落表 + 各 band）与生效范围。
   *
   * <p>全部字段在启动期解析预构建（方块名 → 状态 id、权重表 → 累计权重 int 数组），
   * 热路径只做数组读取，零装箱、零 HashMap。包级可见供同包测试构造固定档案。
   */
  static final class WorldProfile {

    /** 「伪装权重累计溢出封顶」只提示一次（CAS 抢占），避免每个档案/分区段各刷一条。 */
    private static final java.util.concurrent.atomic.AtomicBoolean WEIGHT_OVERFLOW_WARNED =
        new java.util.concurrent.atomic.AtomicBoolean();

    final BitSet targets;
    /** 回落候选表（{@code replacement-weights}）：无 band 覆盖该高度时使用。 */
    final int[] replacementIds;
    final int[] replacementCum;
    /** band 候选表（{@code replacement-bands}，bands 优先于回落表；空表段已在构建期丢弃）。 */
    final int[] bandMinY;
    final int[] bandMaxY;
    final int[][] bandIds;
    final int[][] bandCum;
    private final ReplacementTable[] tables;
    private final int[] distinctReplacements;
    /** 生效高度范围（含端点）；{@code Integer.MIN_VALUE}/{@code Integer.MAX_VALUE} = 不限制。 */
    final int minY;
    final int maxY;
    final boolean obfuscateAll;
    final BitSet keepExposedTargets;
    /** use-block-below：命中伪装时优先用「下方紧邻方块」当伪装方块（按档案独立，逐维度可不同）。 */
    final boolean useBlockBelow;

    WorldProfile(BitSet targets, int[] replacementIds, int[] replacementCum,
        int[] bandMinY, int[] bandMaxY, int[][] bandIds, int[][] bandCum,
        int minY, int maxY, boolean obfuscateAll) {
      this(targets, replacementIds, replacementCum, bandMinY, bandMaxY, bandIds, bandCum,
          minY, maxY, obfuscateAll, false);
    }

    WorldProfile(BitSet targets, int[] replacementIds, int[] replacementCum,
        int[] bandMinY, int[] bandMaxY, int[][] bandIds, int[][] bandCum,
        int minY, int maxY, boolean obfuscateAll, boolean useBlockBelow) {
      this(targets, replacementIds, replacementCum, bandMinY, bandMaxY, bandIds, bandCum,
          minY, maxY, obfuscateAll, useBlockBelow, new BitSet());
    }

    WorldProfile(BitSet targets, int[] replacementIds, int[] replacementCum,
        int[] bandMinY, int[] bandMaxY, int[][] bandIds, int[][] bandCum,
        int minY, int maxY, boolean obfuscateAll, boolean useBlockBelow, BitSet keepExposedTargets) {
      this.targets = (BitSet) targets.clone();
      this.keepExposedTargets = (BitSet) keepExposedTargets.clone();
      this.replacementIds = replacementIds.clone();
      this.replacementCum = replacementCum.clone();
      this.bandMinY = bandMinY.clone();
      this.bandMaxY = bandMaxY.clone();
      this.bandIds = Arrays.stream(bandIds).map(int[]::clone).toArray(int[][]::new);
      this.bandCum = Arrays.stream(bandCum).map(int[]::clone).toArray(int[][]::new);
      this.tables = new ReplacementTable[this.bandIds.length + 1];
      this.tables[0] = new ReplacementTable(this.replacementIds, this.replacementCum);
      for (int i = 0; i < this.bandIds.length; i++) {
        this.tables[i + 1] = new ReplacementTable(this.bandIds[i], this.bandCum[i]);
      }
      // 仅预算按并集计数，随机抽取仍按各表原有顺序与累计权重。
      this.distinctReplacements = IntStream.concat(Arrays.stream(this.replacementIds),
          Arrays.stream(this.bandIds).flatMapToInt(Arrays::stream)).distinct().toArray();
      this.minY = minY;
      this.maxY = maxY;
      this.obfuscateAll = obfuscateAll;
      this.useBlockBelow = useBlockBelow;
    }

    /** 空档案：不具备生效条件（用于「维度整体关闭」）。 */
    static final WorldProfile EMPTY = new WorldProfile(new BitSet(), new int[0], new int[0],
        new int[0], new int[0], new int[0][], new int[0][],
        Integer.MIN_VALUE, Integer.MAX_VALUE, true);

    /** 返回把 use-block-below 设为指定值的副本（相同则原样返回）；供兼容构造统一施加该开关。 */
    WorldProfile withUseBlockBelow(boolean value) {
      if (this.useBlockBelow == value) {
        return this;
      }
      return new WorldProfile(targets, replacementIds, replacementCum, bandMinY, bandMaxY,
          bandIds, bandCum, minY, maxY, obfuscateAll, value, keepExposedTargets);
    }

    /** enclosed 判定全部目标，all 只判定明确要求保留露面的矿物。 */
    boolean requiresFaces() {
      return !obfuscateAll || !keepExposedTargets.isEmpty();
    }

    /** 是否同时有目标方块和至少一张可用的候选表。 */
    boolean active() {
      return !targets.isEmpty() && (replacementIds.length > 0 || bandIds.length > 0);
    }

    /**
     * 用生效视图 + 注册表解析出本世界的档案（启动期调用；未识别的名称记录并跳过）。
     *
     * @param label 日志前缀（如「反矿透」或「反矿透（世界覆盖 world_nether）」）
     */
    static WorldProfile resolve(BlockStateRegistry registry, AntiXrayConfig.EffectiveObfuscation effective,
        Logger logger, String label, boolean keepExposedOres) {
      BitSet targets = new BitSet(registry.paletteCapacity());
      BitSet keepExposedTargets = new BitSet();
      List<String> resolvedTargets = new ArrayList<>();
      for (String name : effective.hideBlocks()) {
        // hide-blocks 填的是「方块注册名」，语义上要隐藏该方块的**全部状态**（箱子有 24 种朝向/含水
        // 组合、楼梯/台阶/含水方块同理）。旧实现只取「默认状态」一个 id，其余状态照旧下发给客户端——
        // 透视端仍能看到它们，而诊断面板完全看不出来（被藏的那一个默认态仍在正常计数）。
        boolean keepExposed = keepExposedOres && isOreTarget(name);
        int[] stateIds = registry.allStateIds(name);
        if (stateIds.length == 0) {
          // 注册表里没有该名称（探测未收录等极端情况）：退回单状态解析，保持旧行为
          int stateId = BlockStateRegistry.resolveStateId(name);
          if (stateId < 0) {
            logger.warning(label + "配置中的隐藏方块名称无法识别，已跳过：" + name);
            continue;
          }
          targets.set(stateId);
          if (keepExposed) {
            keepExposedTargets.set(stateId);
          }
          resolvedTargets.add(name);
          continue;
        }
        for (int stateId : stateIds) {
          targets.set(stateId);
          if (keepExposed) {
            keepExposedTargets.set(stateId);
          }
        }
        resolvedTargets.add(name);
      }
      // 启动自检：把「实际匹配到的目标方块清单」打出来，便于一眼看出是否漏了深层矿变体（降为 FINE）；
      // 同时给出状态总数，便于核对多状态方块（如箱子）是否整类隐藏。
      logger.fine(label + "目标方块解析完成：" + resolvedTargets.size() + '/' + effective.hideBlocks().size()
          + " 种 → " + resolvedTargets + "（共 " + targets.cardinality() + " 个状态）");

      int[][] fallback = weightedTable(effective.replacementWeights(), logger, label);

      // band 表构建：无有效候选的段直接丢弃，使该高度回落下一覆盖段或回落表（运行期无需空表分支）
      List<AntiXrayConfig.ReplacementBand> validBands = new ArrayList<>();
      List<int[][]> validTables = new ArrayList<>();
      for (AntiXrayConfig.ReplacementBand band : effective.replacementBands()) {
        int[][] table = weightedTable(band.weights(), logger,
            label + "的伪装分区段 [y " + band.minY() + ".." + band.maxY() + "]");
        if (table[0].length == 0) {
          continue;
        }
        validBands.add(band);
        validTables.add(table);
      }
      int bandCount = validBands.size();
      int[] bandMinY = new int[bandCount];
      int[] bandMaxY = new int[bandCount];
      int[][] bandIds = new int[bandCount][];
      int[][] bandCum = new int[bandCount][];
      for (int i = 0; i < bandCount; i++) {
        AntiXrayConfig.ReplacementBand band = validBands.get(i);
        bandMinY[i] = band.minY();
        bandMaxY[i] = band.maxY();
        bandIds[i] = validTables.get(i)[0];
        bandCum[i] = validTables.get(i)[1];
      }

      // 构建期校验（一次性 WARN）：只配了分区段、回落表为空，且分区段未完整覆盖高度。
      // 这些「未被任何分区段覆盖」的高度上的目标方块运行期会跳过伪装（见 rewrite），
      // 因此必须显式告知用户「哪些高度将不伪装」——否则就是「该藏的没藏住」且无人察觉。
      if (fallback[0].length == 0 && bandCount > 0) {
        String uncovered = uncoveredHeightRanges(bandMinY, bandMaxY, effective.minY(), effective.maxY());
        boolean rangeKnown = effective.minY() != Integer.MIN_VALUE
            && effective.maxY() != Integer.MAX_VALUE;
        // 仅在「覆盖可证不完整」或「无法验证覆盖是否完整」时告警：可证完整（区间已知且无缺口）不告警
        if (!rangeKnown || !uncovered.isEmpty()) {
          logger.warning(label + "的 replacement-weights 未解析到任何有效伪装方块，且分区段未完整覆盖高度"
              + (uncovered.isEmpty() ? "" : "（未覆盖 " + uncovered + "）")
              + "：这些高度上的目标方块将不伪装（运行期跳过该方块，而不是整块放行）。"
              + "请检查伪装方块名称，或补全分区段/回落表");
        }
      }

      if (effective.minY() > effective.maxY()) {
        logger.warning(label + "的 min-y(" + effective.minY() + ") 大于 max-y(" + effective.maxY()
            + ")，该世界范围内不会伪装任何方块（请修正配置）");
      }

      boolean obfuscateAll = effective.mode() == AntiXrayConfig.ObfuscationMode.ALL;
      return new WorldProfile(targets, fallback[0], fallback[1], bandMinY, bandMaxY,
          bandIds, bandCum, effective.minY(), effective.maxY(), obfuscateAll,
          effective.useBlockBelow(), keepExposedTargets);
    }

    private static boolean isOreTarget(String name) {
      String path = name.substring(name.indexOf(':') + 1);
      return path.endsWith("_ore") || path.equals("ancient_debris")
          || path.equals("raw_iron_block") || path.equals("raw_copper_block") || path.equals("raw_gold_block");
    }

    /**
     * 把「方块名 → 权重」解析为「状态 id → 累计权重」表（保持声明顺序，累计权重非递减）。
     *
     * <p><b>饱和累加</b>：累计权重是 int，极端配置（多条权重 ≥ 2^28，合计越过 2^31）会溢出为负。
     * 一旦为负，运行期 {@code pick()} 的 {@code random.nextInt(负数)} 会抛异常，被 {@code rewrite}
     * 外层 catch 成整区块 fail-open（原字节放行）——等于该区块的矿全部裸露。因此这里改为<b>饱和累加</b>：
     * 累计到 {@link Integer.MAX_VALUE} 即封顶并只提示一次。封顶后同一批权重的相对比例会失真
     * （挤在封顶值附近的候选各占很小概率），但绝不抛异常、伪装覆盖不丢。
     *
     * @return {@code {ids, cum}}；两个数组等长（可能为空）
     */
    private static int[][] weightedTable(Map<String, Integer> weights, Logger logger, String label) {
      int[] ids = new int[weights.size()];
      int[] cum = new int[ids.length];
      int index = 0;
      int cumulative = 0;
      boolean saturated = false;
      for (Map.Entry<String, Integer> entry : weights.entrySet()) {
        int stateId = BlockStateRegistry.resolveStateId(entry.getKey());
        if (stateId < 0) {
          logger.warning(label + "配置中的伪装方块名称无法识别，已跳过：" + entry.getKey());
          continue;
        }
        int weight = entry.getValue();
        if ((long) cumulative + weight > Integer.MAX_VALUE) {
          saturated = true;
        }
        cumulative = saturatingAdd(cumulative, weight);
        ids[index] = stateId;
        cum[index] = cumulative;
        index++;
      }
      if (saturated && WEIGHT_OVERFLOW_WARNED.compareAndSet(false, true)) {
        logger.warning(label + "的伪装权重累计超过 int 上限，已封顶在 " + Integer.MAX_VALUE
            + "：伪装仍生效、不会整块放行，但多条大权重的相对比例会失真。请把 replacement-weights / "
            + "replacement-bands 的权重改小（例如各不超过 1000000）");
      }
      if (index != ids.length) {
        ids = Arrays.copyOf(ids, index);
        cum = Arrays.copyOf(cum, index);
      }
      return new int[][] {ids, cum};
    }

    /**
     * 累计权重的饱和加法：超过 {@link Integer.MAX_VALUE} 即封顶（绝不回绕为负）。
     * 包级可见，便于离线单测直接验证「永不溢出为负」这一红线。
     */
    static int saturatingAdd(int current, int weight) {
      long sum = (long) current + weight;
      return sum >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }

    /**
     * 计算「未被任何分区段覆盖、且回落表为空时不会伪装」的高度区间（构建期一次性诊断用）。
     *
     * <p>返回中文可读串（如 {@code y=-63..-1、y=321}）；高度范围未限定（哨兵值）时无法给出具体
     * 区间，返回空串（此时调用方仍会给出通用告警）。
     */
    private static String uncoveredHeightRanges(int[] bandMinY, int[] bandMaxY, int minY, int maxY) {
      if (minY == Integer.MIN_VALUE || maxY == Integer.MAX_VALUE || minY > maxY) {
        return "";
      }
      StringBuilder sb = new StringBuilder();
      int cursor = minY;
      while (cursor <= maxY) {
        int coverEnd = Integer.MIN_VALUE;
        int nextStart = Integer.MAX_VALUE;
        for (int b = 0; b < bandMinY.length; b++) {
          if (cursor >= bandMinY[b] && cursor <= bandMaxY[b]) {
            coverEnd = Math.max(coverEnd, bandMaxY[b]);
          } else if (bandMinY[b] > cursor) {
            nextStart = Math.min(nextStart, bandMinY[b]);
          }
        }
        if (coverEnd != Integer.MIN_VALUE) {
          if (coverEnd >= maxY) {
            break;
          }
          cursor = coverEnd + 1;
          continue;
        }
        int end = Math.min(maxY, nextStart == Integer.MAX_VALUE ? maxY : nextStart - 1);
        if (sb.length() > 0) {
          sb.append('、');
        }
        sb.append(end == cursor ? "y=" + cursor : "y=" + cursor + ".." + end);
        if (end >= maxY) {
          break;
        }
        cursor = end + 1;
      }
      return sb.toString();
    }
  }

  /**
   * 「解码侧统计」诊断结果（{@link #diagnose}）：只回答「这次解码到底看到了什么」。
   *
   * @param sectionCount  区块的 section 数
   * @param stateKinds    整块区块里出现过的不同方块状态种类数（0 表示解码出全空气）
   * @param targetMatches 命中目标方块（配置的隐藏清单）的方块个数（<b>不看遮挡</b>）
   */
  public record Diagnostic(int sectionCount, int stateKinds, int targetMatches) {
  }

  private final ChunkCodec codec;
  private final IntPredicate occlusionTable;
  private final boolean layerObfuscation;
  private final boolean missingPolicyHide;
  private final PaletteOptions paletteOptions;
  /**
   * 「下方方块可用性」过滤器：true = 可以拿它当伪装方块（非空气/非流体等）。
   * {@code null} 表示未提供（use-block-below 只能退回按遮挡语义判定）。
   */
  private final IntPredicate belowUsable;
  /**
   * 遮挡数据仓库（异步实体遮挡判定用，按世界分域）；{@code null} = 该功能关闭，改写路径不做任何建表（零开销）。
   *
   * <p>建表在<b>解码之后、改写之前</b>进行：位图必须反映<b>真实世界几何</b>，而反矿透改写
   * （矿石→石头）恰好不改变遮挡性，故取改写前的状态即可（也避免依赖「改写是否保遮挡」这一隐含前提）。
   *
   * <p><b>为什么是「按世界分域的注册表」而不是单张表</b>：改写工作线程同时服务多个世界，而位图键
   * 只有区块坐标（见 {@link OcclusionStores}）——不分域会让主世界与下界的同名区块互相覆盖，
   * 进而把可见实体隐藏（安全方向错误）。世界名由工作线程现成持有（{@code RewriteTask#worldName}）。
   */
  private final OcclusionStores occlusionStores;

  /**
   * 改写统计容器（由封包监听器装配时经 {@link #bindStats} 注入）。
   *
   * <p>{@code null} = 未接线（离线单测），此时计数与限流日志都退化为空操作、不影响任何行为。
   * <b>为什么要注入</b>：统计容器归封包链路所有（面板读的是那一个实例），而「建表失败」「发布时跳过
   * 被补丁过的段」这两类事件只发生在处理器内部——不注入的话这两条静默路径在面板上永远看不到。
   */
  private volatile RewriteStats stats;

  /**
   * <b>实体遮挡口径</b>的判定表：只供 {@link #captureOcclusion} 建位图使用。
   *
   * <p><b>为什么与 {@link #occlusionTable} 分开保存</b>：两者现在<b>同源</b>——同一逐状态真值
   * （服务端 {@code BlockData#isOccluding()}）。分开只是因为伪装口径额外套用 {@code occlusion.extra-*}
   * 用户覆盖，而实体剔除不受覆盖影响；无覆盖表时两者逐状态判定完全一致，不存在异步/同步漂移。
   * 详见 {@code EntityOcclusionTable}。
   *
   * <p>{@code null} = 与 {@link #occlusionTable} 相同（离线单测与不提供 Bukkit 表时的回落）。
   */
  private final IntPredicate entityOcclusionTable;
  /** 无覆盖世界（或世界名为 null）时使用的档案（= 主世界档案，供解码侧诊断用）。 */
  private final WorldProfile defaultProfile;
  /** 各维度档案（下标 = {@link AntiXrayConfig.Dimension#ordinal()}）。 */
  private final WorldProfile[] dimensionProfiles;
  /** 与 {@code config.worldOverrides()} 平行的各覆盖段档案：{@code [覆盖段下标][维度下标]}。 */
  private final WorldProfile[][] overrideProfiles;
  /** 逐世界配置来源；{@code null} 表示无逐世界支持（测试构造），一律用维度档案。 */
  private final AntiXrayConfig config;
  private final boolean active;

  /**
   * 直接用「已解析」的数据构造（供单测与显式装配使用）；伪装模式为 {@code enclosed}
   * （只伪装 6 面全遮挡的掩埋矿），与旧行为一致。
   *
   * @param occlusionTable    遮挡判定表：方块状态 id → 是否整块不透明
   * @param targets           目标方块状态位图
   * @param replacementIds    伪装方块状态 id
   * @param cumulativeWeights 与 {@code replacementIds} 等长的累计权重（严格递增，末项为总权重）
   * @param layerObfuscation  true 时同一高度层统一使用同一种伪装方块
   * @param missingPolicyHide 邻块数据缺失时是否视为遮挡（true=宁可多伪装）
   * @param paletteOptions    调色板压缩选项（自检 / 位宽预算封顶，含单值/低位宽降级）
   *
   * <p>测试专用豁免：生产装配一律走 {@link #create}，本构造当前仅单测在用，保留以免破坏测试。
   */
  public ObfuscationProcessor(ChunkCodec codec, IntPredicate occlusionTable, BitSet targets,
      int[] replacementIds, int[] cumulativeWeights, boolean layerObfuscation,
      boolean missingPolicyHide, PaletteOptions paletteOptions) {
    this(codec, occlusionTable, targets, replacementIds, cumulativeWeights, layerObfuscation,
        missingPolicyHide, paletteOptions, false);
  }

  /**
   * 完整构造（追加伪装模式）。
   *
   * @param obfuscateAll {@code true} 即 {@code obfuscation.mode: all}——所有目标矿一律伪装，
   *                     跳过 6 面遮挡判定（靠邻近显形在玩家靠近可见时还原）；
   *                     {@code false} 即 {@code enclosed}——只伪装 6 面全遮挡的掩埋矿。
   *
   * <p>测试专用豁免：生产装配一律走 {@link #create}，本构造当前仅单测在用，保留以免破坏测试。
   */
  public ObfuscationProcessor(ChunkCodec codec, IntPredicate occlusionTable, BitSet targets,
      int[] replacementIds, int[] cumulativeWeights, boolean layerObfuscation,
      boolean missingPolicyHide, PaletteOptions paletteOptions, boolean obfuscateAll) {
    this(codec, occlusionTable, targets, replacementIds, cumulativeWeights, layerObfuscation,
        missingPolicyHide, paletteOptions, obfuscateAll, false, null);
  }

  /**
   * 完整构造（追加 use-block-below，P2-6a）。
   *
   * @param useBlockBelow true = 命中伪装时若「下方紧邻方块」可用，优先用它当伪装方块（观感自然）；
   *                      false = 完全保持既有行为（按权重随机 / 层状）。
   * @param belowUsable   下方方块可用性过滤器（非空气/非流体等）；null 时退回用遮挡表判定可用性
   *
   * <p>测试专用豁免：生产装配一律走 {@link #create}，本构造当前仅单测在用，保留以免破坏测试。
   */
  public ObfuscationProcessor(ChunkCodec codec, IntPredicate occlusionTable, BitSet targets,
      int[] replacementIds, int[] cumulativeWeights, boolean layerObfuscation,
      boolean missingPolicyHide, PaletteOptions paletteOptions, boolean obfuscateAll,
      boolean useBlockBelow, IntPredicate belowUsable) {
    this(codec, occlusionTable, layerObfuscation, missingPolicyHide, paletteOptions, useBlockBelow,
        belowUsable, new WorldProfile(targets, replacementIds, cumulativeWeights,
            new int[0], new int[0], new int[0][], new int[0][],
            Integer.MIN_VALUE, Integer.MAX_VALUE, obfuscateAll),
        new WorldProfile[0], null);
  }

  /**
   * 兼容构造（测试用手工档案）：逐世界覆盖档案对所有维度一致，且 {@code useBlockBelow} 统一施加到
   * 全部档案（档案自带值时以参数为准——参数即旧版的「全局 use-block-below」）。
   *
   * <p>测试专用豁免：生产装配一律走 {@link #create}，本构造当前仅单测在用，保留以免破坏测试。
   */
  ObfuscationProcessor(ChunkCodec codec, IntPredicate occlusionTable, boolean layerObfuscation,
      boolean missingPolicyHide, PaletteOptions paletteOptions, boolean useBlockBelow,
      IntPredicate belowUsable, WorldProfile defaultProfile, WorldProfile[] overrideProfiles,
      AntiXrayConfig config) {
    this(codec, occlusionTable, layerObfuscation, missingPolicyHide, paletteOptions, belowUsable,
        defaultProfile.withUseBlockBelow(useBlockBelow),
        new WorldProfile[] {defaultProfile.withUseBlockBelow(useBlockBelow),
            defaultProfile.withUseBlockBelow(useBlockBelow),
            defaultProfile.withUseBlockBelow(useBlockBelow)},
        expandOverrides(overrideProfiles, useBlockBelow), config, null, null);
  }

  /** 逐世界覆盖档案展开为「各覆盖段 × 各维度」（兼容构造用：同一档案施加到全部维度）。 */
  private static WorldProfile[][] expandOverrides(WorldProfile[] overrides, boolean useBlockBelow) {
    WorldProfile[][] expanded = new WorldProfile[overrides.length][AntiXrayConfig.Dimension.values().length];
    for (int i = 0; i < overrides.length; i++) {
      WorldProfile profile = overrides[i].withUseBlockBelow(useBlockBelow);
      for (int d = 0; d < expanded[i].length; d++) {
        expanded[i][d] = profile;
      }
    }
    return expanded;
  }

  /**
   * 包级完整构造：档案由调用方构建（{@code create} 走配置解析路径，测试构造走参数直传路径）。
   *
   * @param defaultProfile   无覆盖世界默认档案（= 主世界档案，供解码侧诊断使用）
   * @param dimensionProfiles 各维度档案（下标 = {@code Dimension#ordinal()}）
   * @param overrideProfiles  各覆盖段档案：{@code [覆盖段下标][维度下标]}
   * @param entityOcclusionTable 实体遮挡口径表（仅建位图用）；null 表示与 {@code occlusionTable} 相同
   */
  ObfuscationProcessor(ChunkCodec codec, IntPredicate occlusionTable, boolean layerObfuscation,
      boolean missingPolicyHide, PaletteOptions paletteOptions, IntPredicate belowUsable,
      WorldProfile defaultProfile, WorldProfile[] dimensionProfiles,
      WorldProfile[][] overrideProfiles, AntiXrayConfig config,
      OcclusionStores occlusionStores, IntPredicate entityOcclusionTable) {
    this.codec = codec;
    this.occlusionTable = occlusionTable;
    this.entityOcclusionTable = entityOcclusionTable == null ? occlusionTable : entityOcclusionTable;
    this.layerObfuscation = layerObfuscation;
    this.missingPolicyHide = missingPolicyHide;
    this.paletteOptions = paletteOptions;
    this.belowUsable = belowUsable;
    this.occlusionStores = occlusionStores;
    this.defaultProfile = defaultProfile;
    this.dimensionProfiles = dimensionProfiles.clone();
    this.overrideProfiles = new WorldProfile[overrideProfiles.length][];
    for (int i = 0; i < overrideProfiles.length; i++) {
      this.overrideProfiles[i] = overrideProfiles[i].clone();
    }
    this.config = config;
    this.active = hasActiveProfile();
  }

  /**
   * 兼容构造：邻块缺失按「暴露」处理、不做调色板压缩、模式为 enclosed（即接入邻块快照之前的行为）。
   *
   * <p>测试专用豁免：生产装配一律走 {@link #create}（或 9 参完整构造），本构造当前仅单测在用，
   * 保留以免破坏既有测试。
   */
  public ObfuscationProcessor(ChunkCodec codec, IntPredicate occlusionTable, BitSet targets,
      int[] replacementIds, int[] cumulativeWeights, boolean layerObfuscation) {
    this(codec, occlusionTable, targets, replacementIds, cumulativeWeights, layerObfuscation, false,
        new PaletteOptions(false, false));
  }

  /**
   * 用配置 + 注册表解析出目标与伪装方块（各维度档案 + 逐世界覆盖段 + 分区伪装表，均启动期预构建）。
   * 未识别的名称会被记录并跳过。
   *
   * @return 已装配的处理器；若未解析到任何有效目标或伪装方块，{@link #isActive()} 为 false
   */
  public static ObfuscationProcessor create(ChunkCodec codec, BlockStateRegistry registry,
      AntiXrayConfig config, Logger logger, PaletteOptions paletteOptions,
      OcclusionStores occlusionStores) {
    AntiXrayConfig.Dimension[] dimensions = AntiXrayConfig.Dimension.values();
    WorldProfile[] dimensionProfiles = new WorldProfile[dimensions.length];
    for (AntiXrayConfig.Dimension dimension : dimensions) {
      // 维度整体关闭（如默认关闭的末地）→ 空档案（该维度任何方块都不伪装），但仍打印一行以便核对
      dimensionProfiles[dimension.ordinal()] = config.dimensionEnabled(dimension)
          ? WorldProfile.resolve(registry, config.dimensionEffective(dimension), logger,
              "反矿透（" + dimension.label() + "）", config.proximity().keepExposedOres())
          : WorldProfile.EMPTY;
    }
    List<AntiXrayConfig.WorldOverride> overrides = config.worldOverrides();
    WorldProfile[][] overrideProfiles = new WorldProfile[overrides.size()][dimensions.length];
    for (int i = 0; i < overrides.size(); i++) {
      for (AntiXrayConfig.Dimension dimension : dimensions) {
        // 覆盖段是最高优先级的手动出口：即便该维度整体关闭也照常解析（用户显式配置的世界应当生效）
        overrideProfiles[i][dimension.ordinal()] = WorldProfile.resolve(registry,
            config.overrideEffective(i, dimension), logger,
            "反矿透（世界覆盖 " + overrides.get(i).pattern() + " / " + dimension.label() + "）",
            config.proximity().keepExposedOres());
      }
    }

    boolean missingPolicyHide = config.neighbors().missingPolicy() == AntiXrayConfig.MissingPolicy.HIDE;
    // use-block-below（默认关）：「下方方块可用」= 非空气/非流体（注册表语义）。
    // 是否是目标方块的检查在改写循环里做（targets 位图），这里只提供空气/流体过滤器。
    IntPredicate belowUsable = state -> !(registry.isAir(state) || registry.isFluid(state));

    // 两套遮挡口径同源（同一逐状态真值：服务端 BlockData#isOccluding()）；伪装口径额外套用
    // occlusion.extra-* 覆盖，实体口径不套用。见 EntityOcclusionTable。
    // 注意：岩浆（视觉不透明、服务端 isOccluding=false）现由 OcclusionRules 的视觉口径并入遮挡表，
    // 因此这里无需再单独注入岩浆掩码——四路径（实体位图/显形位图/显形降级射线/方块补丁）自动一致。
    return new ObfuscationProcessor(codec, registry::isOccluding, config.layerObfuscation(),
        missingPolicyHide, paletteOptions, belowUsable,
        dimensionProfiles[AntiXrayConfig.Dimension.NORMAL.ordinal()], dimensionProfiles,
        overrideProfiles, config, occlusionStores, registry::isEntityOccluding);
  }

  /**
   * 参与重写字节的调色板选项指纹：{@code strict-verify} 与 {@code width-budget} 都会改变重写后的区块字节，
   * 因此必须与 {@link AntiXrayConfig#configHash()} 一起构成缓存键——否则改动 bandwidth.yml 的 palette 段后，
   * 旧缓存条目仍按原指纹命中（默认磁盘 7 天才过期），表现为「改了配置不生效」。
   *
   * <p>这两个选项在插件启用时固化进本处理器（改动需重启），故该指纹在进程内恒定、按重启后的新配置变化，
   * 正好符合「一次重启即让旧缓存失效重建」的预期。
   */
  public int paletteFingerprint() {
    return (paletteOptions.strictVerify() ? 1 : 0) | (paletteOptions.widthBudget() ? 2 : 0);
  }

  /**
   * 是否启用了异步遮挡（即是否会给区块生成遮挡位图）。
   *
   * <p>供封包链路判定「改写结果里的遮挡负载是否必须存在」：启用时若某区块的位图生成失败，
   * 其结果不得进缓存（否则该区块会长期「已伪装但永远无位图」，显形侧按「缺数据 = 遮挡」判定，
   * 玩家挖到的矿会一直显示假方块）。
   */
  public boolean occlusionEnabled() {
    return occlusionStores != null;
  }

  /**
   * 绑定改写统计容器（由封包监听器在装配时调用一次）。
   *
   * <p>未绑定时本类的计数退化为空操作——离线单测与「只做改写、不接封包链路」的场景照常工作。
   */
  public void bindStats(RewriteStats stats) {
    this.stats = stats;
  }

  /**
   * 在<b>持包线程</b>上取「该区块整列的遮挡补丁戳快照」，供 worker 建表发布时判断哪些段期间被补丁改过。
   *
   * <p><b>为什么必须在持包线程取</b>：快照取得越晚，保护窗口的起点越靠后。若等 worker 解码完再取
   * （{@code captureOcclusion} 内部当前行为），「封包生成 → 解码」这段（排队 + 区域线程 hop + 解码，
   * 常态 1~10 ms）里落库的补丁会被快照一并读入，随后发布时被「解码时刻的旧几何」覆盖
   * （该显示却多藏）。在持包路径取快照后窗口只剩「封包生成 → 持包线程」的亚毫秒级。
   *
   * <p>成本：一次 {@code long[sectionCount]} 分配 + sectionCount 次 CHM 读（主世界 24 次），
   * 只在启用异步遮挡时调用（未启用直接返回 {@code null}，零开销）。
   *
   * @return 长度 {@code sectionCount} 的数组；该世界尚无位图表时返回全 0（等价于「没有任何补丁」）；
   *         未启用遮挡建表或 {@code sectionCount <= 0} 时返回 {@code null}（worker 侧不做戳比较）
   */
  public long[] capturePatchStamps(String worldName, int chunkX, int chunkZ, int minSectionY,
      int sectionCount) {
    OcclusionStores stores = this.occlusionStores;
    if (stores == null || sectionCount <= 0) {
      return null;
    }
    OcclusionStore store = stores.lookup(worldName);
    if (store == null) {
      // 该世界还没有位图表（尚未捕获过任何区块）→ 不可能有补丁戳；全 0 与「无戳」等价，
      // 但仍返回等长数组，让发布侧走同一条比较路径（语义更单一）。
      return new long[sectionCount];
    }
    return store.patchStamps(chunkX, minSectionY, chunkZ, sectionCount);
  }

  /** 是否具备生效条件（任一维度档案或任一世界覆盖档案的目标与伪装候选都已解析）。 */
  public boolean isActive() {
    return active;
  }

  private boolean hasActiveProfile() {
    for (WorldProfile profile : dimensionProfiles) {
      if (profile.active()) {
        return true;
      }
    }
    for (WorldProfile[] perDimension : overrideProfiles) {
      for (WorldProfile profile : perDimension) {
        if (profile.active()) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * 改写一个区块（不含邻块快照，缺失策略会生效）。
   *
   * <p>测试专用豁免：生产路径走 7 参完整入口（带世界名与维度），本重载当前仅单测在用，
   * 保留以免破坏测试。
   */
  public Result rewrite(byte[] source, int sectionCount, long seed) {
    return rewrite(source, sectionCount, seed, null);
  }

  /**
   * 改写一个区块。
   *
   * @param source       封包中的原始 section 字节（不会被修改）
   * @param sectionCount 该世界的 section 数量
   * @param seed         伪装随机种子；同种子同输入必然得到同结果（缓存可安全复用）
   * @param neighbors    4 个水平邻块的贴边快照；{@code null} 表示缺失，按缺失策略处理
   * @return 改写结果；解码/重编码异常都回退为「原字节 + 空位置 + 异常摘要」（fail-open）
   *
   * <p>测试专用豁免：生产路径走 7 参完整入口（带世界名与维度），本重载当前仅单测在用，
   * 保留以免破坏测试。
   */
  public Result rewrite(byte[] source, int sectionCount, long seed, NeighborEdges neighbors) {
    return rewrite(source, sectionCount, seed, neighbors, null, 0);
  }

  /**
   * 改写一个区块（按世界取配置；维度按主世界处理，供既有调用方与旧测试使用）。
   *
   * @param worldName 区块所在世界名；{@code null} 表示用主世界档案（无逐世界覆盖）
   * @param worldMinY 该世界最低方块 Y（世界坐标系），用于把 section 内相对 Y 换算成绝对 Y
   *                  （min-y/max-y 过滤与分区伪装表都按绝对 Y 判定）
   *
   * <p>测试专用豁免：生产路径走 7 参完整入口（显式传维度），本重载当前仅单测在用，
   * 保留以免破坏测试。
   */
  public Result rewrite(byte[] source, int sectionCount, long seed, NeighborEdges neighbors,
      String worldName, int worldMinY) {
    return rewrite(source, sectionCount, seed, neighbors, worldName,
        AntiXrayConfig.Dimension.NORMAL, worldMinY);
  }

  /**
   * 7 参重载（不传区块坐标）：区块坐标仅在启用异步遮挡建表时被用到，未启用时传 0 无副作用。
   *
   * <p>测试专用豁免：既有单测走本重载；生产路径走 9 参完整入口（带区块坐标）。
   */
  public Result rewrite(byte[] source, int sectionCount, long seed, NeighborEdges neighbors,
      String worldName, AntiXrayConfig.Dimension dimension, int worldMinY) {
    return rewrite(source, sectionCount, seed, neighbors, worldName, dimension, worldMinY, 0, 0);
  }

  /**
   * 改写一个区块（完整入口：按「世界名 + 维度」取配置）。
   *
   * <p>解析优先级：{@code world-overrides}（按世界名）&gt; {@code dimensions.<维度>}。
   *
   * @param worldName 区块所在世界名；{@code null} 表示无逐世界覆盖（用维度档案）
   * @param dimension 该世界所属维度（由 {@code World#getEnvironment()} 判定，见
   *                  {@link AntiXrayConfig.Dimension#of(org.bukkit.World.Environment)}）
   * @param worldMinY 该世界最低方块 Y（世界坐标系），用于把 section 内相对 Y 换算成绝对 Y
   * @param chunkX    区块 X（仅在启用异步遮挡建表时使用；未启用时可为任意值）
   * @param chunkZ    区块 Z（同上）
   */
  public Result rewrite(byte[] source, int sectionCount, long seed, NeighborEdges neighbors,
      String worldName, AntiXrayConfig.Dimension dimension, int worldMinY, int chunkX, int chunkZ) {
    return rewrite(source, sectionCount, seed, neighbors, worldName, dimension, worldMinY, chunkX,
        chunkZ, null);
  }

  /**
   * 改写一个区块（完整入口 + 持包时刻的补丁戳快照）。
   *
   * @param occlusionStamps 持包线程取的整列补丁戳快照（见 {@link #capturePatchStamps}）；
   *                        {@code null} = 由 worker 在建表前自行取快照（旧行为，窗口更长）
   */
  public Result rewrite(byte[] source, int sectionCount, long seed, NeighborEdges neighbors,
      String worldName, AntiXrayConfig.Dimension dimension, int worldMinY, int chunkX, int chunkZ,
      long[] occlusionStamps) {
    if (!isActive() || sectionCount <= 0 || source.length == 0) {
      return new Result(source, NO_POSITIONS, null, null, null);
    }
    WorldProfile profile = profileFor(worldName, dimension == null
        ? AntiXrayConfig.Dimension.NORMAL : dimension);
    if (!profile.active()) {
      return new Result(source, NO_POSITIONS, null, null, null);
    }

    Chunk chunk;
    try {
      chunk = codec.decode(source, sectionCount);
    } catch (RuntimeException exception) {
      // 解码失败：多半是区块二进制布局与预期不符（版本/第三方改写），必须可观测，不能静默当作「无改动」
      return new Result(source, NO_POSITIONS, describe(exception), null, null);
    }

    try {
      TargetList[] targets = new TargetList[sectionCount];
      byte[] occlusion = captureOcclusion(chunk, worldName, chunkX, chunkZ, worldMinY,
          occlusionStamps, targets, profile);
      // 先按原始几何确定整列可伪装位置，再按升序写入。上下段互查时都还没有写入伪装方块。
      int eligible = selectCoveredTargets(chunk, targets, profile, neighbors);
      if (eligible == 0) {
        return new Result(source, NO_POSITIONS, null, null, occlusion);
      }

      Random random = new Random(seed);
      int[] positions = new int[eligible];
      int count = 0;
      int[] sectionBits = null;
      for (int i = 0; i < sectionCount; i++) {
        TargetList list = targets[i];
        if (list == null || list.size == 0) {
          continue;
        }
        int before = count;
        count = rewriteSection(chunk, i, worldMinY, profile, list, random, positions, count);
        if (count != before) {
          if (sectionBits == null) {
            sectionBits = new int[sectionCount];
            Arrays.fill(sectionBits, -1);
          }
          sectionBits[i] = chunk.getSection(i).bitsPerBlock();
        }
      }
      // 空回落表或窄 direct 段可能没有可表示的候选，实际改写数可以少于 eligible。
      if (count == 0) {
        return new Result(source, NO_POSITIONS, null, null, occlusion);
      }
      return new Result(chunk.finalizeOutput(), count == eligible ? positions : Arrays.copyOf(positions, count),
          null, sectionBits, occlusion);
    } catch (RuntimeException exception) {
      return new Result(source, NO_POSITIONS, describe(exception), null, null);
    } finally {
      chunk.close();
    }
  }

  /** 保持段内升序，use-block-below 读到的下方格是已经完成伪装的状态。 */
  private int rewriteSection(Chunk chunk, int sectionIndex, int worldMinY, WorldProfile profile,
      TargetList list, Random random, int[] positions, int count) {
    ChunkSection section = chunk.getSection(sectionIndex);
    int baseY = sectionIndex << 4;
    int initialBits = section.bitsPerBlock();
    int[] counts = list.counts;
    int free = remainingSlots(section, profile);
    ReplacementTable[] tables = free < 0 ? filterTables(profile, section) : profile.tables;
    ReplacementTable table = tables[0];
    int layerY = -1;
    int layerState = -1;
    int before = count;
    for (int i = 0; i < list.size; i++) {
      int index = list.values[i];
      int replacement = -1;
      if (profile.useBlockBelow) {
        int below = camouflageFromBelow(chunk, profile, baseY, index);
        if (below >= 0) {
          if (section.paletteContains(below)) {
            replacement = below;
          } else if (free > 0) {
            // 只在首次引入表外状态时扣减余量。direct 没有空位，无法表示的 id 必须回退。
            free--;
            replacement = below;
          }
        }
      }
      if (replacement < 0) {
        int y = index >>> 8;
        if (y != layerY) {
          layerY = y;
          layerState = -1;
          if (tables.length > 1) {
            table = tables[bandIndexFor(profile, worldMinY + baseY + y) + 1];
          }
        }
        if (table.ids.length == 0 || table.cumulative.length == 0) {
          continue;
        }
        if (!layerObfuscation || layerState < 0) {
          layerState = pick(table.ids, table.cumulative, random);
        }
        replacement = layerState;
      }

      if (counts != null) {
        counts[section.paletteIdFor(section.getBlockState(index))]--;
      }
      section.setBlockState(index, replacement);
      if (counts != null) {
        // grow 会按首次出现顺序重排索引，即便条目数巧合相同也必须放弃旧计数。
        if (section.bitsPerBlock() != initialBits) {
          counts = null;
        } else {
          // 同位宽只会在尾部追加。每格只写一次，追加项至少有一处引用，
          // compactPalette 会保留计数表之外的条目，原有条目则继续精确计数。
          int entry = section.paletteIdFor(replacement);
          if (entry < counts.length) {
            counts[entry]++;
          }
        }
      }
      positions[count++] = (baseY << 8) | index;
    }
    if (count != before && paletteOptions.widthBudget()) {
      try {
        section.compactPalette(paletteOptions.strictVerify(), counts);
        section.downgradePalette(paletteOptions.strictVerify());
      } catch (IllegalStateException verificationFailure) {
        // 自检失败必须整块回退，不能下发已损坏的方块序列。
        throw verificationFailure;
      } catch (RuntimeException pruneFailure) {
        // 其余裁剪失败只放弃体积优化，保留已经完成的替换。
      }
    }
    return count;
  }

  /**
   * 同步收集目标和可选的实体遮挡列。高度范围只影响伪装，实体遮挡仍需整列原始几何。
   * 建表中途失败后以空 column 重入时，只补未完成的候选段。
   */
  private void collectSections(Chunk chunk, int worldMinY, WorldProfile profile,
      TargetList[] targets, SectionOcclusion[] column) {
    IntPredicate targetTest = profile.targets::get;
    for (int i = 0; i < targets.length; i++) {
      if (targets[i] != null) {
        continue;
      }
      ChunkSection section = chunk.getSection(i);
      if (section == null || section.isEmpty()) {
        if (column != null) {
          column[i] = EmptyOcclusion.INSTANCE;
        }
        continue;
      }
      long base = (long) worldMinY + (i << 4);
      long first = Math.max(base, profile.minY);
      long last = Math.min(base + 15, profile.maxY);
      if (first > last || !section.paletteCouldContain(targetTest)) {
        if (column != null) {
          column[i] = section.buildOcclusionAndTargets(entityOcclusionTable, null, null, null);
        }
        continue;
      }
      // 只有间接调色板需要裁剪。单值段改成其他状态时一定会 grow，旧计数无效。
      int bits = section.bitsPerBlock();
      int[] counts = paletteOptions.widthBudget() && bits > 0 && bits <= 8
          ? new int[section.paletteSize()] : null;
      TargetList list = new TargetList((int) (first - base) << 8, (int) (last - base + 1) << 8, counts);
      SectionOcclusion view = section.buildOcclusionAndTargets(
          column == null ? null : entityOcclusionTable, targetTest, list, counts);
      // 成功后才登记。若谓词中途抛错，半份列表和计数都不会参与重试。
      targets[i] = list;
      if (column != null) {
        column[i] = view;
      }
    }
  }

  /**
   * 异步实体遮挡建表：把本区块各 section 的遮挡位图写入 {@link OcclusionStores}（该世界那一张表）。
   *
   * <p><b>为什么放在这里</b>：本方法运行在反矿透解码工作线程上，且此刻已拿到解码后的 {@link Chunk}
   * （逐格 stateId 可直接读）——旁路生成位图，零额外解析、零 Bukkit 访问。位图在改写<b>之前</b>采集，
   * 因此反映的是传输中的<b>真实世界几何</b>（反矿透改写矿石→石头本身也不改变遮挡性，取改写前更无歧义）。
   *
   * <p><b>覆盖性</b>：只为「会被发送给玩家的区块」建表，而这些正是玩家周围、遮挡判定有意义的区块。
   * 未被解码的区块（如内存/磁盘缓存命中的区块）查不到位图 → 射线按「不遮挡」处理
   * （fail-open：少藏不多藏）。覆盖度须由真机指标观测，属方案已明确接受的权衡。
   *
   * <p>全空气段写入 EmptyOcclusion，保留「已知不遮挡」与缺失数据的区别。
   *
   * <p><b>失败语义</b>：建表失败只意味着少一份遮挡数据（安全方向），绝不允许影响反矿透改写本身；
   * 但<b>绝不允许静默</b>：位图缺失会让显形侧按「缺数据 = 遮挡」永久藏住玩家眼前的矿，且失败结果
   * 不进缓存（每次重发都要重算），因此失败会计入 {@link RewriteStats#occlusionCaptureFailures}
   * 并打一次限流中文提示。
   */
  private byte[] captureOcclusion(Chunk chunk, String worldName, int chunkX, int chunkZ,
      int worldMinY, long[] packetThreadStamps, TargetList[] targets, WorldProfile profile) {
    OcclusionStores stores = this.occlusionStores;
    int sectionCount = chunk.getSectionCount();
    if (stores == null) {
      collectSections(chunk, worldMinY, profile, targets, null);
      return null;
    }
    RewriteStats statsRef = this.stats;
    try {
      int minSectionY = worldMinY >> 4;
      OcclusionStore store = stores.of(worldName);
      if (store == null || store.isClosed()) {
        // 世界已卸载：本趟建表作废（closed 会丢弃所有写入），等新世界的区块重新发布；
        // 返回 null = 「本次没有遮挡负载」，但不影响反矿透改写——目标仍要收集，否则整块会被跳过。
        collectSections(chunk, worldMinY, profile, targets, null);
        return null;
      }
      // 补丁戳快照优先用「持包线程」取的那份（见 capturePatchStamps）：它的窗口起点最早，
      // 只覆盖「封包生成 → 持包」的亚毫秒级；缺失或长度不符时才退回本线程现取（旧行为，窗口更长）。
      // 快照必须在建位图之前确定，否则建表期间落库的补丁会被快照一并读入、发布时被旧几何覆盖。
      long[] stamps = packetThreadStamps != null && packetThreadStamps.length >= sectionCount
          ? packetThreadStamps
          : store.patchStamps(chunkX, minSectionY, chunkZ, sectionCount);
      SectionOcclusion[] column = new SectionOcclusion[sectionCount];
      collectSections(chunk, worldMinY, profile, targets, column);
      // 先编码、后发布：encode 用普通数组读遍历位图字，而 restoreColumn 一旦执行，这批位图就对
      // 封包线程的方块补丁（setBlockOccluding，opaque 写）可见——两者对同一 long[] 构成数据竞争，
      // 且会把「发布瞬间之后才落下的补丁」漏在编码结果外（该结果会随磁盘缓存持久化，日后回灌
      // 时把陈旧遮挡位写回活表，方向是「该显示却多藏」）。编码时 column 仍是本线程私有对象，
      // 任何其它线程都碰不到，竞争窗口结构上消失，且零额外开销。
      byte[] payload = OcclusionPayload.encode(column);
      int skipped = store.restoreColumn(chunkX, minSectionY, chunkZ, column, stamps);
      if (skipped > 0 && statsRef != null) {
        // 跳过段数持续偏高 = 建表期间方块变更很频繁（补丁被保住，方向安全，但说明发布窗口值得关注）
        statsRef.occlusionPublishSkipped.add(skipped);
      }
      return payload;
    } catch (RuntimeException | LinkageError failure) {
      // 建表失败不影响反矿透改写（fail-open），但必须留痕（见方法注释的「失败语义」）：
      // 只吞 RuntimeException 与 LinkageError（类/链接层面的不兼容），不吞 OOM 等真正的 Error。
      // 失败可能发生在目标收集途中：已登记的列表是完整的，未登记的必须补一遍——否则该段会被
      // 当作「无目标」跳过，矿原样下发给透视端（比没有位图严重得多）。
      // 补收集再失败就放弃整个区块（上抛由 rewrite 兜底为原字节）：宁可本区块不改写，也不能漏矿。
      try {
        collectSections(chunk, worldMinY, profile, targets, null);
      } catch (RuntimeException | LinkageError fallbackFailure) {
        throw new IllegalStateException("遮挡建表失败后目标收集仍失败，放弃本区块改写", fallbackFailure);
      }
      if (statsRef != null) {
        statsRef.occlusionCaptureFailures.increment();
      }
      if (CAPTURE_FAILURE_WARNED.compareAndSet(false, true)) {
        LOGGER.log(Level.WARNING, "遮挡建表失败（该区块没有位图：显形侧按「缺数据 = 遮挡」判定，"
            + "玩家挖到的矿可能一直显示假方块；且失败结果不进缓存、每次重发都会重算）。"
            + "本条只提示一次，此后请以 /mikuxraynet status 的「遮挡建表失败」计数为准", failure);
      }
      return null;
    }
  }

  /**
   * 从缓存负载恢复整列遮挡数据（<b>缓存命中路径</b>调用）：<b>只补活表里缺失的段</b>。
   *
   * <p>方案 b 的关键：遮挡位图只在解码时生成，而内存/磁盘缓存命中不会解码 → 若不随负载持久化，
   * 命中区块就永远没有遮挡数据（实体不再被隐藏）。这里把负载解回整列，并把活表里缺失的段补进去。
   *
   * <p><b>只补缺失、绝不覆盖已有段</b>：
   * <ul>
   *   <li>已有段可能已被更晚的方块补丁原地改写过，用旧负载覆盖会把补丁抹掉（该显示却多藏）；</li>
   *   <li>也不能用「首个 section 存在 ⇒ 整列存在」这种列级探针：补丁只建出单段时会把整列误判为
   *       已存在，其余段永久缺失（显形侧「缺数据 = 遮挡」→ 该区块的矿永不显形）。</li>
   * </ul>
   * 逐段判断既不需要任何快照/探针，也自然解决上面两种失真。
   *
   * <p>任何异常 / 畸形负载 / 未启用该功能都静默跳过（fail-open：拿不到位图 = 不遮挡 = 少藏不多藏）。
   *
   * @param occlusion  {@code Result#occlusion()} 或磁盘负载里的遮挡字节；{@code null} 表示无
   * @param worldName  该区块所属世界名（两侧口径一致的关键，见 {@link OcclusionStores}）
   * @param chunkX     区块 X
   * @param minSectionY 该世界最低 section 序号（= 世界最低方块 Y &gt;&gt; 4）
   * @param chunkZ     区块 Z
   */
  public void restoreOcclusion(byte[] occlusion, String worldName, int chunkX, int minSectionY,
      int chunkZ) {
    OcclusionStores stores = this.occlusionStores;
    if (stores == null || occlusion == null) {
      return;
    }
    try {
      OcclusionStore store = stores.of(worldName);
      if (store == null) {
        return; // 世界已卸载且尚未重新加载：丢弃本次恢复（墓碑见 OcclusionStores#of）
      }
      // 活表已完整（稳态下几乎总是）时直接返回：整列解码每位图段要复制 512 B，
      // 主世界十几段就是每次命中约 6~10 KB 的分配，而这些数据随后会被逐段丢弃。
      int sectionCount = OcclusionPayload.sectionCount(occlusion);
      if (sectionCount <= 0
          || !store.hasMissingSection(chunkX, minSectionY, chunkZ, sectionCount)) {
        return;
      }
      SectionOcclusion[] column = OcclusionPayload.decode(occlusion);
      if (column == null) {
        return;
      }
      store.restoreMissingColumn(chunkX, minSectionY, chunkZ, column);
    } catch (RuntimeException | LinkageError ignored) {
      // fail-open：恢复失败只意味着少一份遮挡数据。
      // 只吞 RuntimeException / LinkageError，不吞 OOM 等 Error（与 captureOcclusion 同口径）。
    }
  }

  /**
   * 全列尚未写入，所有面都能读到原始状态。按原顺序就地压紧列表，避免额外的整段快照和改写日志。
   * 密集段只为自己建位图，跨段面直接查邻段原方块。实体位图可能已被补丁更新，且不含伪装覆盖规则。
   */
  private int selectCoveredTargets(Chunk chunk, TargetList[] targets, WorldProfile profile,
      NeighborEdges neighbors) {
    int total = 0;
    boolean checkFaces = profile.requiresFaces();
    for (int i = 0; i < targets.length; i++) {
      TargetList list = targets[i];
      if (list == null || list.size == 0) {
        continue;
      }
      if (checkFaces) {
        ChunkSection section = chunk.getSection(i);
        SectionOcclusion view = null;
        int kept = 0;
        for (int j = 0; j < list.size; j++) {
          int index = list.values[j];
          if (!profile.obfuscateAll || profile.keepExposedTargets.get(section.getBlockState(index))) {
            if (view == null && list.size >= BITMAP_FACE_MIN_TARGETS) {
              view = section.buildOcclusionAndTargets(occlusionTable, null, null, null);
            }
            if (!isFullyOccluded(chunk, i, view, index, neighbors)) {
              continue;
            }
          }
          list.values[kept++] = index;
        }
        list.size = kept;
      }
      total += list.size;
    }
    return total;
  }

  /**
   * 仅在生效档案需要六面判定时抓邻块快照，包括 enclosed 模式及 all 模式中需保留露面的矿物。
   *
   * <p>档案在启动期固化（{@code mode} 与隐藏方块表一样不在热重载范围内），因此本判定是稳定的。
   *
   * @param worldName 世界名；{@code null} 表示按维度档案判定（不看逐世界覆盖）
   */
  public boolean needsNeighbors(String worldName, AntiXrayConfig.Dimension dimension) {
    WorldProfile profile = profileFor(worldName,
        dimension == null ? AntiXrayConfig.Dimension.NORMAL : dimension);
    return profile.active() && profile.requiresFaces();
  }

  private WorldProfile profileFor(String worldName, AntiXrayConfig.Dimension dimension) {
    int d = dimension.ordinal();
    // 名称索引由配置持有。未命中和显式空档案必须区分，后者禁用该世界。
    int index = config == null || overrideProfiles.length == 0 || worldName == null
        ? -1 : config.matchOverride(worldName);
    return index < 0 ? dimensionProfiles[d] : overrideProfiles[index][d];
  }

  /**
   * 扣除所有表合计引入的新状态后，留给下方取材的空位。负值表示需要逐表过滤。
   * 直接格式不能 grow，即使关闭位宽预算也必须以声明位宽过滤，否则写入会截断状态 id。
   */
  private int remainingSlots(ChunkSection section, WorldProfile profile) {
    int bits = section.bitsPerBlock();
    if (bits <= 8 && !paletteOptions.widthBudget()) {
      return Integer.MAX_VALUE;
    }
    int free = bits > 8 ? 0 : (1 << bits) - section.paletteSize();
    for (int id : profile.distinctReplacements) {
      if (!section.paletteContains(id) && --free < 0) {
        break;
      }
    }
    return free;
  }

  /** 只复制发生变化的表，避免污染同一档案的其它段或并发改写。 */
  private static ReplacementTable[] filterTables(WorldProfile profile, ChunkSection section) {
    ReplacementTable[] tables = profile.tables;
    for (int i = 0; i < tables.length; i++) {
      ReplacementTable filtered = filterTable(tables[i], section);
      if (filtered != tables[i]) {
        if (tables == profile.tables) {
          tables = tables.clone();
        }
        tables[i] = filtered;
      }
    }
    return tables;
  }

  private static ReplacementTable filterTable(ReplacementTable table, ChunkSection section) {
    int[] ids = table.ids;
    int[] cum = table.cumulative;
    int kept = 0;
    for (int id : ids) {
      if (section.paletteContains(id)) {
        kept++;
      }
    }
    if (kept == ids.length) {
      return table;
    }
    if (kept == 0) {
      // 间接调色板没有可用候选时允许 grow；direct 只能跳过该格。
      return section.bitsPerBlock() > 8 ? ReplacementTable.EMPTY : table;
    }
    int[] outIds = new int[kept];
    int[] outCum = new int[kept];
    int n = 0;
    int running = 0;
    for (int i = 0; i < ids.length; i++) {
      if (section.paletteContains(ids[i])) {
        running += cum[i] - (i == 0 ? 0 : cum[i - 1]);
        outIds[n] = ids[i];
        outCum[n++] = running;
      }
    }
    if (running == 0) {
      // 饱和前缀被全部过滤时，剩余正权重已无法从相邻累计值恢复。
      // 在可表示候选中等权抽取，避免 nextInt(0) 导致整区块放行。
      for (int i = 0; i < kept; i++) {
        outCum[i] = i + 1;
      }
    }
    return new ReplacementTable(outIds, outCum);
  }

  /**
   * 返回覆盖该绝对高度的第一个 band 下标（声明序优先，P0-3 语义）。
   *
   * @return band 下标；无覆盖返回 {@code -1}（回落 {@code replacement-weights}）
   */
  private static int bandIndexFor(WorldProfile profile, int blockY) {
    for (int b = 0; b < profile.bandMinY.length; b++) {
      if (blockY >= profile.bandMinY[b] && blockY <= profile.bandMaxY[b]) {
        return b;
      }
    }
    return -1;
  }

  /** 按累计权重随机挑选一个伪装方块状态 id（表来自 profile 预构建或本 section 的预算筛选结果）。
   * 包级可见，便于离线单测验证「饱和累计权重下绝不因 nextInt(负数) 抛异常」。 */
  static int pick(int[] ids, int[] cum, Random random) {
    int roll = random.nextInt(cum[cum.length - 1]);
    for (int i = 0; i < cum.length; i++) {
      if (roll < cum[i]) {
        return ids[i];
      }
    }
    return ids[ids.length - 1];
  }

  /**
   * 只做「解码侧统计」的诊断：section 数、出现过的方块状态种类数、命中目标方块的个数。
   *
   * <p><b>用途</b>：供「首次改写诊断」一次性日志区分两种失效——①解码出的状态 id 与目标 id 不匹配
   * （目标命中数 = 0，即 {@code shouldObfuscate} 恒为 false）；②匹配与替换都正常但写回没生效。
   * 因此本方法只回答「解码到底看到了什么」：不做遮挡判定、不改写任何字节。
   *
   * <p><b>开销</b>：会完整解码一次区块并遍历全部 4096×N 个方块状态，只允许在一次性诊断路径上调用，
   * 绝不得进入封包热路径。
   *
   * <p>本重载固定用 {@link #defaultProfile}（无逐世界覆盖）统计，供无世界上下文的调用方与单测使用；
   * 运行期诊断应走 {@link #diagnose(byte[], int, String, AntiXrayConfig.Dimension)}，按世界取实际档案。
   *
   * @return 诊断结果；区块解码失败（布局与预期不符）时返回 {@code null}
   */
  public Diagnostic diagnose(byte[] source, int sectionCount) {
    return diagnose(source, sectionCount, defaultProfile);
  }

  /**
   * 诊断（按「世界名 + 维度」取实际档案）。
   *
   * <p><b>为什么要带 worldName/dimension</b>：目标方块命中数必须按该世界实际生效的档案统计，
   * 否则配置了 {@code world-overrides} 的世界（例如覆盖段新增/改动了目标方块）会按默认档案误判，
   * 给出误导性的「命中目标方块 0 个」。解析优先级与改写路径完全一致（{@code world-overrides} &gt;
   * {@code dimensions.<维度>}）。
   *
   * @param worldName 区块所在世界名；{@code null} 表示用默认档案（无逐世界覆盖）
   * @param dimension 该世界所属维度；{@code null} 视为主世界
   */
  public Diagnostic diagnose(byte[] source, int sectionCount, String worldName,
      AntiXrayConfig.Dimension dimension) {
    WorldProfile profile = profileFor(worldName, dimension == null
        ? AntiXrayConfig.Dimension.NORMAL : dimension);
    return diagnose(source, sectionCount, profile);
  }

  /**
   * 诊断实现（用给定档案统计）。
   *
   * @return 诊断结果；区块解码失败（布局与预期不符）时返回 {@code null}
   */
  private Diagnostic diagnose(byte[] source, int sectionCount, WorldProfile profile) {
    if (source == null || source.length == 0 || sectionCount <= 0) {
      return new Diagnostic(0, 0, 0);
    }

    Chunk chunk;
    try {
      chunk = codec.decode(source, sectionCount);
    } catch (RuntimeException exception) {
      return null;
    }

    try {
      BitSet seen = new BitSet();
      int targetMatches = 0;
      for (int sectionIndex = 0; sectionIndex < chunk.getSectionCount(); sectionIndex++) {
        ChunkSection section = chunk.getSection(sectionIndex);
        if (section == null) {
          continue;
        }
        for (int state : section.readAllBlockStates()) {
          seen.set(state);
          if (profile.targets.get(state)) {
            targetMatches++;
          }
        }
      }
      return new Diagnostic(chunk.getSectionCount(), seen.cardinality(), targetMatches);
    } catch (RuntimeException exception) {
      return null;
    } finally {
      chunk.close();
    }
  }

  /** 异常摘要（供可观测的告警日志使用；不含堆栈，避免刷屏）。 */
  private static String describe(Throwable throwable) {
    String message = throwable.getMessage();
    return message == null || message.isBlank()
        ? throwable.getClass().getSimpleName()
        : throwable.getClass().getSimpleName() + ": " + message;
  }

  /** 六面只查改写前的方块。y 为区块内相对高度，世界上下界之外始终暴露。 */
  private boolean isFullyOccluded(Chunk chunk, int sectionIndex, SectionOcclusion view,
      int index, NeighborEdges neighbors) {
    int x = index & 15;
    int z = index >>> 4 & 15;
    int y = (sectionIndex << 4) | (index >>> 8);
    return isOccluding(chunk, sectionIndex, view, y + 1, x, z, neighbors)
        && isOccluding(chunk, sectionIndex, view, y - 1, x, z, neighbors)
        && isOccluding(chunk, sectionIndex, view, y, x + 1, z, neighbors)
        && isOccluding(chunk, sectionIndex, view, y, x - 1, z, neighbors)
        && isOccluding(chunk, sectionIndex, view, y, x, z + 1, neighbors)
        && isOccluding(chunk, sectionIndex, view, y, x, z - 1, neighbors);
  }

  private boolean isOccluding(Chunk chunk, int currentSection, SectionOcclusion view,
      int y, int x, int z, NeighborEdges neighbors) {
    int sectionIndex = y >> 4;
    if (sectionIndex < 0 || sectionIndex >= chunk.getSectionCount()) {
      return false;
    }
    if (x < 0 || x > 15 || z < 0 || z > 15) {
      return neighborOccluding(neighbors, x, y, z);
    }
    if (view != null && currentSection == sectionIndex) {
      return view.isOccludingLocal(x, y & 15, z);
    }
    ChunkSection section = chunk.getSection(sectionIndex);
    return section != null && occlusionTable.test(section.getBlockState(SectionOcclusion.packLocal(x, y, z)));
  }

  /** 越出本区块的相邻方块是否遮挡；邻块快照缺失时按配置策略处理。 */
  private boolean neighborOccluding(NeighborEdges neighbors, int x, int y, int z) {
    if (neighbors != null) {
      NeighborEdges.Side side;
      int localOther;
      if (x < 0) {
        side = NeighborEdges.Side.X_MINUS;
        localOther = z;
      } else if (x > 15) {
        side = NeighborEdges.Side.X_PLUS;
        localOther = z;
      } else if (z < 0) {
        side = NeighborEdges.Side.Z_MINUS;
        localOther = x;
      } else if (z > 15) {
        side = NeighborEdges.Side.Z_PLUS;
        localOther = x;
      } else {
        return false;
      }

      int state = neighbors.occluding(side, y, localOther);
      if (state != NeighborEdges.MISSING) {
        return state == 1;
      }
    }

    return missingPolicyHide;
  }

  /**
   * use-block-below（P2-6a）：取「下方紧邻方块」当伪装方块；不可用时返回 -1（退回既有策略）。
   *
   * <p><b>跨 section 读取</b>：y-1 可能在邻 section（当前 section 的 localY=0 时），读取在
   * {@link Chunk} 内完成（纯数据操作，section 顺序遍历保证下方 section 已处理完），不触碰 Bukkit。
   *
   * <p><b>为什么不会泄露真实矿物</b>：遍历按「section 升序 → 段内 index 升序」，下方方块（y 更小）
   * 一定先于当前方块处理——若下方是目标方块且已被伪装，读到的是伪装结果（伪装自然向上延续）；
   * 若下方是目标方块但<b>未被伪装</b>（enclosed 模式下暴露的矿），本方法显式拒绝复制目标状态，
   * 绝不把「真矿」当伪装方块写上去（不漏伪装红线）。目标判定用<b>当前世界的档案</b>
   * {@code profile.targets}——逐世界覆盖段新增的目标方块同样受保护（P0-2 × P2-6a 交叉）。
   *
   * <p><b>与位宽预算的关系</b>：下方方块状态可能不在本 section 调色板内（跨 section 读取）——
   * 引入它会新增调色板条目、有升位风险，是否放行由调用方按「候选表占用后的剩余空位」判定
   * （见 rewriteSection 循环），本方法只负责取值与可用性过滤。
   *
   * <p><b>可用性</b>：下方为空气/流体（无 section、越出世界下界同理）时不可用——
   * 用 {@code belowUsable} 过滤器判定（未提供时退回遮挡表判定，同样排除空气与流体）。
   *
   * @return 可用的伪装状态 id；不可用返回 -1
   */
  private int camouflageFromBelow(Chunk chunk, WorldProfile profile, int baseY, int index) {
    int localY = index >> 8 & 15;
    int belowState;
    if (localY > 0) {
      belowState = chunk.getSection(baseY >> 4).getBlockState(index - 256);
    } else {
      int belowSection = (baseY >> 4) - 1;
      if (belowSection < 0) {
        return -1;
      }
      ChunkSection section = chunk.getSection(belowSection);
      if (section == null) {
        return -1; // 全空气/缺失的 section：下方是空气，不可用
      }
      belowState = section.getBlockState((15 << 8) | (index & 0xFF));
    }
    if (belowState < 0 || profile.targets.get(belowState)) {
      return -1;
    }
    boolean usable = belowUsable != null
        ? belowUsable.test(belowState)
        : occlusionTable.test(belowState);
    return usable ? belowState : -1;
  }
}
