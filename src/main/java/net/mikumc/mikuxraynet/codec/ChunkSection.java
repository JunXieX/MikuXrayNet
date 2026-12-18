
package net.mikumc.mikuxraynet.codec;

import java.util.BitSet;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;
import io.netty.buffer.ByteBuf;
import net.mikumc.mikuxraynet.occlusion.BitmapOcclusion;
import net.mikumc.mikuxraynet.occlusion.EmptyOcclusion;
import net.mikumc.mikuxraynet.occlusion.SectionOcclusion;
import net.mikumc.mikuxraynet.occlusion.SolidOcclusion;

/**
 * 单个 16×16×16 section 的方块数据：方块计数、bitsPerBlock、调色板与位打包索引数组。
 *
 * <p>关键约束（与上游线格式一致，勿按「最优」改写）：
 * <ul>
 *   <li>bitsPerBlock=0 用单值调色板；读取时位宽 1 保留原值（兼容 FAWE 的非标准区块格式）；
 *       位宽 4..8 为间接调色板（{@code max(4, bitsPerBlock)} 仅对 4..8 是无操作）；
 *       位宽 2..3 视为非法编码并拒绝（旧实现静默归一化为 4 位，见 {@link #setBitsPerBlock} 注释）；
 *       位宽 &gt;8 为 direct（global）格式：<b>读取时保留声明位宽</b>（合法 9..{@value #MAX_DIRECT_BITS}，
 *       服务端按调色板规模选择，不必等于注册表位宽），只有本插件 {@link #grow(int, int)} 升 direct 时
 *       才取注册表位宽（见 {@link #setBitsPerBlock} 注释里的一手取证）；</li>
 *   <li>{@link #grow(int, int)} 升位时会把旧调色板索引整体重映射到新调色板，因此方块状态语义不变，
 *       但调色板索引顺序可能改变；</li>
 *   <li>元素序号为 {@code y << 8 | z << 4 | x}（共 4096 项）；</li>
 *   <li>{@link #write(ByteBuf)} 的字节布局：方块计数(short) → [流体计数(short)] → bitsPerBlock(byte)
 *       → 调色板 → [long 数组长度 VarInt] → long 数组。</li>
 * </ul>
 */
public class ChunkSection {

  private static final int SECTION_VOLUME = 4096;

  /**
   * 直接（direct/global）格式声明位宽的合法上界。
   *
   * <p>取自服务端 {@code SimpleBitStorage} 构造的 {@code Validate.inclusiveBetween(1, 32, bits)}
   * （Paper 26.3 字节码实测）。声明位宽由服务端按调色板规模选择，<b>不必等于注册表位宽</b>。
   */
  private static final int MAX_DIRECT_BITS = 32;

  private final RegistryAccessor registryAccessor;
  private final ChunkVersionFlags versionFlags;
  private final ChunkScratch scratch;

  private int blockCount;
  private int fluidCount;
  private int bitsPerBlock = -1;
  /** 是否被外部改写（供选择性 section 重编码判断“可原样搬运”）。 */
  private boolean modified;

  private Palette palette;
  private VarBitBuffer data;

  ChunkSection(ChunkCodec codec, ChunkScratch scratch) {
    this.registryAccessor = codec.registryAccessor();
    this.versionFlags = codec.versionFlags();
    this.scratch = scratch;

    this.setBitsPerBlock(0, true);
  }

  public RegistryAccessor registryAccessor() {
    return registryAccessor;
  }

  /** 所属区块的按线程复用 scratch，供调色板与位打包缓冲区借用数组。 */
  ChunkScratch scratch() {
    return scratch;
  }

