package net.mikumc.mikuxraynet.occlusion;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntPredicate;

/**
 * 遮挡数据仓库：{@code (chunkX, sectionY, chunkZ) -> SectionOcclusion} 的单写多读存放处。
 *
 * <p><b>写入方</b>（建表：反矿透解码工作线程；单格 / 批量补丁：方块变更处）——所有写入都在本类的
 * {@link #writeMutex} 内串行，使「读—改—写」这类复合操作（单格补丁）具备原子性。
 * {@link #setBlockOccluding} 需要先取旧值再写新值，若与并发建表交错会把一格补丁写丢；
 * {@link #setBlocksOccluding} 则让一个方块变更包的全部坐标共用一次加锁（见其 javadoc），
 * 因此该互斥是所有写入路径的公共闸门，而不只是补丁路径。
 *
 * <p><b>读取方</b>（异步射线线程）——不取 {@link #writeMutex}，走 {@link SwmrLongMap} 的乐观读；
 * 因此射线遍历可以无锁并发，代价仅是「读到写入途中的旧值」——对本模块无害（少一格遮挡 = 偏可见，
 * 属安全方向）。
 *
 * <p><b>null 语义</b>：表里没有某 section（{@code section(...) == null}）＝缺数据，实体射线按「不计遮挡」
 * 处理（显形侧则按遮挡，见 {@link SectionOcclusion}）。「已知全不遮挡」写 {@link EmptyOcclusion#INSTANCE}，
 * 与 null（未知）刻意区分，使覆盖率指标不被全空气段稀释。
 */
public final class OcclusionStore implements OcclusionRay.Lookup {

  /**
   * 写入串行闸门。顺序恒为 {@code writeMutex -> SwmrLongMap 内部写锁}，不与任何读路径成环。
   */
  private final Object writeMutex = new Object();

  private final SwmrLongMap<SectionOcclusion> sections;

  /**
   * 补丁代次（全局单调递增）：每次方块变更补丁落库 +1。
   *
   * <p><b>为什么需要代次而不是时间戳</b>：只需要「有没有在某个时刻之后被补丁写过」这一个二值信息，
   * 单调计数比较即可，且不受系统时钟回拨影响。
   */
  private final AtomicLong patchSequence = new AtomicLong();

  /**
   * 每 section 最后一次被补丁写过时的代次（键 = 打包的 section 键）。
   *
   * <p>只在 {@link #writeMutex} 内写入（与 section 数据的写入同序），读取（建表前的快照）不加锁：
   * CHM 的写有 release、读有 acquire 语义，读到新代次即保证对应的补丁写入已对本线程可见。
   * 条目只活到该段下一次整列发布 / 摘除，规模 ≈ 已加载区块里被补丁过的段数。
   */
  private final ConcurrentHashMap<Long, Long> patchStamps = new ConcurrentHashMap<>();

  // 同一旧几何可能由多个玩家的工作任务先后发布。成功回放不消费记录；按段卸载或按插入序回收。
  private static final int MAX_REPLAY_SECTIONS = 8192;
  private final LinkedHashMap<Long, PatchReplay> patchReplay = new LinkedHashMap<>(); // writeMutex 内访问

  /** 每格只需区分未改、改为空、改为遮挡。每页两层 Y，按需分配。 */
  private static final class PatchReplay {
    private static final int WORDS_PER_PAGE = 8;
    private final long[][] pages = new long[BitmapOcclusion.WORD_COUNT / WORDS_PER_PAGE][];

    void record(int cell, boolean occluding) {
      int word = cell >>> 6;
      int pageIndex = word / WORDS_PER_PAGE;
      long[] page = pages[pageIndex];
      if (page == null) {
        page = pages[pageIndex] = new long[2 * WORDS_PER_PAGE];
      }
      int slot = (word % WORDS_PER_PAGE) * 2;
      long bit = 1L << (cell & 63);
      page[slot] |= bit;
      if (occluding) {
        page[slot + 1] |= bit;
      } else {
        page[slot + 1] &= ~bit;
      }
    }

