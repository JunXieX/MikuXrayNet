package net.mikumc.mikuxraynet.antixray;

import com.comphenix.protocol.PacketType;
import com.comphenix.protocol.ProtocolManager;
import com.comphenix.protocol.events.NetworkMarker;
import com.comphenix.protocol.events.PacketContainer;
import com.comphenix.protocol.wrappers.BlockPosition;
import com.comphenix.protocol.wrappers.WrappedBlockData;
import java.util.ArrayList;
import java.util.List;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;

/**
 * 在途方块补发的<b>出站包构造与身份标记</b>：把「一列里的一批绝对坐标 + 当前状态」按 section 分组成
 * {@code MULTI_BLOCK_CHANGE}，带上随包身份标记后经 ProtocolLib 发出。
 *
 * <p><b>为什么要自己构包</b>：Paper 的 {@code Player#sendMultiBlockChange} 在服务端内部造包，调用方拿不到
 * 包对象，也就无法给它挂身份标记（见 {@link ReplayPackets} 的类注释）；而按坐标或按时间识别会把「夹在中间
 * 的真实同坐标变更」误判成回声吞掉。自己构造 {@link PacketContainer} 才能把
 * {@link ReplayPackets#marker(PacketType)} 作为 {@code NetworkMarker} 随包传入。字段写入与写后自检的口径与
 * {@code BlockChangeMerger#sendSection} 一致（段位置 + packed short 坐标 + 状态数组 + 回读校验）。
 *
 * <p><b>为什么按 section 分段</b>：该包一个实例只承载一个 section 的坐标，跨段整包会被服务端拒绝。补发的一列
 * 可能跨多个 section（Y 方向），旧实现把整列塞进一次 Paper 调用，跨段时必然整包失败、退化成「整列刷新」；
 * 这里按段切分，每段一个包、各自带标记。
 *
 * <p><b>失败语义（绝不下发无标记回声）</b>：
 * <ul>
 *   <li>单段 {@code MULTI_BLOCK_CHANGE} 构包/自检失败时，若该段不超过 {@link #MAX_SINGLE_FALLBACK} 格，
 *       改为逐格构造 <b>同样带标记</b>的 {@code BLOCK_CHANGE}——送达与身份都保住；</li>
 *   <li>段过大或单格构包也失败时，<b>不发送</b>，直接抛 {@link RuntimeException}：由
 *       {@code ChunkReplayCoordinator} 转入有界重试/整列刷新。宁可让协调器多花一次刷新，也不发一个会被
 *       记成真实世界变更的无标记包（那正是自持补发循环的来源）；</li>
 *   <li>协议管理器不可用（{@code manager == null}）同上：抛异常，绝不退化到 Paper 原生通道。</li>
 * </ul>
 */
final class ReplayPacketSender {

  /** 段级构包失败时允许退化为逐格单包的最大格数；超过它宁可整列刷新也不拆成大量小包。 */
  static final int MAX_SINGLE_FALLBACK = 8;

  /** 一个 section 内的补发坐标：段原点 + 指向 {@code cells}/{@code states} 的源下标（保持输入顺序）。 */
  static final class SectionBatch {

    final int sectionX;
    final int sectionY;
    final int sectionZ;
    final int[] sourceIndices;

    private SectionBatch(int sectionX, int sectionY, int sectionZ, int[] sourceIndices) {
      this.sectionX = sectionX;
      this.sectionY = sectionY;
      this.sectionZ = sectionZ;
      this.sourceIndices = sourceIndices;
    }

    int size() {
      return sourceIndices.length;
    }
  }

  private ReplayPacketSender() {
  }