  private void setBitsPerBlock(int bitsPerBlock, boolean grow) {
    if (this.bitsPerBlock != bitsPerBlock) {
      if (versionFlags.hasSingleValuePalette() && bitsPerBlock == 0) {
        this.bitsPerBlock = 0;
        this.palette = new SingleValuePalette(this, 0);
      } else if (!grow && bitsPerBlock == 1) {
        // 兼容第三方插件（如 FAWE）改写区块后产生的非法 bitsPerBlock == 1
        this.bitsPerBlock = bitsPerBlock;
        this.palette = new IndirectPalette(this.bitsPerBlock, this);
      } else if (!grow && (bitsPerBlock == 2 || bitsPerBlock == 3)) {
        // 位宽 2/3 只可能来自损坏数据或非标准写入：原版/Paper 的间接调色板下限就是 4 位，
        // 绝不会下发 2 或 3。旧实现把它静默归一化成 4 位继续读——可位打包是按「声明的位宽」
        // 写出的，归一化后每 long 项数与数组长度都会变，于是同一段字节会被<b>按错误位宽重新解释</b>：
        // 既读出错值，又会多读若干 long、把后续（群系容器/下一个 section）的字节吞进方块数据，
        // 最终解析错位。这是「碰巧能过」的静默错误，而非可用兼容（真正会发生的 FAWE 场景是
        // 上面单独保留的 bits==1）。因此与调色板重复值、越界 id 等其它非法编码一致：显式拒绝，
        // 交由上层解码 fail-open（放行原包、不改写）。
        //
        // 只对<b>读取</b>路径（!grow）生效：升位路径 grow() 会从 FAWE 兼容的 1 位逐级 +1 到 2、3，
        // 那是本插件自己产生的合法中间态，必须继续走下面的 max(4, bits) 直接跳到 4 位。
        throw new IllegalArgumentException("非法的 bitsPerBlock=" + bitsPerBlock
            + "（合法：0 单值 / 1 兼容档 / 4..8 间接 / >8 直接）");
      } else if (bitsPerBlock <= 8) {
        this.bitsPerBlock = Math.max(4, bitsPerBlock);
        this.palette = new IndirectPalette(this.bitsPerBlock, this);
      } else if (grow) {
        // 升位路径：8 位间接调色板写满（出现第 257 个不同状态）时由本插件自己发起，
        // 声明位宽取注册表位宽（能表示全部已知状态的最小位宽）。
        this.bitsPerBlock = registryAccessor.getMaxBitsPerBlockState();
        this.palette = new DirectPalette(this.bitsPerBlock);
      } else {
        // 读取路径：**直接格式的存储位宽由服务端按调色板规模决定，不必等于注册表位宽**。
        // 一手取证（Paper 26.3 字节码）：
        //   Strategy#getConfigurationForBitCount(bits)：bits>8 一律 new Configuration.Global(
        //       globalPaletteBitsInMemory, bits)——bitsInStorage 取声明值，bitsInMemory 才是注册表位宽；
        //   PalettedContainer#pack → Strategy#getConfigurationForPaletteSize → bitsInStorage，
        //       即出站封包的声明位宽随实际调色板规模变化（HashMapPalette 满 8 位时 onResize(9)）。
        // 因此 9..32 都是合法声明值（上界 32 来自 SimpleBitStorage 构造的
        // Validate.inclusiveBetween(1, 32, bits)）。旧实现要求「必须等于注册表位宽 15」，
        // 会把服务端合法下发的 16 位等 section 判为非法 → 整块 fail-open → 该区块 24 段全部不伪装，
        // 矿物以真实状态下发给透视端（真机 dump 实测：bitsPerBlock=16 应为 15）。
        //
        // 必须按声明位宽解包并重编码：位打包是按声明值写出的，按别的位宽重解释会读出错值、
        // 多读/少读若干 long，把后续（群系容器 / 下一个 section）的字节吞进方块数据；
        // 1.21.5+ 没有 long 数组长度字段可校验，错位没有任何内建校验能兜住。
        if (bitsPerBlock > MAX_DIRECT_BITS) {
          throw new IllegalArgumentException("非法的直接格式位宽 bitsPerBlock=" + bitsPerBlock
              + "（合法上界 " + MAX_DIRECT_BITS + "，见 SimpleBitStorage）");
        }
        this.bitsPerBlock = bitsPerBlock;
        this.palette = new DirectPalette(this.bitsPerBlock);
      }

      if (this.bitsPerBlock == 0) {
        this.data = new ZeroVarBitBuffer(4096);
      } else {
        this.data = new SimpleVarBitBuffer(this.bitsPerBlock, 4096,
            scratch.longs(SimpleVarBitBuffer.calculateArraySize(this.bitsPerBlock, 4096)));
      }
    }
  }

