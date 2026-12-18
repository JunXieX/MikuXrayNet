package net.mikumc.mikuxraynet.cache;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.logging.Logger;
import net.mikumc.mikuxraynet.config.AntiXrayConfig;

/**
 * 单个区域缓存文件（{@code r.<regionX>.<regionZ>.b_linear}）的读写句柄，格式见 {@link BufferedLinearV3Format}。
 *
 * <p><b>线程纪律</b>：磁盘线程串行修改句柄。整文件压缩期间由压缩线程独占，
 * 交付前置 {@link #compacting}，结果回到磁盘线程后才解除，期间读写、关闭和计数全部避让。
 *
 * <p><b>内存纪律</b>：bucket 按需（懒）加载，并用一个受 {@code bucketCacheSize} 限制的 LRU 持有
 * 已加载槽位；被淘汰的脏 bucket 会先落盘再释放，因此内存占用有界且不会丢写入。
 * 类本身只持有文件路径与字节数据，不持有 World / Chunk / Player 引用。
 *
 * <p><b>落盘时机</b>：{@link #put} 只改内存并标脏；真正写盘发生在 {@link #flushDirty()}（由维护任务、
 * 显式 flush、世界卸载与关闭触发）。这是为了把「每条区块包都重压缩一个 bucket」的高开销摊薄。
 *
 * <p><b>fail-open</b>：读路径遇到任何结构损坏都退化为「未命中」（单个槽位损坏只丢该槽位）；
 * 写路径失败由调用方降级为纯内存缓存。
 */
final class RegionFile implements AutoCloseable {

  private static final Logger LOGGER = Logger.getLogger(RegionFile.class.getName());

  /** 「未取得文件锁」的 WARN 只打一次（多文件被占用时不刷屏）。 */
  private static final AtomicBoolean LOCK_WARNING = new AtomicBoolean();

  /**
   * 「锁被同一 JVM 内的旧实例持有」的 WARN 只打一次（与 {@link #LOCK_WARNING} 分开，两种成因各自只提示一次）。
   */
  private static final AtomicBoolean SELF_HELD_WARNING = new AtomicBoolean();

  /** 「结构损坏已就地重建」的 WARN 只打一次（重建会持续发生，逐次打会刷屏；次数见 stats().errors）。 */
  private static final AtomicBoolean CORRUPT_REBUILD_WARNING = new AtomicBoolean();

  /**
   * 「压缩预算不足、本次压缩已跳过」的 WARN 只打一次。
   *
   * <p>该状态会随每轮维护复现（垃圾占比仍在阈值以上，文件仍被选中），逐轮打印会把日志刷满；
   * 一次性提示足以让服主知道「有文件因预算上限没被回收」，并据此调整配置或清理文件。
   */
  private static final AtomicBoolean COMPACT_BUDGET_WARNING = new AtomicBoolean();

  /**
   * 桶头声明的 {@code rawLength} 相对<b>整文件大小</b>的许可倍数上限。
   *
   * <p><b>为什么要这道闸</b>：{@code rawLength} 直接来自（可能损坏/被篡改的）文件，解压会按它先分配原始
   * 缓冲区。单靠 {@link BufferedLinearV3Format#MAX_RAW_SIZE} 与「压缩比」闸门仍留有一个洞：压缩长度
   * 约 32 KB 的记录恰好能声明到约 32 MiB raw（受 MAX_RAW_SIZE 封顶）通过压缩比检查，上百条这样的记录
   * 叠加即在压缩回收/首次计数时形成可观的分配量。用一个与文件实际大小挂钩的钳制即可堵住它——
   * 记录占文件字节数很小，却声明出远超文件的原始长度，只可能是伪造头。
   *
   * <p><b>为什么取 1024</b>：真实负载里「单桶原始长度 / 整文件字节」远小于 100（区块负载压缩比通常个位数
   * 到几十；即便单个高重复桶，其原始长度也不会超过整文件的千倍），1024 留足 >10 倍余量、绝不误伤合法桶；
   * 同时它远小于 8192，可把上述「32 KB 声明 32 MiB」的伪造头直接拒之门外（该类伪造需要 8192 倍）。
   */
  private static final long MAX_RAW_LENGTH_RATIO = 1024L;

  /**
   * 单次 {@link #compact} 允许累计解压的原始字节<b>保底预算</b>（256 MiB）。
   *
   * <p>压缩逐槽解压并写入临时文件。累计预算限制单轮工作量，避免异常文件持续占用压缩线程。
   */
  private static final long MAX_COMPACT_TOTAL_RAW_FLOOR = 256L * 1024 * 1024;

  /**
   * 压缩预算相对「单文件上限」预留的余量（256 MiB）。
   *
   * <p>预算比的是<b>解压后的原始字节</b>，而 {@code max-file-size-mb} 限制的是<b>落盘（压缩后）字节</b>；
   * 同一份数据的原始量通常大于落盘量，故预算要比单文件上限再宽一些，否则「文件还没到上限」就先被预算
   * 挡下，垃圾依旧得不到回收。
   */
  private static final long MAX_COMPACT_TOTAL_RAW_MARGIN = 256L * 1024 * 1024;

  /**
   * 压缩预算的<b>硬上限</b>（2 GiB）。
   *
   * <p>预算随配置放大，但内存不能被配置无限放大：无论 {@code max-file-size-mb} 怎么调，一次压缩允许
   * 解压的原始量都不超过此值。超限即<b>放弃本次压缩</b>（不抛异常、不关句柄、不丢脏数据，见
   * {@link #compact}），文件暂时不回收，但缓存读写与数据完整性不受影响。
   */
  private static final long MAX_COMPACT_TOTAL_RAW_HARD_CAP = 2L * 1024 * 1024 * 1024;

  /**
   * 单次 {@link #compact} 允许累计解压的原始字节上限。
   *
   * <p><b>为什么不再固定 256 MiB</b>：固定值低于 {@code disk-cache.max-file-size-mb} 的合法上限
   * （1024 MB）。区域文件的活动数据一旦超过这个固定值，压缩必然超预算 → 旧实现直接抛异常 → 调用方
   * （{@code DiskCacheStore#finishCompact}）关闭句柄并丢弃脏数据，而垃圾一条也没回收，于是每 30 秒
   * 再解压一遍再失败，文件永远回收不掉。预算因此改为<b>从配置派生</b>：以配置允许的最大单文件字节为
   * 基准再加余量，保证任何合法配置下「单文件达到上限」时压缩都不会因预算被跳过。
   *
   * <p><b>为什么取配置的安全上限而不是运行期值</b>：本类的 {@code open} 只接收 {@code bucketCacheSize}，
   * 运行期的 {@code maxFileSizeBytes} 在 {@code DiskCacheStore} 手里；为透传它而改构造/打开签名会波及
   * 另一个类，超出本次修复范围。取「配置允许的最大值」是保守方向：配置调小时预算更宽，只会让极端文件
   * 也能被压缩，绝不会误伤正常文件；真正的内存护栏是 {@link #MAX_COMPACT_TOTAL_RAW_HARD_CAP}。
   */
  private static final long MAX_COMPACT_TOTAL_RAW = Math.min(MAX_COMPACT_TOTAL_RAW_HARD_CAP,
      Math.max(MAX_COMPACT_TOTAL_RAW_FLOOR,
          AntiXrayConfig.DISK_CACHE_MAX_FILE_SIZE_MB_MAX * 1024L * 1024L
              + MAX_COMPACT_TOTAL_RAW_MARGIN));

  /**
   * 单次 {@link #flushDirty(int)} 最多落盘的记录条数（落盘分批预算）。
   *
   * <p><b>为什么要有预算</b>：一条记录 = 整条 bucket 重编码 + zstd 压缩 + append，量级 0.1~0.5 ms；
   * 维护周期（默认 30 s）之间累积的脏记录可达数百~上千条（BUCKET_SIZE=1 时每个被改写区块一条），
   * 一次性写完会把唯一的磁盘线程占住 100~500 ms，而读取预算只有 50 ms——期间所有磁盘读取都会超时
   * 记未命中，上层回退整块重写（最贵路径），表现为周期性命中率骤降与 CPU 抖动。取 32 约合 3~16 ms，
   * 给读预算留足余量；余量由调用方续排（见 {@code DiskCacheStore#flushHandle}）。
   */
  static final int FLUSH_BATCH_RECORDS = 32;

  /** 条目的保留判定（用于压缩回收时丢弃过期/旧代次条目）。 */
  @FunctionalInterface
  interface EntryFilter {
    boolean keep(int chunkIndex, BufferedLinearV3Format.Entry entry);
  }