    SectionOcclusion applyTo(SectionOcclusion base) {
      long fill = base.isSolid() ? -1L : 0L;
      long[] original = base instanceof BitmapOcclusion bitmap ? bitmap.rawWords() : null;
      long[] merged = null;
      for (int p = 0; p < pages.length; p++) {
        long[] page = pages[p];
        if (page == null) {
          continue;
        }
        for (int w = 0; w < WORDS_PER_PAGE; w++) {
          int index = p * WORDS_PER_PAGE + w;
          long before = original == null ? fill : original[index];
          long after = (before & ~page[2 * w]) | page[2 * w + 1];
          if (before == after) {
            continue;
          }
          if (merged == null) {
            merged = original == null ? new long[BitmapOcclusion.WORD_COUNT] : original.clone();
            if (fill != 0L) {
              Arrays.fill(merged, fill);
            }
          }
          merged[index] = after;
        }
      }
      return merged == null ? base : BitmapOcclusion.fromOwnedWords(merged);
    }
  }

  public OcclusionStore() {
    this(256);
  }

  /** 以「期望驻留 section 数」构造，减少扩容次数。 */
  public OcclusionStore(int expectedSections) {
    this.sections = new SwmrLongMap<>(Math.max(16, expectedSections));
  }

  /**
   * 该仓库是否已随世界卸载被关闭。
   *
   * <p><b>为什么需要</b>：世界卸载时 {@link OcclusionStores#removeWorld} 会摘除并清空旧仓库，
   * 但改写工作线程可能仍持有该仓库引用并在摘除之后继续写入——那张「旧世界的表」会被同名新世界读到，
   * 旧世界的实心石头被当成新世界几何（该显示却多藏）。关闭后所有写入直接丢弃，等新世界的区块重新发布。
   */
  private volatile boolean closed;

  /** 该仓库是否已关闭（见 {@link #closed}）。 */
  public boolean isClosed() {
    return closed;
  }

  /** 关闭并清空：先置关闭标记（阻断在途写入），再释放内容。 */
  void closeAndClear() {
    this.closed = true;
    clear();
  }

  // ------------------------------------------------------------------
  // 读（无锁乐观读）
  // ------------------------------------------------------------------

  /**
   * 读取某 section 的遮挡数据；<b>越界 sectionY 一律返回 {@code null}（缺数据），绝不抛异常</b>。
   *
   * <p>本方法是射线与显形可见性判定的热路径（每跨一个 section 一次），调用方按「查不到条目」分流语义：
   * 实体侧按不遮挡（fail-open，少藏）、显形侧按遮挡（严格，不显形）。
   * {@link SectionKey#packSection} 会对越界 sectionY 抛 {@link IllegalArgumentException}，而
   * {@link SectionKey} 的成文契约是「调用方（射线/建表）对异常一律按 fail-open 处理」——因此必须在这里
   * 就地转成 {@code null} 才与契约一致。旧实现让异常冒到 {@code BitmapVisibility} /
   * {@code OcclusionEngine} 之外，命中时会把<b>整轮</b>例行巡检打掉（而不是只跳过该坐标），
   * 每轮还刷一条限流日志，与「缺数据 = 按遮挡处理」的注释承诺不符。
   *
   * <p><b>只拦 Y</b>：方块坐标是 {@code int}，{@code x >> 4} / {@code z >> 4} 的取值必然落在
   * {@code [HORIZONTAL_MIN, HORIZONTAL_MAX]}（int 的极值除以 16 恰好等于 28 位边界，见
   * {@code OcclusionStoreTest#horizontalChunkCoordsFromBlockCoordsAlwaysFitSectionKey}）；
   * 而 {@code y >> 4} 可达 ±1.34 亿，远超 8 位 sectionY 的可表示范围（自定义超高/超低世界）。
   */
  @Override
  public SectionOcclusion section(int chunkX, int sectionY, int chunkZ) {
    if (sectionY < SectionKey.SECTION_Y_MIN || sectionY > SectionKey.SECTION_Y_MAX) {
      // 越界 = 该段不存在，与「表里没有条目」同一语义（显形侧按遮挡、实体侧按不遮挡）
      return null;
    }
    return sections.get(SectionKey.packSection(chunkX, sectionY, chunkZ));
  }