  int grow(int bitsPerBlock, int blockId) {
    int oldBits = this.bitsPerBlock;
    Palette oldPalette = palette;
    VarBitBuffer oldData = data;
    try {
      setBitsPerBlock(bitsPerBlock, true);
      // 必须按原有状态重新登记。直接格式的 idFor 也会检查位宽，避免高位被掩掉。
      for (int i = 0; i < SECTION_VOLUME; i++) {
        int state = oldPalette.valueFor(oldData.get(i));
        data.set(i, palette.idFor(state));
      }
      return palette.idFor(blockId);
    } catch (RuntimeException failure) {
      this.bitsPerBlock = oldBits;
      palette = oldPalette;
      data = oldData;
      throw failure;
    }
  }

  static int positionToIndex(int x, int y, int z) {
    // 段内坐标唯一实现见 SectionOcclusion.packLocal（不变量 16）；codec 分层可依赖 occlusion。
    return net.mikumc.mikuxraynet.occlusion.SectionOcclusion.packLocal(x, y, z);
  }

  public void setBlockState(int x, int y, int z, int blockId) {
    this.setBlockState(positionToIndex(x, y, z), blockId);
  }

  public void setBlockState(int index, int blockId) {
    int prevBlockId = this.getBlockState(index);
    int paletteIndex = this.palette.idFor(blockId);
    this.data.set(index, paletteIndex);
    this.modified = true;

    if (!registryAccessor.isAir(prevBlockId)) {
      --this.blockCount;

      if (registryAccessor.isFluid(prevBlockId)) {
        --this.fluidCount;
      }
    }

    if (!registryAccessor.isAir(blockId)) {
      ++this.blockCount;

      if (registryAccessor.isFluid(blockId)) {
        ++this.fluidCount;
      }
    }
  }

  public int getBlockState(int index) {
    return this.palette.valueFor(this.data.get(index));
  }

  public boolean isEmpty() {
    return this.blockCount == 0;
  }

  /**
   * 调色板级预筛：本 section 的<b>调色板条目</b>里是否存在满足 {@code test} 的方块状态。
   *
   * <p>只看调色板（O(条目数)），不逐格读 4096 次。返回 {@code false} 可安全整段跳过：方块的本地 id
   * 只能取自调色板，条目里一个都没有 ⇒ 整段必然不含；返回 {@code true} 只是「可能有」——间接调色板
   * 可能留有数据未引用的条目。这类查询一律不会把「其实含有」误判成 {@code false}。
   *
   * <p><b>直接调色板（{@code bitsPerBlock > 8}）恒返回 {@code true}</b>：它没有条目表（本地 id 即全局
   * 状态 id），无法在不扫描数据的前提下证明「不含」，因此保守不跳过，语义与不开预筛完全一致。
   */
  public boolean paletteCouldContain(IntPredicate test) {
    // 直接调色板没有条目表（size() 恒为 0），无法在不扫描数据的前提下证明「不含」，只能保守放行。
    // 必须先单独判它：下面「0 条目 ⇒ 返回 false」只适用于间接调色板。
    if (this.palette instanceof DirectPalette) {
      return true;
    }
    int entries = this.palette.size();
    if (entries == 0) {
      // 间接调色板读到 0 条目（只可能来自损坏/非原版写入）：条目表为空 ⇒ 数据里任何索引都取不到
      // 方块状态，整段必然不含目标方块，可安全跳过。这里**不能**沿用「保守返回 true」：那会让本段成为
      // 候选，随后逐格 getBlockState 在 IndirectPalette.valueFor 抛 IndexOutOfBoundsException，
      // 被上层 catch 成「整块区块 fail-open」——把本该照常改写的其余 section 一并放弃（该藏的矿全裸露）。
      // 返回 false 后该 section 保持未修改，由 ChunkSectionHolder.write 原样搬运它自己的原始字节，
      // 与 read() 里「空调色板按原样搬运、不改写」的既有口径一致。
      return false;
    }
    for (int id = 0; id < entries; id++) {
      if (test.test(this.palette.valueFor(id))) {
        return true;
      }
    }
    return false;
  }