  private final Path path;
  private final int hashSeed;
  private final int bucketCacheSize;
  /**
   * 本文件使用的压缩方案字节（文件头偏移 9）。<b>读取与写入都只用它</b>：读取据此选解压器，
   * 写入（{@link #flushBucket} / {@link #compact}）也传它去压缩 —— 绝不用全局
   * {@code currentCompression()}，否则既有 Deflate 文件在 zstd 可用后追加写会写出 zstd 数据、
   * 头部却仍是 0x01，读回整桶当空、刚写入的条目静默丢失。
   * 仅在「创建新文件」与「声明方案不可用时的整文件迁移」时改写。
   */
  private byte compression;
  private final long[] positions = new long[BufferedLinearV3Format.BUCKET_COUNT];
  private final long[] bucketSizes = new long[BufferedLinearV3Format.BUCKET_COUNT];
  private final BufferedLinearV3Format.Entry[][] slots =
      new BufferedLinearV3Format.Entry[BufferedLinearV3Format.BUCKET_COUNT][];
  private final boolean[] dirty = new boolean[BufferedLinearV3Format.BUCKET_COUNT];
  // 0x06 每槽一条记录。仅文件拥有线程写，提交线程在满额时用它跳过新槽的编码。
  private final AtomicLongArray occupied =
      new AtomicLongArray((BufferedLinearV3Format.BUCKET_COUNT + 63) >>> 6);
  // 未配置单文件限额时不建表；已落盘的槽位在脏标记清除时同步归还额度。
  private long[] pendingBucketBytes;
  private long pendingBytes;

  /** 已加载 bucket 的 LRU（accessOrder=true，值恒为 FALSE，仅借其顺序）。 */
  private final LinkedHashMap<Integer, Boolean> loaded = new LinkedHashMap<>(8, 0.75f, true);

  private FileChannel channel;
  /**
   * 跨进程排他锁：持有强引用以防 {@link FileLock} 被 GC 而提前释放；
   * 通道关闭（close / compact 替换文件）时由 JVM 自动释放，故不做显式 release。
   * 本实例对该文件不可用（含同一 JVM 内旧实例仍持锁）时不持锁，保持 {@code null}
   * （见 {@link #acquireLock(java.nio.channels.FileChannel)}）。
   */
  private FileLock lock;
  /**
   * 取不到跨进程锁（{@code tryLock} 返回 null、抛异常，或同一 JVM 内已有旧实例持锁）时置 true：
   * 本实例对该文件<b>读写全部停用</b>——读一律视为未命中、写一律跳过，只打一次性中文 WARN。
   * <p>这是「两个实例共用同一缓存目录」下的正确行为：既然锁不在本实例手里，就不能再读写该文件，
   * 否则两个实例会互相踩（旧行为是「只 WARN 后照常读写」）。同一 JVM 内的重叠（{@code /reload} 时
   * 旧实例尚未收工）尤其危险：新旧两个实例会同时往同一区域文件追加记录，交错即写出半截记录。
   *
   * <p><b>为什么必须 volatile</b>：<b>写</b>发生在压缩线程的 {@link #reopenChannel()}（压缩换文件后重开
   * 通道、重新取锁），<b>读</b>发生在磁盘线程的各入口（{@link #get}/{@link #put}/{@link #clear} 等），
   * 且这些入口都是先看 {@link #lockUnavailable}、再看 {@link #compacting}——也就是说读它时还没有经过
   * {@code compacting} 这道 volatile 屏障，两者之间不存在别的 happens-before。若不用 volatile，磁盘线程
   * 可能长期看到旧值 false，于是「锁已被别的进程抢走」仍被当作可用继续写，两个进程互踩同一份缓存文件。
   * 声明为 volatile 后，压缩线程的写与磁盘线程的读构成 happens-before，置位一旦完成即对后续读取可见。
   */
  private volatile boolean lockUnavailable;
  private long fileSize;
  private long liveBytes;
  private long garbageBytes;
  /**
   * 「本文件正被整文件重写（{@link #compact}）独占」。
   *
   * <p><b>为什么是 volatile 且由调用方提前置位</b>：压缩已改为在<b>独立的压缩线程</b>上执行（见
   * {@code DiskCacheStore} 的双线程模型），而本类的其余状态仍由磁盘线程独占。为了让两个线程<b>互斥</b>
   * 地访问本对象，磁盘线程在把压缩任务交给压缩线程之前先调 {@link #beginCompact()} 置位，此后磁盘线程的
   * 所有入口（读 / 写 / 落盘 / 清理 / 计数）一律先看这个标志并<b>直接避让</b>（fail-open：读视为未命中、
   * 写视为跳过）。磁盘线程收到压缩任务回投后再解除标记，继续处理对应的写入、计数和关闭。
   */
  private volatile boolean compacting;
  private boolean closed;

  /**
   * 打开时（{@link #loadIndex}）按磁盘记录头统计到的「既有条目」数。
   *
   * <p>供 {@code DiskCacheStore} 在句柄发布之前一次性补进近似计数：此刻本句柄还没有任何新写入，
   * 因此基线<b>不会</b>与本次会话的 {@code put} 重复记账；新建/重建/锁不可用时恒为 0。
   * 句柄发布之后不再读取它（{@code compact} 只改 {@code accountedEntries}，不维护本字段），
   * 下一次打开会按磁盘现状重算。
   */
  private int diskEntryBaseline;
  /** 本次打开是否因结构损坏而就地重建过（供上层计数与诊断；重建后基线为 0）。 */
  private boolean rebuiltOnOpen;

  private RegionFile(Path path, FileChannel channel, int hashSeed, byte compression,
      int bucketCacheSize, boolean lockUnavailable) {
    this.path = path;
    this.channel = channel;
    this.hashSeed = hashSeed;
    this.compression = compression;
    this.bucketCacheSize = Math.max(1, bucketCacheSize);
    this.lockUnavailable = lockUnavailable;
  }

  /**
   * 取锁结果：{@code lock} 为取得的锁（不可用时为 {@code null}）；{@code occupied} = 本实例对该文件不可用；
   * {@code sameJvm} = 不可用的成因是「同一 JVM 内仍有旧实例持锁」（仅用于挑选用哪条一次性提示）。
   */
  private record LockHold(FileLock lock, boolean occupied, boolean sameJvm) {
  }

  /**
   * 尝试取跨进程排他文件锁，并把结果归为两类（<b>必须在读取文件内容之前调用</b>）。
   *
   * <p><b>取不到锁（{@code occupied=true}）就停用本实例的读写</b>（见 {@link #lockUnavailable}），而不是
   * 旧行为的「只 WARN 后照常读写」：锁在对方手里说明该文件此刻归对方所有，本实例再去读写只会与对方
   * 互相踩。停用后读退化为未命中、写被跳过，交给上层回退重算，功能毫发无损（fail-open）。
   *
   * <p><b>同一 JVM 内的重叠同样按不可用处理</b>：{@code tryLock()} 抛
   * {@link OverlappingFileLockException} 表示锁被<b>本 JVM 的另一个句柄</b>持有——典型是 {@code /reload}
   * 之后旧实例还没收工，或并发打开同一文件。它虽然不是「另一个服务端实例」，但同样意味着<b>此刻有人
   * 正在写这个区域文件</b>；若照旧按「可用」放行，新旧两个实例就会同时往同一个文件追加记录，交错时写出
   * 半截记录（bucket 整块追加，交错的写入无法解析），整份缓存随之不可读。因此这里与「被其它进程占用」
   * 走<b>同一条降级路径</b>（读未命中、写跳过），区别只在于一次性的提示文案
   * （见 {@link #warnLockUnavailableOnce(boolean)}）。存储层在退避到期后重新取锁。
   *
   * <p>判定依据：{@code FileLock} 的重叠检测在同一 JVM 内以文件为键，抛此异常即证明锁属于本进程的另一个
   * 句柄；跨进程占用只会让 {@code tryLock()} 返回 {@code null}（或抛其它异常）。
   */
  private static LockHold acquireLock(FileChannel channel) {
    Boolean override = lockOutcomeOverrideForTest;
    if (override != null) {
      // 测试注入（见 lockOutcomeOverrideForTest）：只替换「判定」，读写降级逻辑仍是生产代码
      return new LockHold(null, !override, false); // true = 按可用；false = 按不可用（停用）
    }
    try {
      FileLock acquired = channel.tryLock();
      return new LockHold(acquired, acquired == null, false);
    } catch (Throwable throwable) {
      // 任何取锁异常都按「本实例对该文件不可用」：重叠异常只是其中一种成因，绝不能因此放行写入
      return new LockHold(null, true, isSelfHeld(throwable));
    }
  }

  /**
   * 重叠判定：只有 {@link OverlappingFileLockException} 表示锁被<b>本 JVM 的其它句柄</b>持有
   * （{@code FileLock} 的重叠检测在同一 JVM 内以文件为键）；跨进程占用则表现为 {@code tryLock()} 返回
   * {@code null}。此处单独成函数以便回归测试直接断言该映射。
   *
   * <p><b>只用于挑提示文案</b>：两种情形都已按「本实例对该文件不可用」处理（见
   * {@link #acquireLock(FileChannel)}），本方法不再影响「可用/不可用」的判定结果。
   */
  static boolean isSelfHeld(Throwable throwable) {
    return throwable instanceof OverlappingFileLockException;
  }