  /**
   * 按 section 分组（纯逻辑，可离线单测）：{@code cells} 是绝对坐标三元组，{@code count} 为有效格数。
   *
   * <p>保持输入顺序：段内按原始下标顺序写入，段间按首次出现的顺序排列。不排序、不去重——补发坐标来自日志
   * 位图，本身已唯一；顺序不参与语义（补发是「这些坐标的最终态」）。
   */
  static List<SectionBatch> group(int[] cells, int count) {
    if (cells == null || count <= 0 || cells.length < count * 3) {
      return List.of();
    }
    int[] sectionXs = new int[count];
    int[] sectionYs = new int[count];
    int[] sectionZs = new int[count];
    int[] counts = new int[count];
    int sections = 0;
    for (int i = 0; i < count; i++) {
      int x = cells[i * 3] >> 4;
      int y = cells[i * 3 + 1] >> 4;
      int z = cells[i * 3 + 2] >> 4;
      int slot = indexOf(sectionXs, sectionYs, sectionZs, sections, x, y, z);
      if (slot < 0) {
        slot = sections++;
        sectionXs[slot] = x;
        sectionYs[slot] = y;
        sectionZs[slot] = z;
      }
      counts[slot]++;
    }
    int[][] indices = new int[sections][];
    for (int s = 0; s < sections; s++) {
      indices[s] = new int[counts[s]];
    }
    int[] filled = new int[sections];
    for (int i = 0; i < count; i++) {
      int x = cells[i * 3] >> 4;
      int y = cells[i * 3 + 1] >> 4;
      int z = cells[i * 3 + 2] >> 4;
      int slot = indexOf(sectionXs, sectionYs, sectionZs, sections, x, y, z);
      indices[slot][filled[slot]++] = i;
    }
    List<SectionBatch> batches = new ArrayList<>(sections);
    for (int s = 0; s < sections; s++) {
      batches.add(new SectionBatch(sectionXs[s], sectionYs[s], sectionZs[s], indices[s]));
    }
    return batches;
  }

  /**
   * 段内坐标的协议编码（纯逻辑，可离线单测）：{@code (x & 15) << 8 | (z & 15) << 4 | (y & 15)}，
   * 唯一实现在 {@link SectionCoords}。段原点由 {@link #group} 保证与该段坐标一致。
   */
  static short[] positions(SectionBatch batch, int[] cells) {
    short[] positions = new short[batch.size()];
    for (int i = 0; i < positions.length; i++) {
      int index = batch.sourceIndices[i];
      positions[i] = (short) SectionCoords.pack(cells[index * 3], cells[index * 3 + 1],
          cells[index * 3 + 2]);
    }
    return positions;
  }

  /** 段级构包失败时是否允许退化为逐格单包（见 {@link #MAX_SINGLE_FALLBACK}）。 */
  static boolean singleFallbackAllowed(int batchSize) {
    return batchSize > 0 && batchSize <= MAX_SINGLE_FALLBACK;
  }

  /**
   * 发送补发批次：逐段构包、随包带身份标记、过滤发出。
   *
   * @return 走了「逐格单包」兜底的格数（0 表示全部按段批量发出）；调用方据此打一次分类限流日志
   * @throws RuntimeException 构包失败或发送失败（调用方转入重排/整列刷新；绝不发无标记回声）
   */
  static int send(ProtocolManager manager, Player player, int[] cells, int count,
      List<BlockData> states) {
    if (count <= 0) {
      return 0;
    }
    if (states == null || states.size() < count) {
      throw new IllegalArgumentException("补发状态数与坐标数不一致：cells="
          + (cells == null ? "null" : cells.length / 3) + "，count=" + count
          + "，states=" + (states == null ? "null" : states.size()));
    }
    if (manager == null) {
      // 没有协议管理器就没有随包标记通道：宁可让协调器走整列刷新，也不发一个会被记成真实变更的包。
      throw new IllegalStateException("ProtocolLib 协议管理器不可用，补发拒绝发送无身份标记的回声包");
    }
    int singleFallbackCells = 0;
    for (SectionBatch batch : group(cells, count)) {
      PacketContainer packet = buildMulti(manager, batch, cells, states);
      if (packet != null) {
        sendMarked(manager, player, packet);
        continue;
      }
      if (!singleFallbackAllowed(batch.size())) {
        throw new IllegalStateException("补发段构包失败且段过大（" + batch.size() + " 格 > "
            + MAX_SINGLE_FALLBACK + "），转整列刷新而不是发送无标记回声");
      }
      for (int index : batch.sourceIndices) {
        PacketContainer single = buildSingle(manager, cells, states, index);
        if (single == null) {
          throw new IllegalStateException("单格补发包构包失败（坐标 " + cells[index * 3] + ","
              + cells[index * 3 + 1] + "," + cells[index * 3 + 2] + "），转整列刷新");
        }
        sendMarked(manager, player, single);
        singleFallbackCells++;
      }
    }
    return singleFallbackCells;
  }

