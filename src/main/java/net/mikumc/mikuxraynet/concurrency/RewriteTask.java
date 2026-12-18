package net.mikumc.mikuxraynet.concurrency;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.mikumc.mikuxraynet.config.AntiXrayConfig;
import net.mikumc.mikuxraynet.util.Constants;

/**
 * 单个区块封包的改写任务：只承载「基本类型 / 不可变标识 + 世界名 + 维度」与放行状态机，
 * 不持有任何 Bukkit / 封包对象。
 *
 * <p>放行（{@code signalOnce()}）必须恰好一次：重复放行会让客户端卡在加载界面，漏放行则永久卡包。
 * 写入者与超时回调共用一个状态。只有首次将状态推进至 DONE 的线程能放行。
 */
public final class RewriteTask {

  private static final int GATE_OPEN = 0;
  private static final int GATE_WRITING = 1;
  private static final int GATE_DONE = 2;

  private static final Logger LOGGER = Logger.getLogger("MikuXrayNet");
  /** 放行动作失败提示计数：同类最多提示 {@link Constants#MAX_ERROR_LOGS} 次后静默。 */
  private static final AtomicInteger DELIVERY_FAILURE_LOGS = new AtomicInteger();

  private final int chunkX;
  private final int chunkZ;
  private final String worldName;
  /** 该世界所属维度（网络线程读 {@code World#getEnvironment()} 后传入；工作线程不碰 Bukkit）。 */
  private final AntiXrayConfig.Dimension dimension;
  private final int minHeight;
  private final int sectionCount;
  private final long deadlineNanos;
  private final Runnable delivery;
  /**
   * 持包时刻取的「整列遮挡补丁戳快照」；{@code null} = 未启用遮挡建表 / 未接线。
   *
   * <p><b>为什么由任务携带</b>：建表（captureOcclusion）在 worker 解码之后才取快照的话，
   * 「封包生成 → 解码」这段（排队 + 区域线程 hop + 解码，常态 1~10 ms）里落库的方块补丁会被
   * 快照一并读入，随后发布时被「解码时刻的旧几何」覆盖（该显示却多藏）。把快照提前到持包线程、
   * 随任务传给 worker，可把保护窗口收窄到只剩「封包生成 → 持包线程」的亚毫秒级。
   *
   * <p>数组只在持包线程创建、之后只读，工作线程读取无需同步。
   */
  private final long[] occlusionStamps;

  private final AtomicInteger gate = new AtomicInteger(GATE_OPEN);

  /**
   * 兼容构造：维度按主世界处理（供旧调用方与既有测试使用）。
   *
   * <p>测试专用豁免：生产路径一律调 8 参完整构造（显式传维度），本构造当前仅单测在用，
   * 保留以免破坏测试。
   *
   * @param minHeight    该世界最低建筑高度，用于与封包中绝对 Y 坐标的方块实体对齐
   * @param sectionCount 该世界的 section 数量（高度 / 16）
   * @param timeoutMillis 处理超时（毫秒）
   * @param delivery     放行动作（通常是 ProtocolLib 的 {@code signalPacketTransmission}）
   */
  public RewriteTask(int chunkX, int chunkZ, String worldName, int minHeight,
      int sectionCount, long timeoutMillis, Runnable delivery) {
    this(chunkX, chunkZ, worldName, AntiXrayConfig.Dimension.NORMAL, minHeight, sectionCount,
        timeoutMillis, delivery, null);
  }

  /**
   * 完整构造：额外携带「持包时刻的遮挡补丁戳快照」（见 {@link #occlusionStamps()}）。
   *
   * @param occlusionStamps 持包线程取的整列戳快照；{@code null} 表示未启用遮挡建表（worker 侧自行取）
   */
  public RewriteTask(int chunkX, int chunkZ, String worldName, AntiXrayConfig.Dimension dimension,
      int minHeight, int sectionCount, long timeoutMillis, Runnable delivery,
      long[] occlusionStamps) {
    // 构造期快速失败：delivery 为空时唯一的放行动作会在首个 signalOnce() 里抛 NPE，异常路径一旦
    // 被上层吞掉，该封包就永久无人放行（卡包）。宁可在此立刻暴露编程错误，也不留一个「看似正常、
    // 实则永不放行」的任务。生产路径始终传入非空 lambda，故该分支不会在正常运行中触发。
    if (delivery == null) {
      throw new IllegalArgumentException("delivery 放行动作不能为 null：缺失会导致封包永久无人放行");
    }
    this.chunkX = chunkX;
    this.chunkZ = chunkZ;
    this.worldName = worldName;
    this.dimension = dimension == null ? AntiXrayConfig.Dimension.NORMAL : dimension;
    this.minHeight = minHeight;
    this.sectionCount = sectionCount;
    this.deadlineNanos = System.nanoTime() + timeoutMillis * 1_000_000L;
    this.delivery = delivery;
    this.occlusionStamps = occlusionStamps == null || occlusionStamps.length == 0
        ? null : occlusionStamps;
  }

  public int chunkX() {
    return chunkX;
  }

  public int chunkZ() {
    return chunkZ;
  }

  public String worldName() {
    return worldName;
  }

  /** 该世界所属维度（配置分段依据）。 */
  public AntiXrayConfig.Dimension dimension() {
    return dimension;
  }

  public int minHeight() {
    return minHeight;
  }

  public int sectionCount() {
    return sectionCount;
  }

  /**
   * 持包时刻取的「整列遮挡补丁戳快照」（长度 = 该世界 section 数）；{@code null} = 未启用遮挡建表。
   *
   * <p>只读数组：由持包线程创建后不再修改，工作线程直接读取即可。
   */
  public long[] occlusionStamps() {
    return occlusionStamps;
  }

  /** 纯计算可跳过已被看门狗或停用路径放行的任务。 */
  public boolean isOpen() {
    return gate.get() == GATE_OPEN;
  }

  /** 是否已超过处理时限。 */
  public boolean expired() {
    return System.nanoTime() - deadlineNanos > 0L;
  }

  /**
   * 尝试取得写入权。
   *
   * @return {@code false} 表示该任务已被看门狗超时放行，调用方必须放弃改写（原包已放行）
   */
  public boolean tryBeginWrite() {
    return gate.compareAndSet(GATE_OPEN, GATE_WRITING);
  }

  /** 写入者收尾或尚未入池时直接放行。超时与停服只能调用 releaseOnTimeout。 */
  public void signalOnce() {
    if (gate.getAndSet(GATE_DONE) != GATE_DONE) {
      deliver();
    }
  }

  /** 仅允许在取得写入权之前抢占，返回值用于统计实际超时。 */
  public boolean releaseOnTimeout() {
    if (!gate.compareAndSet(GATE_OPEN, GATE_DONE)) {
      return false;
    }
    deliver();
    return true;
  }

  private void deliver() {
    try {
      delivery.run();
    } catch (Throwable throwable) {
      if (DELIVERY_FAILURE_LOGS.incrementAndGet() <= Constants.MAX_ERROR_LOGS) {
        LOGGER.log(Level.WARNING, "区块封包放行动作失败（该包可能未被放行，多为连接已销毁）"
            + "（同类错误最多提示 " + Constants.MAX_ERROR_LOGS + " 次）", throwable);
      }
    }
  }
}