  /**
   * 一次遍历完成两件事（<b>建遮挡位图</b>可选、<b>收集目标格索引</b>可选），供反矿透改写链路使用。
   *
   * <p><b>为什么合并</b>：建表与逐格扫描都要读同一份 {@code data}（每个候选段 4096 次）。分成两遍时
   * 位图建表约占改写耗时的 40%、逐格扫描约 28%；合并后只付一遍索引读取，两个判定各用一张
   * 「调色板条目 → 布尔」表，逐格不再做 {@code valueFor} 与谓词调用。
   *
   * <p><b>快路径（只在不需要收集目标时生效）</b>：间接调色板若「没有任何条目遮挡」→ 直接
   * {@link EmptyOcclusion}；「全部条目遮挡」→ 直接 {@link SolidOcclusion}。两者都不必逐格遍历——
   * 真实主世界列里全空气段与全实心段占多数，这条能整段省下 4096 次读取。
   *
   * <p><b>语义约束</b>：只读本段当前状态，绝不修改任何方块数据；位图必须反映<b>调用时刻</b>的几何
   * （调用方在改写之前调用）。直接调色板（{@code bitsPerBlock > 8}）没有条目表，退回逐格状态判定。
   *
   * @param occludingTable 遮挡谓词；{@code null} 表示不建位图（此时返回 {@code null}）
   * @param targetTable    目标方块谓词；{@code null} 表示不收集目标
   * @param targetSink     目标格索引消费者（{@code targetTable} 非 null 时必传），按索引升序收到命中格
   * @return 遮挡视图；{@code occludingTable == null} 时返回 {@code null}
   */
  public SectionOcclusion buildOcclusionAndTargets(IntPredicate occludingTable,
      IntPredicate targetTable, IntConsumer targetSink) {
    return buildOcclusionAndTargets(occludingTable, targetTable, targetSink, null);
  }

  /**
   * 同上，并可选地维护「每个调色板条目的引用次数」（供调色板收缩跳过频次扫描）。
   *
   * <p>{@code targetCounts} 长度须等于 {@link #paletteSize()}；遍历时对每个格子累加其条目索引，
   * 因此得到的是全部条目的精确频次。直接调色板没有条目表，传 {@code null}。
   */
  public SectionOcclusion buildOcclusionAndTargets(IntPredicate occludingTable,
      IntPredicate targetTable, IntConsumer targetSink, int[] targetCounts) {
    boolean needBitmap = occludingTable != null;
    if (!needBitmap && targetTable == null) {
      return null;
    }
    if (this.bitsPerBlock == 0) {
      int state = this.palette.valueFor(0);
      SectionOcclusion view = null;
      if (needBitmap) {
        view = occludingTable.test(state) ? SolidOcclusion.INSTANCE : EmptyOcclusion.INSTANCE;
      }
      if (targetTable != null && targetTable.test(state)) {
        for (int index = 0; index < SECTION_VOLUME; index++) {
          targetSink.accept(index);
        }
      }
      if (targetCounts != null && targetCounts.length > 0) {
        // 单值调色板：整段 4096 格都是同一条目（与是否目标无关，计数是「全部条目」的引用频次）
        targetCounts[0] = SECTION_VOLUME;
      }
      return view;
    }

    boolean direct = this.palette instanceof DirectPalette;
    int entries = direct ? 0 : this.palette.size();
    if (!direct && entries == 0) {
      // 空调色板（损坏/异常输入）：没有任何格子可读到合法状态。位图按「全不遮挡」处理，
      // 也不可能有目标格——不进入逐格循环，避免 targetByEntry[0] 越界。
      return needBitmap ? EmptyOcclusion.INSTANCE : null;
    }

    if (direct) {
      long[] words = needBitmap ? new long[BitmapOcclusion.WORD_COUNT] : null;
      int occludedCells = 0;
      for (int index = 0; index < SECTION_VOLUME; index++) {
        int state = this.data.get(index);
        if (needBitmap && occludingTable.test(state)) {
          words[index >>> 6] |= 1L << index;
          occludedCells++;
        }
        if (targetTable != null && targetTable.test(state)) {
          targetSink.accept(index);
        }
      }
      if (!needBitmap) {
        return null;
      }
      if (occludedCells == 0) {
        return EmptyOcclusion.INSTANCE;
      }
      if (occludedCells == SECTION_VOLUME) {
        return SolidOcclusion.INSTANCE;
      }
      return BitmapOcclusion.copyOf(words);
    }

    boolean[] occludingByEntry = null;
    boolean allOccluding = false;
    boolean noneOccluding = false;
    if (needBitmap) {
      occludingByEntry = new boolean[entries];
      int occludingEntries = 0;
      for (int id = 0; id < entries; id++) {
        boolean occluding = occludingTable.test(this.palette.valueFor(id));
        occludingByEntry[id] = occluding;
        if (occluding) {
          occludingEntries++;
        }
      }
      noneOccluding = occludingEntries == 0;
      allOccluding = occludingEntries == entries;
      if (noneOccluding || allOccluding) {
        // 整段结论恒定：不必逐格写位。但若同时要收集目标，仍需继续遍历（见下）。
        occludingByEntry = null;
      }
    }

    boolean[] targetByEntry = null;
    if (targetTable != null) {
      targetByEntry = new boolean[entries];
      for (int id = 0; id < entries; id++) {
        targetByEntry[id] = targetTable.test(this.palette.valueFor(id));
      }
    }

    if (occludingByEntry == null && targetByEntry == null) {
      // 位图结论已由调色板确定，且不需要逐格收集：直接返回，零 4096 次遍历。
      return allOccluding ? SolidOcclusion.INSTANCE : EmptyOcclusion.INSTANCE;
    }

    long[] words = occludingByEntry != null ? new long[BitmapOcclusion.WORD_COUNT] : null;
    int occludedCells = 0;
    for (int index = 0; index < SECTION_VOLUME; index++) {
      int id = this.data.get(index);
      if (words != null && occludingByEntry[id]) {
        words[index >>> 6] |= 1L << index;
        occludedCells++;
      }
      if (targetCounts != null && id < targetCounts.length) {
        // 同时维护「全部条目」的精确引用计数：收缩时无需再扫一遍 4096 格
        targetCounts[id]++;
      }
      if (targetByEntry != null && targetByEntry[id]) {
        targetSink.accept(index);
      }
    }

    if (!needBitmap) {
      return null;
    }
    if (allOccluding) {
      return SolidOcclusion.INSTANCE;
    }
    if (noneOccluding || occludedCells == 0) {
      return EmptyOcclusion.INSTANCE;
    }
    if (occludedCells == SECTION_VOLUME) {
      return SolidOcclusion.INSTANCE;
    }
    return BitmapOcclusion.copyOf(words);
  }