  /**
   * 锁不可用的中文 WARN 只打一次（多文件被占用时不刷屏）；两种成因各自独立计一次，互不遮蔽。
   *
   * @param sameJvm 锁被同一 JVM 内的其它句柄持有（{@code /reload} 时旧实例未退出）
   */
  private static void warnLockUnavailableOnce(boolean sameJvm) {
    if (sameJvm) {
      if (SELF_HELD_WARNING.compareAndSet(false, true)) {
        LOGGER.warning("磁盘缓存区域文件仍被同一 JVM 内的旧实例持锁（上一次 /reload 的旧实例尚未退出），"
            + "该文件的缓存暂时停用，退避到期后将重新尝试取锁");
      }
      return;
    }
    if (LOCK_WARNING.compareAndSet(false, true)) {
      LOGGER.warning("磁盘缓存区域文件已被其它进程占用，本实例对它的磁盘缓存已停用"
          + "（读视为未命中、写被跳过，功能不受影响）；请勿让两个服务端实例共享同一缓存目录");
    }
  }

  /**
   * 「压缩预算不足、本次压缩已跳过」的中文 WARN 只打一次（见 {@link #COMPACT_BUDGET_WARNING}）。
   *
   * <p>提示里给出实测的累计解压字节与预算，便于服主判断是「配置的 max-file-size-mb 太大」还是
   * 「文件本身异常」——两种情况都只需调配置或清理文件，不必重启服务端。
   */
  private static void warnCompactBudgetOnce(long rawBytes) {
    if (COMPACT_BUDGET_WARNING.compareAndSet(false, true)) {
      LOGGER.warning("磁盘缓存压缩已跳过：累计解压字节 " + rawBytes + " 超过预算上限 "
          + MAX_COMPACT_TOTAL_RAW + "（本次不压缩、不关闭句柄、不丢弃脏数据，垃圾留待后续回收）；"
          + "若长期出现，请调小 disk-cache.max-file-size-mb 或清理对应区域文件");
    }
  }

  /**
   * <b>仅测试用</b>：强制 {@link #acquireLock(FileChannel)} 的判定结果（{@code null} = 走真实
   * {@code tryLock()}；{@code true} = 按「同 JVM 自持」；{@code false} = 按「被其它进程占用」）。
   *
   * <p><b>为什么必须注入</b>：本机（Windows）的 {@code FileLock} 是<b>强制锁</b>——同一 JVM 的另一
   * 句柄持锁时，新句柄的读写会被操作系统直接拒绝（实测：「另一个程序已锁定文件的一部分，进程无法访问」），
   * 因此无法用真实锁在同一进程内复现「自持」与「被占用」两种判定并完成读写。注入只替换「判定」本身，
   * 读/写降级与提示仍是生产代码，测试因此是确定性的。
   */
  static volatile Boolean lockOutcomeOverrideForTest;

  /**
   * 结构损坏（可就地重建）：文件短于「头部 + 偏移表」、魔数/版本/压缩方案非法、偏移表被截断。
   *
   * <p><b>只有确定与文件内容有关的失败才用本类型。</b>打不开文件（权限/被占用/路径过长）、目录不可写、
   * 通道读写失败、落盘失败等<b>环境问题一律抛普通 {@link IOException}</b>，由调用方按「暂时不可用」
   * 退避重试并<b>保留文件</b>——这些失败与文件内容无关，删掉只会白丢一份本来还能用的缓存。
   */
  static final class CorruptFileException extends IOException {

    CorruptFileException(String message) {
      super(message);
    }