  /** 带标记的过滤发送：标记随包进 {@code savedMarkers}，观察者按身份识别（见 {@link ReplayPackets}）。 */
  private static void sendMarked(ProtocolManager manager, Player player, PacketContainer packet) {
    NetworkMarker marker = ReplayPackets.marker(packet.getType());
    try {
      manager.sendServerPacket(player, packet, marker, true);
    } catch (RuntimeException ex) {
      throw new IllegalStateException("补发包发送失败（" + packet.getType() + "）", ex);
    }
  }

  /** 构造并自检一个段的批量包；任何异常或字段回读不符都返回 {@code null}（调用方决定退化或转刷新）。 */
  private static PacketContainer buildMulti(ProtocolManager manager, SectionBatch batch, int[] cells,
      List<BlockData> states) {
    try {
      int size = batch.sourceIndices.length;
      short[] positions = positions(batch, cells);
      WrappedBlockData[] data = new WrappedBlockData[size];
      for (int i = 0; i < size; i++) {
        WrappedBlockData wrapped = wrapped(states.get(batch.sourceIndices[i]));
        if (wrapped == null) {
          return null;
        }
        data[i] = wrapped;
      }
      BlockPosition section = new BlockPosition(batch.sectionX, batch.sectionY, batch.sectionZ);
      PacketContainer packet = manager.createPacket(PacketType.Play.Server.MULTI_BLOCK_CHANGE);
      packet.getSectionPositions().writeSafely(0, section);
      packet.getBlockDataArrays().writeSafely(0, data);
      packet.getShortArrays().writeSafely(0, positions);
      // 结构自检（每次发送都做）：访问器映射失效时 writeSafely 会静默 no-op，只靠长度回读挡不住
      // 「坐标全落到默认段 (0,0,0)」这类错位，因此段位置也必须回读比对。
      short[] readPositions = packet.getShortArrays().readSafely(0);
      WrappedBlockData[] readData = packet.getBlockDataArrays().readSafely(0);
      BlockPosition readSection = packet.getSectionPositions().readSafely(0);
      if (readPositions == null || readData == null || readSection == null
          || !readSection.equals(section)
          || readPositions.length != positions.length || readData.length != data.length) {
        return null;
      }
      return packet;
    } catch (Throwable throwable) {
      return null;
    }
  }

  /** 构造并自检单格包（带同一个身份标记的退化路径）；任何异常或回读不符返回 {@code null}。 */
  private static PacketContainer buildSingle(ProtocolManager manager, int[] cells,
      List<BlockData> states, int index) {
    try {
      WrappedBlockData wrapped = wrapped(states.get(index));
      if (wrapped == null) {
        return null;
      }
      BlockPosition position = new BlockPosition(cells[index * 3], cells[index * 3 + 1],
          cells[index * 3 + 2]);
      PacketContainer packet = manager.createPacket(PacketType.Play.Server.BLOCK_CHANGE);
      packet.getBlockPositionModifier().writeSafely(0, position);
      packet.getBlockData().writeSafely(0, wrapped);
      BlockPosition readPosition = packet.getBlockPositionModifier().readSafely(0);
      if (readPosition == null || !readPosition.equals(position)
          || packet.getBlockData().readSafely(0) == null) {
        return null;
      }
      return packet;
    } catch (Throwable throwable) {
      return null;
    }
  }

  private static WrappedBlockData wrapped(BlockData state) {
    if (state == null) {
      return null;
    }
    WrappedBlockData wrapped = WrappedBlockData.createData(state);
    return wrapped == null || wrapped.getHandle() == null ? null : wrapped;
  }

  private static int indexOf(int[] xs, int[] ys, int[] zs, int sections, int x, int y, int z) {
    for (int s = 0; s < sections; s++) {
      if (xs[s] == x && ys[s] == y && zs[s] == z) {
        return s;
      }
    }
    return -1;
  }
}