  public void write(ByteBuf buffer) {
    buffer.writeShort(this.blockCount);

    if (this.versionFlags.hasFluidCount()) {
      buffer.writeShort(this.fluidCount);
    }

    buffer.writeByte(this.bitsPerBlock);
    this.palette.write(buffer);

    long[] data = this.data.toArray();

    if (versionFlags.hasLongArrayLengthField()) {
      ByteBufUtil.writeVarInt(buffer, data.length);
    }

    for (long entry : data) {
      buffer.writeLong(entry);
    }
  }

  /**
   * 从缓冲区读入该 section 的方块计数、位宽、调色板与位打包数据。
   *
   * <p>不返回任何扁平化数组：调用方只关心 section 内部状态，额外构造 4096 项 int 数组纯属浪费。
   */
  public void read(ByteBuf buffer) {
    this.blockCount = buffer.readShort();
    // blockCount 是有符号 short：合法范围 0..4096（section 体积）。负值或超过体积只可能来自损坏/非标准
    // 数据，且会被原样 writeShort 回包下发给客户端。与其它非法编码（bitsPerBlock 2/3、调色板
    // 重复值、越界 id）同口径：显式拒绝，交由上层解码 fail-open（放行原包、不改写）。
    if (this.blockCount < 0 || this.blockCount > SECTION_VOLUME) {
      throw new IllegalArgumentException(
          "非法的 blockCount=" + this.blockCount + "（section 体积为 0..4096）");
    }

    if (this.versionFlags.hasFluidCount()) {
      this.fluidCount = buffer.readShort();
      // 与 blockCount 同口径：流体计数合法范围同为 0..4096，越界同样只可能来自损坏数据，
      // 且会被原样写回客户端，故一并显式拒绝。
      if (this.fluidCount < 0 || this.fluidCount > SECTION_VOLUME) {
        throw new IllegalArgumentException(
            "非法的 fluidCount=" + this.fluidCount + "（section 体积为 0..4096）");
      }
    }

    this.setBitsPerBlock(buffer.readUnsignedByte(), false);

    this.palette.read(buffer);

    long[] data = this.data.toArray();

    if (versionFlags.hasLongArrayLengthField()) {
      int length = ByteBufUtil.readVarInt(buffer);
      if (data.length != length) {
        throw new IndexOutOfBoundsException("data.length != VarBitBuffer::size " + length + " " + this.data);
      }
    }

    for (int i = 0; i < data.length; i++) {
      data[i] = buffer.readLong();
    }

    // 刻意不做「4096 个调色板索引全量校验」：约 0.12~0.20 ms/区块（占改写热路径 35%~60%），
    // 收益只是「更早失败」；真正越界时改写循环的 catch(RuntimeException) 会放弃本次改写并按原字节下发
    // （见 ObfuscationProcessor#rewrite），不存在半改写字节泄漏。
    // 直接调色板无条目表、单值调色板无位打包数据、空调色板按原样搬运——三者都不适用本条。
  }