    CorruptFileException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * 打开（必要时创建）区域文件。
   *
   * <p><b>失败分类</b>（本方法的核心契约，见 {@link CorruptFileException}）：
   * <ul>
   *   <li><b>环境失败</b>：原样抛 {@link IOException}，<b>不删除文件</b>，由调用方退避降级；</li>
   *   <li><b>结构损坏</b>：内部用 {@link CorruptFileException} 表达（不逃出本方法），并<b>沿已经持有
   *       文件锁的同一条通道就地重建</b>（清索引 + 重写头部与全零偏移表），随后照常交付可用句柄，
   *       由 {@link #rebuiltOnOpen()} 告知上层「重建过一次」。
   *       不删文件、不重开通道：删除在 Windows 上可能因其它句柄/占用失败，而且会让「重建」多一次
   *       创建-重开-再取锁的窗口。</li>
   * </ul>
   *
   * <p><b>通道所有权</b>：通道一旦打开就归本方法所有，<b>任何一步抛异常都必须在这里关闭它</b>
   * （含 {@code channel.size()}：旧实现把它写在 close-guard 外面，通道失效时既不关通道也不放锁，
   * 同 JVM 内随后 open 会撞 {@code OverlappingFileLockException}，该文件此后一直「锁不可用」）。
   * 唯一把通道移交出去而不回滚的路径是「锁被占用」——空壳句柄持有它，由它的 {@code close()} 释放。
   */
  static RegionFile open(Path path, int bucketCacheSize) throws IOException {
    FileChannel channel = FileChannel.open(path,
        StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
    // 通道从这一行起归本方法所有：以下任何一步抛异常都必须在这里关闭它（含 channel.size()）。
    try {
      return openWithLock(path, channel, bucketCacheSize);
    } catch (Throwable throwable) {
      closeQuietly(channel);
      throw throwable;
    }
  }

  /**
   * {@link #open(Path, int)} 的锁内主体。除「锁被占用 → 返回空壳句柄（通道随句柄移交）」这一条返回路径外，
   * 通道所有权始终在外层：任何异常都会由 {@link #open(Path, int)} 统一关闭。
   */
  private static RegionFile openWithLock(Path path, FileChannel channel, int bucketCacheSize)
      throws IOException {
    // 先取锁、再读文件内容：被占用时立即停用，绝不尝试读取对方正在写的文件。
    // 顺序很关键——Windows 的 FileLock 是强制锁，读被占用文件的区域会直接抛 IOException
    //（实测「另一个程序已锁定文件的一部分」）；若先读头，open 会失败而不是优雅停用。
    LockHold hold = acquireLock(channel);
    if (hold.occupied()) {
      warnLockUnavailableOnce(hold.sameJvm());
      // 停用态：不读头、不建索引，返回一个只在内存里的「空壳」句柄——后续 get 一律未命中、
      // put/flush/compact 一律跳过（见各方法开头的判定），功能不受影响（fail-open）。
      // 通道移交给空壳句柄，由它的 close() 释放：这是本方法唯一「不回滚通道」的返回路径。
      return new RegionFile(path, channel, BufferedLinearV3Format.DEFAULT_HASH_SEED,
          BufferedLinearV3Format.currentCompression(), bucketCacheSize, true);
    }

    int hashSeed = BufferedLinearV3Format.DEFAULT_HASH_SEED;
    byte compression = BufferedLinearV3Format.currentCompression();
    long size;
    CorruptFileException corruption = null;
    try {
      size = channel.size();
      if (size > 0) {
        if (size < BufferedLinearV3Format.DATA_AREA_OFFSET) {
          throw new CorruptFileException("区域文件过小（" + size + " 字节，头部+偏移表需要 "
              + BufferedLinearV3Format.DATA_AREA_OFFSET + " 字节）");
        }
        // 读取种子与压缩方案：文件头里「格式版本」与「压缩方案」是两个独立字段——
        // 格式版本由 BufferedLinearV3Format.VERSION 标识（当前 0x06；低于它的旧版本由 decodeHeaderInfo 明确拒绝）；
        // 压缩方案 0x02(zstd) 为当前写入值，0x01(Deflate) 是历史格式，两者都要能读。
        //
        // 【失败分类：读盘与解析必须是两步、两个 try，不能合并】
        //   ① readAt 的普通 IOException = 文件系统/通道故障（环境）。它原样上抛 → 外层 open 关通道、
        //      上层 DiskCacheStore 退避降级；只有读到文件尾（read < 0）时才抛 CorruptFileException，代表截断。
        //   ② decodeHeaderInfo 只对「已经读进内存的 14 字节」做纯解析，它的 IOException 只可能是不符合本格式
        //      （魔数 / 版本 / 压缩方案字节）⇒ 结构损坏，可就地重建。
        // 曾把 ①② 写进同一个 try：readAt 的普通通道 IOException 会被下面的 catch 误标成结构损坏，
        // 进而把一份本来可用的头部与偏移表就地重写掉（数据全丢）。
        byte[] headerBytes = readAt(channel, 0, BufferedLinearV3Format.HEADER_SIZE);
        BufferedLinearV3Format.Header header;
        try {
          header = BufferedLinearV3Format.decodeHeaderInfo(headerBytes);
        } catch (IOException headerFailure) {
          throw new CorruptFileException(headerFailure.getMessage(), headerFailure);
        }
        hashSeed = header.hashSeed();
        compression = header.compression();
      }
    } catch (CorruptFileException corrupt) {
      // 结构损坏：不删文件、不重开通道，改为「沿已持锁的同一条通道就地重建为空表」。
      corruption = corrupt;
      size = 0L; // 复用「新建」分支的落盘语义：写头部 + 全零偏移表
      hashSeed = BufferedLinearV3Format.DEFAULT_HASH_SEED;
      compression = BufferedLinearV3Format.currentCompression();
    }

    RegionFile file = new RegionFile(path, channel, hashSeed, compression, bucketCacheSize, false);
    // 已取得的锁必须持强引用（防止被 GC 提前释放）；「同 JVM 自持」时 hold.lock() 为 null（不重复持锁）。
    file.lock = hold.lock();
    try {
      if (corruption != null) {
        // 重建后清掉旧数据区，保持物理长度与单文件预算一致。
        file.resetIndex();
        file.writeHeaderAndEmptyTable();
        file.rebuiltOnOpen = true;
        warnCorruptRebuildOnce(corruption);
      } else if (size <= 0L) {
        // 新建（或刚被清空）的文件：必须先落「文件头 + 全零偏移表」，
        // 否则后续 append 会从偏移 0 开始写，直接把头部与偏移表踩掉（重开时被判为损坏）。
        file.writeHeaderAndEmptyTable();
      } else {
        file.loadIndex(size);
        // 文件声明的方案在本进程不可用（头=zstd 但 zstd 库缺失）→ 整文件迁移为可行方案。
        // 选「open 时迁移」而不是「写入时逐桶降级」（二选一）：头部方案字节是整文件唯一的，
        // 逐桶降级无法改变头部，只会再次造成「头与数据错配」；迁移后 compression 恒为可行方案，
        // 后续所有写入都按它压缩，读回一定能解开。
        if (!BufferedLinearV3Format.compressionAvailable(compression)) {
          file.migrateToFeasibleCompression();
        }
      }
    } catch (IOException exception) {
      file.closeQuietly();
      throw exception;
    }
    return file;
  }

  /**
   * 写入文件头与<b>当前偏移表</b>，并把数据区起始位置作为当前文件长度。
   *
   * <p>写的是 {@link #positions} 这一刻的内容（方法名里的 EmptyTable 只描述「新建/迁移」这两个主要调用路径：
   * 此时 positions 全为 0）；{@link #flushBucket} 的兜底路径也复用它，若那里 positions 已非全零，写出的
   * 就是当前索引而非全零表——因此按「当前偏移表」理解，不能假定恒为全零。
   *
   * <p>头部方案字节<b>取本实例的 {@link #compression}</b>（新文件在构造时已定为
   * {@code currentCompression()}；迁移时已先改为可行方案），保证「声明的方案」与随后 bucket
   * 的实际压缩一致。
   */
  private void writeHeaderAndEmptyTable() throws IOException {
    writeFully(channel, ByteBuffer.wrap(BufferedLinearV3Format.encodeHeader(hashSeed, compression)), 0L);
    writeFully(channel, ByteBuffer.wrap(BufferedLinearV3Format.encodePosTable(positions)),
        BufferedLinearV3Format.POS_TABLE_OFFSET);
    channel.truncate(BufferedLinearV3Format.DATA_AREA_OFFSET);
    channel.force(false);
    this.fileSize = BufferedLinearV3Format.DATA_AREA_OFFSET;
  }

  /**
   * 把「声明方案在本进程不可用」的区域文件整文件迁移为可行方案。
   *
   * <p><b>为什么是「重建」而非「逐桶换算法」</b>：按原方案（zstd）写入的 bucket 在本进程根本解不开
   * （{@code decompress} 必抛异常、读路径本就把整桶当空），因此不存在可保留的旧数据。直接把头部方案
   * 改写为可行方案并清空偏移表，即可让「头部声明」与「后续写入」重新一致，失败模式从
   * 「静默丢新写入」变成「明确丢弃本就读不到的旧数据」，并严守「读回一定能解开」这一更强不变式。
   */
  private void migrateToFeasibleCompression() throws IOException {
    byte feasible = BufferedLinearV3Format.currentCompression(); // zstd 不可用时为 Deflate
    BufferedLinearV3Format.warnSchemeDowngradeOnce(compression, feasible);
    this.compression = feasible;
    // 先丢弃不可读的旧索引，再重写头部与全零偏移表（顺序不能反，否则会把旧偏移写回偏移表）
    resetIndex();
    writeHeaderAndEmptyTable();
  }

  /** 清空内存索引与槽位表（<b>不写盘</b>）：供「结构损坏就地重建」与「压缩方案迁移」共用。 */
  private void resetIndex() {
    for (int i = 0; i < occupied.length(); i++) {
      occupied.set(i, 0L);
    }
    for (int bucket = 0; bucket < BufferedLinearV3Format.BUCKET_COUNT; bucket++) {
      positions[bucket] = 0L;
      bucketSizes[bucket] = 0L;
      setDirty(bucket, false);
      slots[bucket] = null;
    }
    loaded.clear();
    liveBytes = 0L;
    garbageBytes = 0L;
    diskEntryBaseline = 0;
  }

  /**
   * 「结构损坏就地重建」的中文提示：<b>只提示一次</b>（重建会持续发生，逐次打会把日志刷满；
   * 次数请以 {@code DiskCacheStore.stats().errors} 为准）。
   */
  private static void warnCorruptRebuildOnce(IOException corruption) {
    if (CORRUPT_REBUILD_WARNING.compareAndSet(false, true)) {
      LOGGER.warning("磁盘缓存区域文件结构损坏，已在原文件上就地重建为空表（不删除文件，"
          + "该文件的旧条目按未命中重建；缓存只是可选加速，不影响封包链路）：" + corruption.getMessage()
          + "（本条只提示一次，后续同类重建静默进行、计入「异常」计数）");
    }
  }

  /**
   * 读入偏移表并统计有效/垃圾字节数，同时<b>复用这批记录头</b>统计「磁盘上已有条目数」的基线
   * （{@link #diskEntryBaseline()}）。
   *
   * <p><b>失败分类</b>：只有「记录头被截断」（{@link CorruptFileException}，即 {@code readAt} 读到文件尾）
   * 才按「这个桶是坏的、当空 + 计入垃圾」处理；<b>普通通道 {@code IOException} 一律上抛</b>，由外层
   * 关闭通道、上层退避降级。绝不能在循环里把它吞成空桶——那会让打开带着一份残缺索引继续，
   * 后续写入把「本还在的记录」当成新条目、落盘时覆盖掉偏移表（沿用坏索引写新数据）。
   *
   * <p>基线必须在这里一次算完：旧实现另起一个延迟任务（{@code countDiskEntries}）把同样的 8 字节记录头
   * 再读一遍（最多 1024 次随机 {@code pread}/文件打开），既慢又会把「打开之后才写进来的条目」重复计入。
   * 这里与 {@code countEntriesOnDisk} 同口径：记录有效 + 声明原始长度落在文件预算内 + 声明了非空内容。
   */
  private void loadIndex(long size) throws IOException {
    this.fileSize = size;
    this.diskEntryBaseline = 0;
    if (size <= 0) {
      return;
    }

    long[] table = BufferedLinearV3Format.decodePosTable(
        readAt(channel, BufferedLinearV3Format.POS_TABLE_OFFSET, BufferedLinearV3Format.POS_TABLE_SIZE));
    long live = 0L;
    int entries = 0;
    for (int bucket = 0; bucket < table.length; bucket++) {
      long offset = table[bucket];
      positions[bucket] = offset;
      bucketSizes[bucket] = 0L;
      if (offset == 0L) {
        continue;
      }
      try {
        RecordHeader header = readRecordHeader(offset);
        if (header == null) {
          positions[bucket] = 0L;
          continue;
        }
        bucketSizes[bucket] = RECORD_HEADER_SIZE + header.compressedLength();
        live += bucketSizes[bucket];
        int count = BufferedLinearV3Format.declaredEntryCount(header.rawLength());
        setOccupied(bucket, count != 0);
        entries += count;
      } catch (CorruptFileException truncatedRecord) {
        // 只有「记录头被截断」才丢这一个桶（结构损坏，fail-open 到该桶）；
        // 普通通道 IOException 是环境故障，必须上抛：在循环里吞掉会让本次打开带着一份
        // 读了一半的索引继续，随后 put/flush 会把仍存在的记录当新条目、并用这份索引覆盖偏移表。
        positions[bucket] = 0L;
      }
    }
    this.liveBytes = live;
    this.garbageBytes = Math.max(0L, size - BufferedLinearV3Format.DATA_AREA_OFFSET - live);
    this.diskEntryBaseline = entries;
  }

  // ------------------------------------------------------------------ 读

  /**
   * 读取一个区块的条目；不存在、损坏、或该文件已被其它进程占用时为 {@code null}。
   *
   * <p><b>返回的条目恒为内部缓存共享的同一实例</b>：桶未在内存时整桶载入后直接返回该槽位（见
   * {@link #readSlot}）。调用方必须<b>只读</b>对待它；若要跨后续的 {@code put}/{@code clear}/
   * {@code compact} 长期持有该 payload，应先复制。实际安全由上层保证：{@code DiskPayload.decode}
   * 解码时已把 payload 复制成独立的字节数组，因此正常读写路径不会就地改写本方法返回的字节。
   */
  BufferedLinearV3Format.Entry get(int chunkIndex) {
    if (lockUnavailable) {
      // 该文件归其它进程所有：一律视为未命中，交给上层回退重算（fail-open）
      return null;
    }
    if (compacting) {
      // 整文件重写进行中（压缩线程持有本对象）：磁盘线程一律不碰它的任何状态，本次读取按未命中降级。
      // 压缩窗口是「单文件」粒度且伴随 force+move，用户可见代价只是一次回退重算（fail-open）。
      return null;
    }
    return readSlot(bucketIndex(chunkIndex), slotInBucket(chunkIndex));
  }

  /**
   * 该文件是否正被整文件重写独占（压缩线程持有）。供 {@code DiskCacheStore} 避免对同一句柄再做落盘、
   * 关闭或计数——那些操作都会触碰压缩线程正在改写的状态。
   */
  boolean isCompacting() {
    return compacting;
  }

  /**
   * 打开时统计到的「磁盘上已有条目数」基线（见 {@link #loadIndex}）。
   *
   * <p>锁不可用、新建文件、结构损坏重建之后均为 0；它<b>只</b>描述打开那一刻的内容，
   * 不含本会话随后写入的条目（那些由 {@code DiskCacheStore} 的 put/clear/compact 增量维护）。
   */
  int diskEntryBaseline() {
    return diskEntryBaseline;
  }

  /** 本次打开是否发生过「结构损坏就地重建」（供上层计一次异常、并在诊断里可见）。 */
  boolean rebuiltOnOpen() {
    return rebuiltOnOpen;
  }

  /**
   * 把「本文件归压缩线程独占」<b>在交付压缩任务之前</b>置位（由磁盘线程调用）。
   *
   * <p>顺序是关键：置位必须发生在提交任务<b>之前</b>，这样「磁盘线程后续的任何操作都会看到 true 并避让」
   * 与「压缩线程开始改写状态」之间不存在窗口。压缩结果回到磁盘线程后才清除标志。
   */
  void beginCompact() {
    compacting = true;
  }

  /** 由取得独占权的线程在收尾时解除标志。 */
  void endCompact() {
    compacting = false;
  }

  /**
   * 读取一个槽位：桶尚未在内存时先整桶载入。
   *
   * <p>当前布局一条记录只承载一个槽位（{@link BufferedLinearV3Format#BUCKET_SHIFT}=0），物化即所得，
   * 因此不需要「只解析槽位表」的中间表示。
   */
  private BufferedLinearV3Format.Entry readSlot(int bucket, int slot) {
    try {
      return ensureLoaded(bucket)[slot];
    } catch (IOException unavailable) {
      return null; // 不缓存暂时的读取失败，下次可重试。
    }
  }

  boolean occupiesSlot(int chunkIndex) {
    int bucket = bucketIndex(chunkIndex);
    return (occupied.get(bucket >>> 6) & (1L << (bucket & 63))) != 0L;
  }

  private void setOccupied(int bucket, boolean present) {
    int word = bucket >>> 6;
    long mask = 1L << (bucket & 63);
    long current = occupied.get(word);
    long next = present ? current | mask : current & ~mask;
    if (current != next) {
      occupied.set(word, next);
    }
  }

  // ------------------------------------------------------------------ 写

  /**
   * 写入一个区块的条目（只改内存并标脏，落盘由 {@link #flushDirty()} 完成）。
   *
   * @return true 表示覆盖了已有条目
   */
  boolean put(int chunkIndex, BufferedLinearV3Format.Entry entry) throws IOException {
    if (lockUnavailable) {
      return false; // 该文件归其它进程所有：跳过写（不落盘、不报错），交给上层
    }
    if (compacting) {
      // 整文件重写进行中：绝不写它的内存态（压缩线程正在整体重建槽位与偏移表）。按「写入被跳过」处理：
      // 上层只损失一条缓存写入（fail-open），绝不产生半个写入或状态错乱。
      return false;
    }
    int bucket = bucketIndex(chunkIndex);
    BufferedLinearV3Format.Entry[] bucketSlots = ensureLoaded(bucket);
    int slot = slotInBucket(chunkIndex);
    boolean replaced = occupiesSlot(chunkIndex);
    setOccupied(bucket, true);
    bucketSlots[slot] = entry;
    setDirty(bucket, true);
    return replaced;
  }

  /** 文件的实际长度，加上本次覆盖后仍待追加的所有记录。 */
  long projectedFileSizeAfterPut(int chunkIndex, int payloadLength) throws IOException {
    int target = bucketIndex(chunkIndex);
    ensureLoaded(target); // LRU 可能在这里先写出别的脏槽。
    if (pendingBucketBytes == null) {
      pendingBucketBytes = new long[BufferedLinearV3Format.BUCKET_COUNT];
      // 首次写入前，惰性清理过期条目的读取也可能已产生脏槽。
      for (int bucket : loaded.keySet()) {
        if (dirty[bucket]) {
          setDirty(bucket, true);
        }
      }
    }
    long replacementBytes = 2L * Integer.BYTES + BufferedLinearV3Format.entryEncodedLength(payloadLength);
    return fileSize + pendingBytes - pendingBucketBytes[target] + replacementBytes;
  }

  private void setDirty(int bucket, boolean value) {
    dirty[bucket] = value;
    if (pendingBucketBytes != null) {
      long bytes = value ? 2L * Integer.BYTES + BufferedLinearV3Format.encodedBucketLength(slots[bucket]) : 0L;
      pendingBytes += bytes - pendingBucketBytes[bucket];
      pendingBucketBytes[bucket] = bytes;
    }
  }

  /**
   * 清空一个区块的条目（惰性清理过期/旧代次条目时使用）。
   *
   * <p>桶已解码则就地清空并置 {@code dirty}，下次 {@link #flushDirty} 真正删除；<b>从未加载则返回
   * {@code false}</b>——绝不为清一个槽位把整桶从磁盘解码（见
   * {@code RegionFileHardeningTest#clearOnUnloadedBucketDoesNotForceDecode}）。清不掉时调用方的条目计数
   * 也不扣，磁盘与计数保持一致。
   */
  boolean clear(int chunkIndex) {
    if (lockUnavailable) {
      return false; // 该文件归其它进程所有：跳过（不落盘、不报错）
    }
    if (compacting) {
      // 与其它入口同一纪律：压缩期间不触碰 slots/loaded。本方法要读 slots、可能整桶载入，
      // 还要用 loaded.get 改 LRU 顺序，而压缩线程正在整体重建这两者；此时清一个槽位，压缩线程随后
      // 用自己那份快照重建 slots，刚清掉的条目又回来了，甚至把 slots 覆盖成空桶。
      // 返回 false 表示「本次没清掉」：调用方的条目计数因此不扣（与「没清」一致），陈旧条目留到压缩
      // 结束后的落盘/回收处理（fail-open，绝不为了清一条而打乱压缩）。
      return false;
    }
    int bucket = bucketIndex(chunkIndex);
    BufferedLinearV3Format.Entry[] bucketSlots = slots[bucket];
    if (bucketSlots == null) {
      return false; // 从未加载：不为它解码（磁盘 IO 一律不发生），交给维护期回收
    }
    loaded.get(bucket); // 与 ensureLoaded 一致地标记为最近使用，保持 LRU 语义
    int slot = slotInBucket(chunkIndex);
    if (bucketSlots[slot] == null) {
      return false;
    }
    bucketSlots[slot] = null;
    setOccupied(bucket, false);
    setDirty(bucket, true);
    return true;
  }

  /** 把所有脏 bucket 追加写入文件并回填偏移表；返回是否真的写过。 */
  boolean flushDirty() throws IOException {
    return flushDirty(Integer.MAX_VALUE) > 0;
  }

  /**
   * 落盘至多 {@code maxRecords} 条脏记录，返回<b>实际写入的记录数</b>（{@link #flushDirty()} 的分批版）。
   *
   * <p>分批只是把「一条长任务」切成多条短任务：调用方（{@code DiskCacheStore#flushHandle}）在返回后
   * 若 {@link #hasDirtySlots()} 仍为真，就把余下部分重新排到磁盘线程队尾，让中间到达的读取先被服务。
   * 「先写偏移表 + force、再清 dirty」的顺序在每批末尾照旧执行，因此每一批自身都是「偏移表与数据一致」的
   * 完整提交点（进程在批与批之间崩溃也不会出现「偏移表指过去、数据却没写」的半截状态）。代价是整次落盘
   * 会多出若干次偏移表重写（8 KiB 顺序写）与 fsync；相对「一次写完让读取全部超时、上层回退整块重写」
   * 这笔代价可以忽略。
   */
  int flushDirty(int maxRecords) throws IOException {
    if (lockUnavailable) {
      return 0; // 该文件归其它进程所有：跳过落盘（不报错）
    }
    if (compacting) {
      // 整文件重写进行中：落盘要读槽位数组并写偏移表，而压缩线程正在整体重建它们，必须避让。
      // 返回 0 表示「本次没写」；压缩完成后文件已是内存态的最新快照，无需补写。
      return 0;
    }
    int limit = Math.max(1, maxRecords);
    boolean wrote = false;
    int written = 0;
    // 记录本轮真正追加落盘的桶，等偏移表也写成功后再统一清 dirty（见方法说明）。
    boolean[] flushed = new boolean[BufferedLinearV3Format.BUCKET_COUNT];
    for (int bucket = 0; bucket < BufferedLinearV3Format.BUCKET_COUNT && written < limit; bucket++) {
      if (dirty[bucket] && slots[bucket] != null) {
        if (flushBucket(bucket)) {
          wrote = true;
          flushed[bucket] = true;
          written++;
        }
      }
    }
    if (wrote) {
      // 顺序关键：先把偏移表写成功，再清 dirty。若先清 dirty、后写偏移表，一旦 writePosTable/force
      // 失败，新副本就成了「偏移表里没有、脏标记也没了」的孤儿——重启会回退到旧版本条目（仅靠源指纹
      // 兜底）。现在失败时 dirty 保持为真，下轮 flushDirty 会重试（重试会再追加一份新副本，旧副本计入垃圾）。
      writePosTable();
      channel.force(false);
      for (int bucket = 0; bucket < flushed.length; bucket++) {
        if (flushed[bucket]) {
          setDirty(bucket, false);
        }
      }
      garbageBytes = Math.max(0L, fileSize - BufferedLinearV3Format.DATA_AREA_OFFSET - liveBytes);
    }
    return written;
  }

  /**
   * 是否仍有「已标脏且可落盘」的记录（供分批落盘的续排判定，见 {@link #flushDirty(int)}）。
   *
   * <p>只读 {@code dirty}/{@code slots}，不做任何 IO。压缩独占期间返回 {@code false}：那时这两个数组
   * 正被压缩线程整体重建，磁盘线程不得读它们（与 {@link #isDirty()} 同一纪律）。
   */
  boolean hasDirtySlots() {
    if (compacting) {
      return false;
    }
    for (int bucket = 0; bucket < BufferedLinearV3Format.BUCKET_COUNT; bucket++) {
      if (dirty[bucket] && slots[bucket] != null) {
        return true;
      }
    }
    return false;
  }

  /**
   * 追加写入单个 bucket（append-only：旧副本变成垃圾，由 {@link #compact} 回收）。
   *
   * <p><b>刻意不清 {@code dirty[bucket]}</b>：本方法只负责写数据，脏标记的清除由调用方在「偏移表也写成功」
   * 之后统一完成（{@link #flushDirty} / {@link #selectEvictableVictim}），从而保证「新副本已可被索引到」
   * 之前不会被误判为已落盘（见 {@link #flushDirty} 的顺序说明）。
   */
  private boolean flushBucket(int bucket) throws IOException {
    if (fileSize < BufferedLinearV3Format.DATA_AREA_OFFSET) {
      // 兜底不变式：数据区之前永远先有头部与偏移表，绝不把 bucket 写进元数据区。
      // 走到这里说明文件被截断/重建，旧偏移全部指向不存在的区域：必须先清空索引再写头，
      // 否则 writeHeaderAndEmptyTable 会把这些失效偏移写回头部，读侧随后反复按损坏处理。
      // 保留 slots/dirty（内存中的待落盘数据），随后各桶会重新 append 并重写偏移。
      java.util.Arrays.fill(positions, 0L);
      java.util.Arrays.fill(bucketSizes, 0L);
      liveBytes = 0L;
      garbageBytes = 0L;
      writeHeaderAndEmptyTable();
    }

    long offset = fileSize;
    int size = writeRecord(channel, offset, slots[bucket]);
    if (size == 0) {
      return false;
    }
    liveBytes += size - bucketSizes[bucket];
    bucketSizes[bucket] = size;
    positions[bucket] = offset;
    fileSize += size;
    return true;
  }

  /** 追加和压缩共用相同的记录头、哈希种子以及本文件声明的压缩方案。 */
  private int writeRecord(FileChannel out, long offset, BufferedLinearV3Format.Entry[] entries)
      throws IOException {
    byte[] raw = BufferedLinearV3Format.encodeBucket(entries, hashSeed);
    if (raw == null) {
      return 0;
    }
    byte[] compressed = BufferedLinearV3Format.compress(raw, compression);
    ByteBuffer buffer = ByteBuffer.allocate(RECORD_HEADER_SIZE + compressed.length);
    buffer.putInt(raw.length).putInt(compressed.length).put(compressed).flip();
    writeFully(out, buffer, offset);
    return buffer.limit();
  }

  /** 已提交的完整索引所含条目数，以及本次过滤丢弃的条目数。 */
  record Compaction(int kept, int dropped) {
  }

  /** 在当前线程执行完整的独占周期。异步压缩由存储层在磁盘线程上交接所有权。 */
  int compact(EntryFilter keep) throws IOException {
    beginCompact();
    try {
      Compaction result = compactExclusive(keep);
      return result == null ? 0 : result.dropped();
    } finally {
      endCompact();
    }
  }

  /**
   * 压缩线程独占期间逐槽从原文件读出并写入临时文件，冷槽不进入 LRU。
   * 只有替换成功后才发布新索引并清脏。跳过压缩时返回 null，原文件及内存状态不变。
   */
  Compaction compactExclusive(EntryFilter keep) throws IOException {
    if (lockUnavailable) {
      return null;
    }
    Path temp = path.resolveSibling(path.getFileName() + ".tmp");
    long[] newPositions = new long[positions.length];
    long[] newSizes = new long[bucketSizes.length];
    long offset = BufferedLinearV3Format.DATA_AREA_OFFSET;
    long rawBytes = 0L;
    int kept = 0;
    int dropped = 0;
    boolean moved = false;
    try {
      try (FileChannel out = FileChannel.open(temp, StandardOpenOption.CREATE,
          StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
        for (int bucket = 0; bucket < positions.length; bucket++) {
          BufferedLinearV3Format.Entry[] entries = slots[bucket];
          if (entries == null) {
            RecordHeader header = readRecordHeader(positions[bucket]);
            if (header == null) {
              continue;
            }
            rawBytes += header.rawLength();
            if (rawBytes > MAX_COMPACT_TOTAL_RAW) {
              warnCompactBudgetOnce(rawBytes);
              return null;
            }
            entries = readRecord(positions[bucket], header);
          }
          // 0x06 每条记录仅一个槽。过滤时不得清空共享数组，写盘失败仍需读到原条目。
          if (entries[0] == null) {
            continue;
          }
          if (keep != null && !keep.keep(bucket, entries[0])) {
            dropped++;
            continue;
          }
          int size = writeRecord(out, offset, entries);
          if (size == 0) {
            throw new IOException("压缩时区域缓存记录超长，槽位 " + bucket);
          }
          newPositions[bucket] = offset;
          newSizes[bucket] = size;
          offset += size;
          kept++;
        }
        writeFully(out, ByteBuffer.wrap(BufferedLinearV3Format.encodeHeader(hashSeed, compression)), 0L);
        writeFully(out, ByteBuffer.wrap(BufferedLinearV3Format.encodePosTable(newPositions)),
            BufferedLinearV3Format.POS_TABLE_OFFSET);
        out.force(true);
      }
      channel.close();
      try {
        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
      }
      moved = true;
    } finally {
      if (!moved) {
        deleteQuietly(temp);
      }
    }
    reopenChannel();
    for (int bucket = 0; bucket < positions.length; bucket++) {
      positions[bucket] = newPositions[bucket];
      bucketSizes[bucket] = newSizes[bucket];
      setDirty(bucket, false);
      setOccupied(bucket, newPositions[bucket] != 0L);
      if (positions[bucket] == 0L && slots[bucket] != null) {
        slots[bucket] = null;
        loaded.remove(bucket);
      }
    }
    fileSize = offset;
    liveBytes = offset - BufferedLinearV3Format.DATA_AREA_OFFSET;
    garbageBytes = 0L;
    return new Compaction(kept, dropped);
  }

  // ------------------------------------------------------------------ 状态

  long sizeBytes() {
    return fileSize;
  }

  /** 垃圾字节数（旧 bucket 副本，压缩回收可释放）。 */
  long garbageBytes() {
    return garbageBytes;
  }

  boolean isDirty() {
    if (compacting) {
      // 整文件重写进行中：脏标记数组正被压缩线程重建，磁盘线程不得读它（见 compacting 字段说明）。
      // 返回 false 表示「本文件此刻无需落盘」——压缩结束时自身已把全部内容按最新状态重写落盘。
      return false;
    }
    for (boolean value : dirty) {
      if (value) {
        return true;
      }
    }
    return false;
  }

  boolean isEmptyFile() {
    if (lockUnavailable) {
      // 该文件归其它进程所有：绝不能因「看起来空」而被本进程删除（那会毁掉对方的缓存）
      return false;
    }
    if (compacting) {
      // 整文件重写进行中：绝不能被判定为「空文件」而被关闭/删除（那会毁掉压缩线程正在写的文件）
      return false;
    }
    return liveBytes <= 0L && !isDirty();
  }

  Path path() {
    return path;
  }

  /**
   * 该文件是否因跨进程锁被其它进程占用而被停用（读一律未命中、写一律跳过）。
   * 供调用方跳过「写了但没落盘」的记账，避免白白耗尽条目额度（见 {@code DiskCacheStore#doPut}）。
   */
  boolean lockUnavailable() {
    return lockUnavailable;
  }

  // ------------------------------------------------------------------ 关闭

  /**
   * 关闭并<b>丢弃</b>未落盘的脏桶（仅用于「文件即将被删除」的淘汰路径）。
   *
   * <p>与 {@link #close()} 的区别：不调用 {@code flushDirty()}——文件随后即删除，先整桶重编码 +
   * 压缩 + fsync 纯属白做（且磁盘线程的读预算只有几十毫秒）。压缩中与非关闭态的处理同 close：
   * 直接返回，由压缩收尾负责关闭。
   */
  void closeDiscarding() {
    if (closed || compacting) {
      return;
    }
    closed = true;
    closeQuietly();
  }

  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }
    if (compacting) {
      // 与其它入口同一纪律：压缩期间不触碰 slots/loaded。close 会 flushDirty（读槽位数组、写偏移表）
      // 并关闭 channel，而压缩线程正拿这条 channel 做 force / 换文件 / reopenChannel；此刻关它会让压缩
      // 半途失败，甚至把压缩线程刚重建的 slots 覆盖成空桶（closeQuietly 之后句柄永久失效）。
      // 这里直接返回且<b>不置 closed</b>：句柄保持可用，等压缩结束（compacting 复位）后由后续的 close
      // 正常收尾，不会漏关；调用方（DiskCacheStore）本就会跳过压缩中的句柄，这里只是把同一纪律落到实处。
      return;
    }
    closed = true;
    try {
      // 通道已被关闭（被线程中断打断、或外部删除/关闭）时不再尝试写盘：
      // 否则每次关闭都会再抛一次 ClosedChannelException，把「一次失效」放大成持续刷屏的 WARN。
      if (channel.isOpen()) {
        flushDirty();
      }
    } finally {
      closeQuietly();
    }
  }

  /**
   * 底层通道是否仍然可用。
   *
   * <p><b>为什么需要它</b>：{@code FileChannel} 一旦因线程被中断（{@code ClosedByInterruptException}）
   * 或外部关闭而失效，就是<b>永久</b>失效；此时本就算「句柄还在、脏标记还在」，
   * 每轮维护都会在同一条通道上再抛一次 {@code ClosedChannelException}。
   * 调用方据此识别失效句柄并丢弃重建（fail-open：缓存可重建，但绝不静默刷屏）。
   */
  boolean channelOpen() {
    return channel.isOpen();
  }

  /**
   * <b>仅测试用</b>：直接关闭底层通道且不改动 {@code closed} 标志，用于复现「通道被中断/外部关闭后，
   * 句柄仍留在维护队列里、脏 bucket 仍在」这一真机故障态（每 30 秒一条 ClosedChannelException）。
   */
  void killChannelForTest() throws IOException {
    channel.close();
  }

  private void closeQuietly() {
    try {
      channel.close();
    } catch (IOException ignored) {
      // 关闭失败无可补救：交给操作系统回收
    }
    closed = true;
  }

  private static void closeQuietly(FileChannel channel) {
    try {
      channel.close();
    } catch (IOException ignored) {
      // 打开失败后的关闭异常无需上报
    }
  }

  /** 重新打开底层通道（{@link #compact} 用临时文件替换后调用），并重新取文件锁。 */
  private void reopenChannel() throws IOException {
    channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ,
        StandardOpenOption.WRITE);
    LockHold hold = acquireLock(channel);
    this.lock = hold.lock();
    if (hold.occupied()) {
      // 替换后（若还能替换成功）锁已被别的进程/同一 JVM 的旧实例抢走：同样停用读写，避免与对方互相踩
      this.lockUnavailable = true;
      warnLockUnavailableOnce(hold.sameJvm());
    } else {
      this.lockUnavailable = false;
    }
  }