  /** 当前驻留的 section 条目数（诊断用，近似值）。 */
  public int loadedSectionCount() {
    return sections.size();
  }

  // ------------------------------------------------------------------
  // 写（串行化）
  // ------------------------------------------------------------------

  /**
   * 覆盖写入某 section 的遮挡数据。
   *
   * <p><b>测试专用豁免</b>：生产写入一律走 {@link #restoreColumn}（整列覆盖，见其 javadoc），
   * 本方法当前仅单测在用，保留以免破坏测试。
   *
   * @param data 遮挡数据；{@code null} 表示缺数据，已知全空用 {@link EmptyOcclusion#INSTANCE}
   */
  public void replaceSection(int chunkX, int sectionY, int chunkZ, SectionOcclusion data) {
    synchronized (writeMutex) {
      long key = SectionKey.packSection(chunkX, sectionY, chunkZ);
      if (data == null) {
        sections.remove(key);
      } else {
        sections.put(key, data);
      }
    }
  }

  /**
   * 单格补丁：把某世界坐标方块标为遮挡/不遮挡（方块变更处调用）。
   *
   * <p>必要时升级/降级表示：全不遮挡的段被写入第一格遮挡 → 新建位图；整段全遮挡的
   * {@link SolidOcclusion} 被清掉一格 → 降级为位图；位图清空后保留已知空段。这些转换都在
   * {@link #writeMutex} 内完成，与并发建表不会互相覆盖。
   *
   * @param occluding 变更后该方块是否遮挡
   */
  public void setBlockOccluding(int x, int y, int z, boolean occluding) {
    // 保持单格入口「显式拒绝越界坐标」的语义（批量入口对越界格是「跳过继续」）：
    // 先做一次带校验的 pack，越界即抛 IllegalArgumentException。
    SectionKey.packSection(x >> 4, y >> 4, z >> 4);
    // 委托批量入口：让单格补丁与批量补丁共用同一条「写活表 + 记戳 + 记录回放格」路径，
    // 不再出现「单格入口绕过回放」的语义分叉（该重载当前仅单测使用）。
    setBlocksOccluding(new int[] {x}, new int[] {y}, new int[] {z}, new boolean[] {occluding}, 1);
  }