  /** 该 section 是否被外部通过 {@link #setBlockState}（或调色板裁剪/降级）改写。 */
  public boolean isModified() {
    return this.modified;
  }

  /** 当前每方块位宽（0=单值，4..8=间接，&gt;8=直接；供位宽预算与直方图诊断读取）。 */
  public int bitsPerBlock() {
    return this.bitsPerBlock;
  }

  /** 当前调色板条目数（单值 1、间接 0..容量、直接 0）。 */
  public int paletteSize() {
    return this.palette.size();
  }

  /**
   * 调色板能否容纳某方块状态（预算筛选「替换方块是否写得进本段」用）。
   *
   * <p>间接调色板：已在本段条目表内才返回 true（写进去不升位）。
   * 直接调色板：按<b>声明位宽</b>判断能否表示（写不进就会被位打包掩码截断，见 {@link DirectPalette}）。
   */
  public boolean paletteContains(int stateId) {
    return this.palette.contains(stateId);
  }

  /**
   * 某方块状态在当前调色板里的本地索引（仅间接调色板有意义；状态必须已在调色板内）。
   *
   * <p>供改写阶段按「原状态」递减目标条目引用计数；直接/单值调色板没有可裁剪条目，调用方不统计。
   */
  public int paletteIdFor(int stateId) {
    return this.palette.idFor(stateId);
  }

  /** 按序号读出全部 4096 个方块状态（供裁剪/降级自检与单测；不改变任何状态）。 */
  public int[] readAllBlockStates() {
    int[] states = new int[SECTION_VOLUME];
    for (int i = 0; i < states.length; i++) {
      states[i] = this.getBlockState(i);
    }
    return states;
  }

  /**
   * 裁剪调色板里「引用计数为 0」的失效条目（被伪装替换掉的矿等）并压缩索引；若裁剪后条目数
   * 降到更低位宽阈值内，则连位宽一并下调（如 5 位 17 条 → 裁到 15 条 → 4 位）。
   *
   * <p>这是「调色板位宽预算封顶」的收尾步骤：替换只会往调色板里加伪装方块，被替换掉的目标方块
   * 条目失去全部引用后仍占着调色板与位打包位宽。本方法按出现频次统计引用计数，只保留被引用的
   * 条目（<b>按原索引顺序压缩</b>，保证结果确定），再按压缩后的条目数计算最小位宽
   * {@code max(4, ceil(log2(kept)))} 重建位打包数据——方块状态语义完全不变，位宽<b>单调不增</b>。
   *
   * <p>只对间接调色板生效（单值没有失效条目可言，直接调色板没有调色板段）；无可裁剪条目时
   * 返回 false 且不做任何修改。失败（理论上只会是内部不变量被破坏）由调用方兜底：放弃裁剪、
   * 保留已完成替换的结果（宁可包体大，不可漏伪装）。
   *
   * @param verify true 时对裁剪前后的方块序列做自检，不一致即抛 {@link IllegalStateException}
   *               （仅在实际裁剪时分配一份 4096 项快照）
   * @return 是否实际发生了裁剪（含降位宽）
   */
  public boolean compactPalette(boolean verify) {
    return compactPalette(verify, null);
  }

