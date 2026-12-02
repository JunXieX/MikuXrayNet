package net.mikumc.mikuxraynet.antixray;

import com.comphenix.protocol.PacketType;
import com.comphenix.protocol.events.ConnectionSide;
import com.comphenix.protocol.events.NetworkMarker;
import com.comphenix.protocol.events.PacketEvent;

/**
 * 补发回声的<b>随包身份标记</b>：标记跟着包本身走，不靠坐标、不靠时间、不靠 ThreadLocal，也不进任何全局表。
 *
 * <p><b>为什么需要它</b>：区块在途期间的方块变更由 {@code ChunkReplayCoordinator} 在区块写出后定向补发。
 * 补发包同样会经过本插件的出站观察链路（{@code BlockChangeRevealListener}、MONITOR 观察器，合并器也会看到）。
 * 若被当成「世界变更」，就会把补发坐标重新登记进 {@code ChunkChangeJournal}，抬高修订号 → 下一次写出又补发
 * 一次（自持循环），还会把该坐标从共享伪装索引里摘掉。按坐标/时间识别都不可靠：同一坐标在「我们登记回显」
 * 与「补发包真正写出」之间可能发生一次<b>真实的</b> sand→air 变更，按坐标认会把真实变更当回显吞掉。
 *
 * <p><b>为什么用 NetworkMarker</b>：ProtocolLib 的 {@code sendServerPacket(player, packet, marker, filters)}
 * 会把 marker 存进 {@code savedMarkers}（以 NMS 包对象为弱键），在 {@code processOutbound} 里取出并挂到本次
 * 出站的 {@code PacketEvent} 上（5.3.0 已核实：{@code PacketEvent.fromServer(this, packetContainer, marker,
 * player)}）。于是「身份」的存活期与包完全一致：包写出后条目随弱键回收，既不沉淀、也不需要容量/时限淘汰，
 * 更不存在「清理早了把在途包误认成真实变更」的窗口。判定是 {@code instanceof}，重复、乱序、多线程观察都安全
 * （不消费、无共享状态）。
 *
 * <p>标记类型本身就是身份：不需要额外字段，也不会与其它插件的 marker 混淆。
 */
public final class ReplayPackets {

  private ReplayPackets() {
  }

  /**
   * 创建一个随包补发标记；发送时作为 {@code NetworkMarker} 传入
   * （{@code ProtocolManager#sendServerPacket(player, packet, marker, true)}）。
   */
  public static NetworkMarker marker(PacketType type) {
    return new ReplayMarker(type);
  }

  /**
   * 本事件是否是本插件自己发出的补发包。
   *
   * <p>对未登记/普通包返回 {@code false}；{@code event} 为 {@code null} 时同样返回 {@code false}。
   */
  public static boolean isReplay(PacketEvent event) {
    return event != null && isReplayMarker(NetworkMarker.getNetworkMarker(event));
  }

  /** 只读判定（可被多处观察分支重复调用；标记本身不消费，非顺序回调也安全）。 */
  static boolean isReplayMarker(NetworkMarker marker) {
    return marker instanceof ReplayMarker;
  }

  /** 标记类型即身份：没有额外状态，也就没有可泄漏或可误判的全局表。 */
  static final class ReplayMarker extends NetworkMarker {

    private ReplayMarker(PacketType type) {
      // type 仅作说明用途（管线不读它）；测试可传 null 直接构造标记。
      super(ConnectionSide.SERVER_SIDE, type);
    }
  }
}