  /**
   * 批量单格补丁：整批只取一次 {@link #writeMutex}（显式给定本次有效格数）。
   *
   * <p><b>为什么必须要有批量入口</b>：一个 {@code MULTI_BLOCK_CHANGE} 包最多带 4096 个坐标，逐格调用
   * {@link #setBlockOccluding} 就是 4096 次加解锁。而同一把锁还被解码工作线程的整列建表
   * （{@link #restoreColumn}）与区块卸载（{@link #removeColumn}）持有，封包线程会与它们反复竞争：
   * 既把建表那侧的长临界区切碎，又让网络线程在锁上停顿成千上万次。整批只取一次锁后，锁次数从 4096
   * 降到 1，临界区变成一段连续的内存写入——这正是「网络线程零计算、少阻塞」纪律的落点。
   *
   * <p><b>为什么单独带 {@code count}</b>：补丁热路径改用了线程本地复用的数组（见
   * {@code OcclusionPatchListener}），数组长度通常大于本次有效格数，不能再拿 {@code xs.length}
   * 当批量边界——否则会把上一包残留的坐标一起应用（把补丁写到错误的几何上）。
   *
   * <p><b>越界语义</b>：单格的越界判定仍由 {@link SectionKey#packSection} 权威给出（抛
   * {@link IllegalArgumentException}）。本方法<b>跳过</b>该格、继续处理后面的格，而不是让整批失败——
   * 一个坏坐标不该连累同包其余 4095 格；跳过的格数由调用方计入失败计数。
   *
   * <p><b>补丁戳</b>：每个「被本批坐标覆盖」的 section 记一次代次（同一段在批内只写一次 CHM），
   * 使随后到来的整列建表知道这一段期间被补丁改过、不能用更早的几何覆盖它。
   *
   * @return 实际应用的格数；越界坐标被跳过（不写入），由调用方计入失败计数
   */
  public int setBlocksOccluding(int[] xs, int[] ys, int[] zs, boolean[] occluding, int count) {
    if (closed || xs == null || ys == null || zs == null || occluding == null || count <= 0) {
      return 0;
    }
    if (count > xs.length || count > ys.length || count > zs.length || count > occluding.length) {
      return 0;
    }
    int applied = 0;
    long stamp = 0L;
    long lastKey = 0L;
    boolean stamped = false;
    // 回放条目的单段缓存（见 replayFor）：相邻格通常同段，避免逐格一次 CHM 查找 + Long 装箱
    PatchReplay replay = null;
    long replayKey = 0L;
    synchronized (writeMutex) {
      for (int i = 0; i < count; i++) {
        long key;
        try {
          key = SectionKey.packSection(xs[i] >> 4, ys[i] >> 4, zs[i] >> 4);
        } catch (IllegalArgumentException outOfRange) {
          // 越界坐标：本格不写入，继续处理后面的格（整批不因一格被拒而回滚）
          continue;
        }
        // 无几何时只留补丁，不把其余格误当成已知空气。
        applyCellLocked(key, xs[i], ys[i], zs[i], occluding[i]);
        if (replay == null || key != replayKey) {
          replayKey = key;
          replay = replayFor(key);
        }
        replay.record(SectionOcclusion.packLocal(xs[i], ys[i], zs[i]), occluding[i]);
        applied++;
        // 段戳：同一 section 在批内只写一次（MULTI_BLOCK_CHANGE 恒为同一段，故通常只有 1 次 CHM 写）
        if (stamp == 0L) {
          stamp = patchSequence.incrementAndGet();
        }
        if (!stamped || key != lastKey) {
          patchStamps.put(key, stamp);
          lastKey = key;
          stamped = true;
        }
      }
    }
    return applied;
  }

  /**
   * 取整列各 section 的补丁戳快照（{@code 0} = 该段自上次整列发布 / 摘除以来未被补丁写过）。
   *
   * <p><b>用途</b>：建表在解码之后还要花 1~3 ms 构建位图，这段时间里方块补丁会把新状态写进活表；
   * 发布前用它逐段比较，戳变了的段跳过覆盖，避免把更新的补丁状态覆盖成「解码时刻的旧几何」
   * （那会让刚挖开的墙继续保持遮挡，属于「该显示却多藏」）。
   *
   * <p>成本：每列一次 {@code long[sectionCount]} 分配 + sectionCount 次 CHM 读（主世界 24 次）。
   * 它现在由封包链路在<b>持包线程</b>为每个待改写区块包取一次（见
   * {@code ObfuscationProcessor#capturePatchStamps}），因此「命中缓存、不需要建表」的包也会白取一次——
   * 这是刻意取舍：快照只有取得足够早，才能把「封包生成 → worker 解码」这段（排队 + 区域线程 hop，
   * 常态 1~10 ms）里落库的方块补丁挡在发布覆盖之外；白付的只是 24 次 CHM 读 + 约 192 B 短命数组，
   * 相比「补丁被解码时刻的旧几何吞掉」（该显示却多藏）的代价可以忽略。
   *
   * @return 长度 {@code sectionCount} 的数组，下标即 section 偏移
   */
  public long[] patchStamps(int chunkX, int minSectionY, int chunkZ, int sectionCount) {
    int count = Math.max(0, sectionCount);
    long[] stamps = new long[count];
    for (int i = 0; i < count; i++) {
      Long stamp = patchStamps.get(SectionKey.packUnchecked(chunkX, minSectionY + i, chunkZ));
      stamps[i] = stamp == null ? 0L : stamp;
    }
    return stamps;
  }