  /**
   * 同上，但引用计数可由调用方提供（[[knownCounts]]）：非目标条目预置 1、目标条目由扫描/替换维护，
   * 省掉每段一次 4096 次 {@code data.get} 的频次统计。
   *
   * <p>长度可小于当前调色板条目数（改写期间 grow 新增的条目）：越界条目按「有引用」处理。
   * 传 {@code null} 等价于旧行为（本方法自行扫描）。
   */
  public boolean compactPalette(boolean verify, int[] knownCounts) {
    if (!(this.palette instanceof IndirectPalette indirectPalette)) {
      return false;
    }

    int size = indirectPalette.paletteSize();
    if (size <= 1) {
      return false;
    }

    // 完整的已知计数只读复用。扩容添加的条目在旧计数表之外，按仍被引用处理。
    int[] frequency = knownCounts;
    if (frequency == null) {
      frequency = new int[size];
      for (int i = 0; i < SECTION_VOLUME; i++) {
        frequency[data.get(i)]++;
      }
    }

    int kept = 0;
    for (int id = 0; id < size; id++) {
      if (id >= frequency.length || frequency[id] > 0) {
        kept++;
      }
    }
    if (kept == size) {
      return false;
    }
    if (kept == 0) {
      throw new IllegalStateException("调色板引用计数为空");
    }

    int[] before = verify ? readAllBlockStates() : null;
    int[] remap = new int[size];
    int[] values = new int[kept];
    int newId = 0;
    for (int id = 0; id < size; id++) {
      if (id >= frequency.length || frequency[id] > 0) {
        remap[id] = newId;
        values[newId++] = indirectPalette.valueAt(id);
      }
    }

    VarBitBuffer oldData = data;
    setBitsPerBlock(indirectBits(kept), true);
    for (int i = 0; i < SECTION_VOLUME; i++) {
      data.set(i, remap[oldData.get(i)]);
    }
    ((IndirectPalette) palette).retain(values);
    modified = true;
    verifyStates(before);
    return true;
  }

  /** 只降级实际引用至多 256 个合法状态的直接段，或裁剪后只剩一个状态的间接段。 */
  public boolean downgradePalette(boolean verify) {
    boolean direct = palette instanceof DirectPalette;
    if (!direct && (!(palette instanceof IndirectPalette) || palette.size() != 1)) {
      return false;
    }
    int distinct = direct ? countDirectStates() : 1;
    if (distinct == 0 || (!direct && !versionFlags.hasSingleValuePalette())) {
      return false;
    }
    if (!direct) {
      // 单条目的间接调色板仍可能带非法索引，降为单值之前不能把坏数据静默抹平。
      for (int i = 0; i < SECTION_VOLUME; i++) {
        if (data.get(i) != 0) {
          throw new IndexOutOfBoundsException("单条目调色板含非零索引");
        }
      }
    }
    int[] before = verify ? readAllBlockStates() : null;
    if (distinct == 1 && versionFlags.hasSingleValuePalette()) {
      int state = getBlockState(0);
      bitsPerBlock = 0;
      palette = new SingleValuePalette(this, state);
      data = new ZeroVarBitBuffer(SECTION_VOLUME);
    } else {
      VarBitBuffer oldData = data;
      setBitsPerBlock(indirectBits(distinct), true);
      for (int i = 0; i < SECTION_VOLUME; i++) {
        data.set(i, palette.idFor(oldData.get(i)));
      }
    }
    modified = true;
    verifyStates(before);
    return true;
  }

  // 0 表示维持直接格式。先完整校验，避免换表后才发现自定义状态越界。
  private int countDirectStates() {
    int limit = registryAccessor.paletteCapacity();
    BitSet seen = scratch.resetDirectStates();
    int distinct = 0;
    for (int i = 0; i < SECTION_VOLUME; i++) {
      int state = data.get(i);
      if (state < 0 || state >= limit) {
        return 0;
      }
      if (!seen.get(state)) {
        if (++distinct > 256) {
          return 0;
        }
        seen.set(state);
      }
    }
    return distinct;
  }

  private static int indirectBits(int size) {
    return Math.max(4, Integer.SIZE - Integer.numberOfLeadingZeros(size - 1));
  }

  private void verifyStates(int[] before) {
    if (before == null) {
      return;
    }
    for (int i = 0; i < SECTION_VOLUME; i++) {
      if (before[i] != getBlockState(i)) {
        throw new IllegalStateException("调色板重编码自检失败：方块序列发生变化，位置 " + i);
      }
    }
  }
}