  /** 尽力删除一个文件；失败只忽略（临时文件删除失败不影响功能）。 */
  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Throwable ignored) {
      // 删除失败无副作用：启动期的 *.tmp 兜底扫描会再清理一次
    }
  }

  // ------------------------------------------------------------------ 内部

  private static int bucketIndex(int chunkIndex) {
    return BufferedLinearV3Format.bucketIndex(chunkIndex);
  }

  private static int slotInBucket(int chunkIndex) {
    return chunkIndex & (BufferedLinearV3Format.BUCKET_SIZE - 1);
  }

  private static final int RECORD_HEADER_SIZE = Integer.BYTES * 2;

  private record RecordHeader(int rawLength, int compressedLength) {
  }

  /** 打开、读取、计数及压缩共用边界判定。先校验剩余空间，避免损坏偏移相加时溢出。 */
  private RecordHeader readRecordHeader(long offset) throws IOException {
    if (offset < BufferedLinearV3Format.DATA_AREA_OFFSET || offset > fileSize - RECORD_HEADER_SIZE) {
      return null;
    }
    ByteBuffer buffer = ByteBuffer.wrap(readAt(channel, offset, RECORD_HEADER_SIZE));
    int rawLength = buffer.getInt();
    int compressedLength = buffer.getInt();
    // 单槽有效负载至多 16 MiB。即便压缩后略有膨胀，也不应按损坏的长度分配巨型数组。
    if (!rawLengthWithinFileBudget(rawLength) || compressedLength <= 0
        || compressedLength > BufferedLinearV3Format.MAX_RAW_SIZE
        || compressedLength > fileSize - offset - RECORD_HEADER_SIZE) {
      return null;
    }
    return new RecordHeader(rawLength, compressedLength);
  }

  /** 只有已完整读入的坏记录才降级为空槽。通道异常交给上层，尤其不能据此替换原文件。 */
  private BufferedLinearV3Format.Entry[] readRecord(long offset, RecordHeader header)
      throws IOException {
    byte[] compressed = readAt(channel, offset + RECORD_HEADER_SIZE, header.compressedLength());
    try {
      byte[] raw = BufferedLinearV3Format.decompress(compressed, header.rawLength(), compression);
      return BufferedLinearV3Format.decodeBucket(raw, hashSeed);
    } catch (IOException | RuntimeException corrupt) {
      return new BufferedLinearV3Format.Entry[BufferedLinearV3Format.BUCKET_SIZE];
    }
  }

  private BufferedLinearV3Format.Entry[] ensureLoaded(int bucket) throws IOException {
    BufferedLinearV3Format.Entry[] bucketSlots = slots[bucket];
    if (bucketSlots != null) {
      loaded.get(bucket);
      return bucketSlots;
    }
    RecordHeader header = readRecordHeader(positions[bucket]);
    bucketSlots = header == null ? new BufferedLinearV3Format.Entry[BufferedLinearV3Format.BUCKET_SIZE]
        : readRecord(positions[bucket], header);
    slots[bucket] = bucketSlots;
    loaded.put(bucket, Boolean.FALSE);
    // 正在加载的 bucket 不得被本轮驱逐（否则返回给调用方的数组会变成孤儿、后续写入丢失）
    evictIfNeeded(bucket);
    return bucketSlots;
  }

  /**
   * 桶头 {@code rawLength} 是否落在「按整文件大小放大的合理上界」内（见 {@link #MAX_RAW_LENGTH_RATIO}）。
   * 不满足即视为损坏/伪造头，由调用方 fail-open（该桶当空），<b>在分配任何解压缓冲之前</b>拦下。
   */
  private boolean rawLengthWithinFileBudget(int rawLength) {
    return rawLength > 0 && rawLength <= BufferedLinearV3Format.MAX_RAW_SIZE
        && (rawLength + MAX_RAW_LENGTH_RATIO - 1) / MAX_RAW_LENGTH_RATIO <= fileSize;
  }

  /**
   * 统计本区域文件里磁盘上已有的条目数：只读各非空 bucket 的字节流并数「槽位长度前缀」，
   * <b>不</b>把桶载入内存缓存、不解码条目负载、不触发脏桶落盘。
   *
   * <p>与逐个 {@code get(chunkIndex)} 的区别（这正是本方法存在的理由）：后者会把整份区域文件的
   * 桶全部解码进 LRU，可能把<b>别的</b>区域文件的脏桶挤出去写盘，还顺带产生大量负载数组垃圾；
   * 启动期只为「把已有条目数补进近似计数」不值得付这些代价。
   *
   * <p>fail-open：单个 bucket 损坏只少计它自己（计数偏小只影响写入上限的保守度，不影响缓存读写）。
   */
  int countEntriesOnDisk() {
    if (lockUnavailable) {
      return 0; // 该文件归其它进程所有：不读它的内容，计为 0（计数偏小只影响上限保守度）
    }
    if (compacting) {
      // 整文件重写进行中：偏移表正被重建，读它只会得到半新半旧的结果。返回 0（计数偏小只影响上限
      // 保守度）；调用方下次打开该句柄时会重新计数。
      return 0;
    }
    int count = 0;
    for (int bucket = 0; bucket < BufferedLinearV3Format.BUCKET_COUNT; bucket++) {
      if (positions[bucket] <= 0L) {
        continue;
      }
      try {
        RecordHeader header = readRecordHeader(positions[bucket]);
        if (header != null) {
          count += BufferedLinearV3Format.declaredEntryCount(header.rawLength());
        }
      } catch (IOException | RuntimeException exception) {
        // 结构损坏：只少计这一个桶
      }
    }
    return count;
  }

  /**
   * LRU 驱逐：脏 bucket 先落盘再释放，避免丢写入。
   *
   * @param pinned 本轮正在加载、<b>不得驱逐</b>的桶下标（{@code -1} = 无）。
   *               驱逐绝不能碰正在加载的桶，否则调用方持有的 {@code bucketSlots} 会变成孤儿数组、
   *               随后的写入丢失（且会留下「脏标记在、slots 为 null」的不一致态）。
   */
  private void evictIfNeeded(int pinned) {
    if (compacting) {
      return;
    }
    while (loaded.size() > bucketCacheSize) {
      int victim = selectEvictableVictim(pinned);
      if (victim < 0) {
        // 当前没有「可安全驱逐」的桶（剩下的全是脏且落盘失败）：放弃本轮。
        // 这些桶必须留在 loaded 记账内——若把它们移出却不释放 slots，就会脱离 LRU 记账，
        // 使实际内存桶数突破 bucketCacheSize（旧缺陷正是如此）；等下次 flush/close 再重试落盘。
        return;
      }
      // 先确认能安全移除再移除，保证不变式：桶要么在 loaded 记账内，要么 slots 已释放。
      loaded.remove(victim);
      slots[victim] = null;
    }
  }

  /**
   * 选一个「可安全驱逐」的牺牲桶（按 LRU 序从最久未用者开始；跳过 {@code pinned}）：
   * 非脏桶无需落盘可直接释放；脏桶先尝试落盘，<b>失败则跳过它另选</b>——绝不把它移出
   * {@code loaded}，否则它会脱离 LRU 记账但 {@code slots} 仍在内存里，实际桶数会突破上限；
   * 同时保留其脏标记，以便下次 flush/close 重试。
   *
   * @return 可安全移除的桶下标；{@code -1} 表示当前没有可安全驱逐的桶
   */
  private int selectEvictableVictim(int pinned) {
    // 第一趟：优先选「干净」的牺牲桶——驱逐它不需要任何磁盘 IO。
    // 为什么必须先找干净的：本方法也会被<b>读路径</b>调用（载入新桶时的 LRU 驱逐），而下面那条
    // 「脏桶先落盘再驱逐」的路径会同步执行 flushBucket（encodeBucket + zstd 压缩 + append 写）
    // 与 writePosTable——一次区块读取就可能内联一次桶压缩与磁盘写，足以击穿 50 ms 读预算
    // （超时即记未命中 → 上层回退整块重写，命中率下降）。先挑干净的即可在绝大多数情况下完全避开它。
    // 直接遍历 loaded：循环体只读 dirty/slots（不触碰 loaded），无需先复制 keySet 快照。
    for (Integer candidate : loaded.keySet()) {
      if (candidate != pinned && (!dirty[candidate] || slots[candidate] == null)) {
        return candidate;
      }
    }
    // 第二趟：已加载的桶全是脏的（写入密集期），只能落盘后驱逐——脏数据必须先写入，否则丢失。
    // 逐个尝试（某个桶落盘失败时保留其脏标记并换下一个），全部失败才放弃本轮驱逐。
    for (Integer candidate : loaded.keySet()) {
      if (candidate == pinned || !dirty[candidate] || slots[candidate] == null) {
        continue;
      }
      try {
        if (!flushBucket(candidate)) {
          // 该桶含超限负载（写不出去、读侧本来也判损坏）：保留脏标记，换下一个候选
          continue;
        }
        writePosTable();
        // 与 flushDirty 同口径：偏移表写成功后才清 dirty（失败则保持为真、下轮重试，避免新副本成为孤儿）
        setDirty(candidate, false);
        // 驱逐落盘后旧副本成为垃圾：与 flushDirty/compact 口径一致地重算垃圾字节数，
        // 否则压缩回收的「垃圾占比」判定会低估，垃圾迟迟得不到回收
        garbageBytes = Math.max(0L,
            fileSize - BufferedLinearV3Format.DATA_AREA_OFFSET - liveBytes);
        return candidate;
      } catch (IOException exception) {
        // 落盘（或偏移表写入）失败：保留脏标记与内存态，等下次 flush/close 再试；跳过它另选
      }
    }
    return -1;
  }

  private void writePosTable() throws IOException {
    writeFully(channel, ByteBuffer.wrap(BufferedLinearV3Format.encodePosTable(positions)),
        BufferedLinearV3Format.POS_TABLE_OFFSET);
  }

  private static void writeFully(FileChannel channel, ByteBuffer buffer, long startOffset)
      throws IOException {
    long offset = startOffset;
    while (buffer.hasRemaining()) {
      int written = channel.write(buffer, offset);
      if (written <= 0) {
        throw new IOException("写入区域文件失败（偏移 " + offset + "）");
      }
      offset += written;
    }
  }

  /**
   * 定长随机读。
   *
   * <p><b>失败分类</b>：读到文件尾（{@code read < 0}）说明文件比结构要求的短 ⇒ 截断，抛
   * {@link CorruptFileException}（结构损坏，调用方按 fail-open 处理：单桶丢弃、头部/偏移表则由
   * {@code open} 就地重建）；通道本身读失败仍抛普通 {@link IOException}（环境问题，
   * <b>绝不据此重写或删除文件</b>——调用方必须让它上抛到退避路径，而不是当成损坏去重建）。
   *
   * <p><b>不允许 0 字节进展</b>：阻塞式 {@code FileChannel} 在有剩余空间时不会返回 0，一旦返回 0 说明
   * 通道处于无法推进的状态；旧写法会在这里无限循环，把唯一的磁盘线程永久钉死。
   */
  // 声明里同时列出两个类型不是冗余：CorruptFileException 是「已分类的结构损坏」，普通 IOException 是
  // 「通道/文件系统故障」。分开声明让调用方可以只捕获前者（例如 loadIndex 只丢被截断的那个桶），
  // 而不会因为「声明的只有 IOException」被迫把两者写进同一个 catch（那正是本类曾经踩过的坑）。
  private static byte[] readAt(FileChannel channel, long startOffset, int length)
      throws CorruptFileException, IOException {
    byte[] out = new byte[length];
    ByteBuffer buffer = ByteBuffer.wrap(out);
    long offset = startOffset;
    while (buffer.hasRemaining()) {
      int read = channel.read(buffer, offset);
      if (read < 0) {
        throw new CorruptFileException("区域文件在偏移 " + offset + " 处意外结束（应读 " + length
            + " 字节，起始 " + startOffset + "）：文件被截断");
      }
      if (read == 0) {
        throw new IOException("区域文件读取无进展（偏移 " + offset + "）：通道可能已失效");
      }
      offset += read;
    }
    return out;
  }
}