  /**
   * 遮挡补丁的当前代次（全局单调递增，每个被补丁改写的批次 +1）。
   *
   * <p>供「运动跳过」之类的缓存失效判断使用：代次变了就说明几何可能变了，不能沿用旧结论。
   * 与 {@link #patchStamps} 不同，它是一次 O(1) 读，不需要按 section 查询。
   */
  public long patchGeneration() {
    return patchSequence.get();
  }

  private PatchReplay replayFor(long key) {
    PatchReplay replay = patchReplay.get(key);
    if (replay == null) {
      if (patchReplay.size() == MAX_REPLAY_SECTIONS) {
        patchReplay.pollFirstEntry();
      }
      replay = new PatchReplay();
      patchReplay.put(key, replay);
    }
    return replay;
  }

  /** 在同一写锁内先合并后发布；无锁读取者不会看到一份尚未补齐的新几何。 */
  private void publishSection(long key, SectionOcclusion base) {
    if (base == null) {
      sections.remove(key);
    } else {
      PatchReplay replay = patchReplay.get(key);
      sections.put(key, replay == null ? base : replay.applyTo(base));
    }
    patchStamps.remove(key);
  }

  private void applyCellLocked(long key, int x, int y, int z, boolean occluding) {
    SectionOcclusion current = sections.get(key);
    if (current == null) {
      return;
    }
    BitmapOcclusion bitmap;
    if (current.isEmpty()) {
      if (!occluding) {
        return;
      }
      bitmap = new BitmapOcclusion();
    } else if (current.isSolid()) {
      if (occluding) {
        return;
      }
      bitmap = BitmapOcclusion.solid();
    } else {
      bitmap = (BitmapOcclusion) current;
    }
    bitmap.setOccluding(x, y, z, occluding);
    if (bitmap.isEmpty()) {
      sections.put(key, EmptyOcclusion.INSTANCE);
    } else if (bitmap != current) {
      sections.put(key, bitmap);
    }
  }

  /**
   * 摘除某 section 的遮挡数据（连同它的补丁戳）。
   *
   * <p><b>测试专用豁免</b>：生产上的摘除都是整列/整表粒度——区块卸载走 {@link #removeColumn}、
   * 世界卸载与停用走 {@link #clear}；本方法当前仅单测在用，保留以免破坏测试。
   */
  public void removeSection(int chunkX, int sectionY, int chunkZ) {
    synchronized (writeMutex) {
      long key = SectionKey.packSection(chunkX, sectionY, chunkZ);
      sections.remove(key);
      patchStamps.remove(key);
      patchReplay.remove(key);
    }
  }

  /**
   * 整列覆盖写入（<b>不做补丁戳比较</b>，等价于旧行为）。
   *
   * <p><b>测试专用豁免</b>：生产路径已不再用它——建表走带戳快照的
   * {@link #restoreColumn(int, int, int, SectionOcclusion[], long[])}，缓存命中走
   * {@link #restoreMissingColumn}（只补缺失段）；本重载当前仅单测在用，保留以免破坏测试。
   */
  public void restoreColumn(int chunkX, int minSectionY, int chunkZ, SectionOcclusion[] column) {
    restoreColumn(chunkX, minSectionY, chunkZ, column, null);
  }

  /**
   * 整列覆盖写入（带补丁戳快照，见 {@link #patchStamps}）。
   *
   * <p><b>为什么必须比较戳</b>：建表在解码之后、发布之前还有 1~3 ms 的位图构建窗口，这期间落库的
   * 方块补丁已经把新状态写进活表；若此处无条件覆盖，补丁就会被「解码时刻的几何」吞掉
   * （刚挖开的墙仍被判遮挡 → 该显示却多藏）。因此逐段比较：该段现有戳非 0 且与快照不同
   * ⇒ 期间有补丁落库 ⇒ <b>跳过覆盖</b>，保留含补丁的活位图。
   *
   * <p><b>戳为空时照常发布</b>：空戳说明该列被 {@link #removeColumn}/{@link #clear} 摘除过（不是补丁），
   * 此时必须恢复数据，否则该段会退回「缺数据 = 遮挡」，把玩家眼前的矿永久藏住。
   *
   * <p><b>只有「活表里确有该段数据」才允许跳过</b>：戳只记录「该段被补丁覆盖过」，而<b>打断</b>类补丁
   * 在「活表里本无该段」时不会建条目（{@code applyCellLocked} 早退），却仍会记戳。若此时也跳过，
   * 这轮整列发布结束后该段依然为空 → 显形侧按「缺数据 = 遮挡」判定 → 该段内的矿永不显形。
   * 因此跳过条件是「戳变了 <b>且</b> 活表有数据」；戳变了但没有数据时照常发布（没有补丁状态可保，
   * 宁可写入解码时刻的几何，也不能让整段留空）。
   *
   * @param stamps 建表前取的戳快照；{@code null} = 不做比较（等价于旧行为）
   * @return 因期间有补丁而被跳过覆盖的段数（调用方计入 RewriteStats.occlusionPublishSkipped 供诊断）
   */
  public int restoreColumn(int chunkX, int minSectionY, int chunkZ, SectionOcclusion[] column,
      long[] stamps) {
    if (closed) {
      return 0; // 世界已卸载：丢弃本次发布（见 closed 字段说明）
    }
    int skipped = 0;
    synchronized (writeMutex) {
      for (int i = 0; i < column.length; i++) {
        int sectionY = minSectionY + i;
        if (sectionY < SectionKey.SECTION_Y_MIN || sectionY > SectionKey.SECTION_Y_MAX) {
          continue;
        }
        long key = SectionKey.packSection(chunkX, sectionY, chunkZ);
        if (stamps != null && i < stamps.length) {
          Long current = patchStamps.get(key);
          if (current != null && current.longValue() != stamps[i] && sections.get(key) != null) {
            // 已建表的段在快照后收到过补丁，活表已有最新值。
            skipped++;
            continue;
          }
        }
        publishSection(key, column[i]);
      }
    }
    return skipped;
  }

  /**
   * <b>只补齐缺失段</b>的整列恢复（缓存命中路径专用）：活表里已存在的段一律不动，只发布缺失段。
   *
   * <p><b>为什么只补缺失</b>：
   * <ul>
   *   <li>已存在的段可能已被更晚的方块补丁原地改写过，用旧负载覆盖会把补丁抹掉（该显示却多藏）；</li>
   *   <li>不能用「首个 section 存在 ⇒ 整列存在」这种列级探针：补丁只建出单段时会把整列误判为已存在，
   *       其余段永久缺失 → 显形侧「缺数据 = 遮挡」→ 矿永不显形。</li>
   * </ul>
   *
   * <p>逐段独立判断既不需要快照、也不依赖列级探针：缺哪段补哪段，已有的段原样保留。
   *
   * @param column 已解码的整列遮挡数据（下标 = {@code minSectionY} 起的偏移）
   * @return 实际补入的段数（0 = 整列都已存在，本次什么都没改）
   */
  public int restoreMissingColumn(int chunkX, int minSectionY, int chunkZ,
      SectionOcclusion[] column) {
    if (closed) {
      return 0;
    }
    // 无锁预检：绝大多数缓存命中时整列都已存在，先做一次乐观读扫描，避免每个命中都去抢
    // writeMutex（该锁同时被整列建表与方块补丁持有，命中路径是高频的）。只有真的发现缺段才进锁；
    // 预检与加锁之间若恰好有段被摘除，本次会漏补，但下一次命中会补上（方向安全）。
    if (!hasMissingSection(chunkX, minSectionY, chunkZ, column.length)) {
      return 0;
    }
    int filled = 0;
    synchronized (writeMutex) {
      for (int i = 0; i < column.length; i++) {
        int sectionY = minSectionY + i;
        if (sectionY < SectionKey.SECTION_Y_MIN || sectionY > SectionKey.SECTION_Y_MAX) {
          continue;
        }
        long key = SectionKey.packSection(chunkX, sectionY, chunkZ);
        if (sections.get(key) != null || column[i] == null) {
          continue;
        }
        publishSection(key, column[i]);
        filled++;
      }
    }
    return filled;
  }

  /**
   * 只读预检：该列是否存在任一缺失段（无锁乐观读）。
   *
   * <p>两个用途：缓存命中的恢复路径用它跳过「整列都已存在」时的整列解码与写锁；
   * {@link #restoreMissingColumn} 用它避免每次命中都抢 writeMutex。
   */
  public boolean hasMissingSection(int chunkX, int minSectionY, int chunkZ, int sectionCount) {
    for (int i = 0; i < sectionCount; i++) {
      int sectionY = minSectionY + i;
      if (sectionY < SectionKey.SECTION_Y_MIN || sectionY > SectionKey.SECTION_Y_MAX) {
        continue;
      }
      if (sections.get(SectionKey.packSection(chunkX, sectionY, chunkZ)) == null) {
        return true;
      }
    }
    return false;
  }

  /**
   * 摘除整列（某区块的全部 section）；区块/世界卸载时调用。
   *
   * <p>逐 section 摘除覆盖 8 位 sectionY 的全部取值——不遍历整张表即可保证该列一条不剩。
   * 一次取写锁批量删（见 {@link SwmrLongMap#removeAll}）：一个区块通常只有二十来段建过表，
   * 若逐键各取一次写锁，就等于为主线程上的区块卸载付 256 次加解锁。
   */
  public void removeColumn(int chunkX, int chunkZ) {
    long[] keys = SectionKey.columnKeys(chunkX, chunkZ);
    synchronized (writeMutex) {
      sections.removeAll(keys);
      // 同列补丁戳一并摘除：只在区块卸载时清，让戳表规模 ≈ 已加载区块里被补丁过的段数。
      // 复用上面那份 256 键数组，不额外分配、也不遍历整张 CHM。
      for (long key : keys) {
        patchStamps.remove(key);
        patchReplay.remove(key);
      }
    }
  }

  /** 清空全部遮挡数据（停用/世界卸载/热重载时调用）。 */
  public void clear() {
    synchronized (writeMutex) {
      sections.clear();
      patchStamps.clear();
      patchReplay.clear();
    }
  }

  /**
   * 由「逐格方块状态 + 遮挡谓词」构建一段的遮挡数据（建表入口）。
   *
   * <p>委托 {@link BitmapOcclusion#fromStates}：全不遮挡返回 {@link EmptyOcclusion#INSTANCE}（共享单例，
   * 占表但零内存），全遮挡返回 {@link SolidOcclusion#INSTANCE}（共享单例），其余返回逐格位图。
   *
   * <p><b>测试专用豁免</b>：生产建表走 {@link BitmapOcclusion#fromStateLookup}（旁路生成，免逐格拷数组），
   * 本方法当前仅单测在用，保留以免破坏测试。
   */
  public static SectionOcclusion buildSection(int[] states, IntPredicate isOccluding) {
    return BitmapOcclusion.fromStates(states, isOccluding);
  }
}
