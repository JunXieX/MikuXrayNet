package net.mikumc.mikuxraynet.antixray;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * 接线守门：补发回声按<b>随包身份标记</b>排除，且任何失败路径都不得下发无标记回声。
 *
 * <p>这些行为在离线环境无法端到端驱动（ProtocolLib 包对象要 NMS、区域调度要服务端），因此与其它接线守门
 * 同一思路：把「必须长成什么样」钉在源码结构上。可离线驱动的行为在 {@link ReplayPacketsTest}（身份语义）与
 * {@link ReplayPacketSenderTest}（分段/编码）里覆盖。
 *
 * <p>守的七条：
 * <ol>
 *   <li>{@code BlockChangeRevealListener} 在解析/记账之前按随包标记排除补发回声（显形启用路径）；</li>
 *   <li>{@code ProtocolLibAsyncListener} 的 MONITOR 分支（未启用显形时）同样先排除再记账——
 *       自建方块包与显形开关<b>无关</b>（预显关闭时空气纠正照样运行），这里的早退不依赖「两条路径不交叉」；</li>
 *   <li>桥接层不再走无身份的 Paper 通道，改用 {@code ReplayPacketSender}；</li>
 *   <li>发送器只发带标记的包：主路径与单格兜底都带标记，构包失败则抛异常转整列刷新；</li>
 *   <li>再发送的 journal ticket 携带世界会话代次（第 5 参）；</li>
 *   <li>写出回调里的「离开/换世界」只收账、不计最终缺口（缺口唯一来源是 {@code coverageGap}）；</li>
 *   <li>身份标记随包存活（NetworkMarker 子类），不是全局表/ThreadLocal。</li>
 * </ol>
 */
class ReplayEchoIsolationTest {

  private static final Path MAIN = Path.of("src/main/java/net/mikumc/mikuxraynet/antixray");

  @Test
  void revealListenerChecksReplayMarkerBeforeParsingAndRecording() throws IOException {
    String body = bodyOf(stripComments(read("BlockChangeRevealListener.java")),
        "public void onPacketSending(PacketEvent event)");
    assertNotNull(body, "未找到 BlockChangeRevealListener#onPacketSending");

    int check = body.indexOf("ReplayPackets.isReplay(");
    assertTrue(check >= 0,
        "方块变更观察必须先按随包身份标记排除补发回声：否则补发坐标会被重新登记成世界变更，"
            + "修订号自抬形成自持补发循环，并把该坐标从共享伪装索引里摘掉");
    int single = body.indexOf("unregisterSingle(");
    int multi = body.indexOf("unregisterMulti(");
    int world = body.indexOf("worldNameOf(");
    assertTrue(single > check && multi > check && world > check,
        "身份判定必须早于世界名查询与单/多方块解析（否则已经白解析、甚至已记账）");
  }

  @Test
  void monitorBranchChecksReplayMarkerBeforeJournaling() throws IOException {
    String body = bodyOf(stripComments(read("ProtocolLibAsyncListener.java")),
        "private void observeUpdatesWithoutRevealer(");
    assertNotNull(body, "未找到 observeUpdatesWithoutRevealer（未启用显形时的 MONITOR 记账分支）");

    int check = body.indexOf("ReplayPackets.isReplay(");
    int record = body.indexOf("changeJournal.record(");
    assertTrue(check >= 0 && check < record,
        "MONITOR 分支必须先按随包标记排除自建方块包，再 changeJournal.record —— 否则显形未启用时"
            + "补发/空气纠正都会被记成新变更（该分支是此时唯一的记账入口，不能靠「两条路径不交叉」兜底）");
  }

  @Test
  void bridgeSendGoesThroughIdentityTaggedSender() throws IOException {
    String body = bodyOf(stripComments(read("ProtocolLibAsyncListener.java")),
        "public void send(Player player, ChunkChangeJournal.Column column");
    assertNotNull(body, "未找到 ChunkReplayCoordinator.Bridge#send 的生产实现");
    assertTrue(body.contains("ReplayPacketSender.send("),
        "补发必须经带身份标记的发送器（自建包 → 能挂 NetworkMarker）");
    assertFalse(body.contains("player.sendMultiBlockChange("),
        "桥接层不得再走无身份的 Paper 通道：调用方拿不到包对象，回声只能按坐标猜");
  }

  @Test
  void senderNeverEmitsUntaggedPackets() throws IOException {
    String code = stripComments(read("ReplayPacketSender.java"));
    assertFalse(code.contains("sendMultiBlockChange("),
        "发送器里不得存在任何无标记通道（Paper 原生调用拿不到包对象，等于把补发重新记成世界变更）");

    String sendMarked = bodyOf(code, "private static void sendMarked(");
    assertNotNull(sendMarked, "未找到 sendMarked（唯一的写出点）");
    assertTrue(sendMarked.contains("ReplayPackets.marker("), "写出前必须创建随包身份标记");
    assertTrue(sendMarked.contains("manager.sendServerPacket(player, packet, marker, true)"),
        "必须过滤发送并带上标记：过滤发送让合并器能看到并按身份直通，也让其它观察者能按标记排除");

    String send = bodyOf(code, "static int send(ProtocolManager manager");
    assertNotNull(send, "未找到 ReplayPacketSender#send");
    assertTrue(send.contains("singleFallbackAllowed("),
        "段级构包失败时要走有界的逐格兜底（同样带标记），而不是无标记原生通道");
    assertTrue(send.contains("throw new IllegalStateException"),
        "协议管理器缺失或段过大/单格也构包失败时，必须抛异常交给协调器转整列刷新，绝不发无标记回声");

    String fallback = bodyOf(code, "private static PacketContainer buildSingle(");
    assertNotNull(fallback, "未找到单格兜底构包路径");
  }

  @Test
  void singleFallbackIsBounded() throws IOException {
    String code = stripComments(read("ReplayPacketSender.java"));
    assertTrue(code.contains("MAX_SINGLE_FALLBACK = 8"),
        "逐格兜底必须有明确上限：超过上限宁可整列刷新，也不拆成大量小包");
    String allowed = bodyOf(code, "static boolean singleFallbackAllowed(");
    assertNotNull(allowed);
    assertTrue(allowed.contains("MAX_SINGLE_FALLBACK"));
  }

  @Test
  void journalTicketCarriesWorldSessionGeneration() throws IOException {
    String body = bodyOf(stripComments(read("ProtocolLibAsyncListener.java")),
        "public void registerDeliveryObserver(");
    assertNotNull(body, "未找到 registerDeliveryObserver");
    assertTrue(body.contains("changeJournal.open(playerId, world, x, z, context.session())"),
        "ticket 必须携带随包快照的世界会话代次：同名世界重连/换维后旧代次的迟到补发才取消得掉");
  }

  @Test
  void writtenCallbackTreatsCancellationAsSettlementNotCoverageGap() throws IOException {
    String body = bodyOf(stripComments(read("ProtocolLibAsyncListener.java")),
        "private void onChunkWritten(");
    assertNotNull(body, "未找到 onChunkWritten");
    assertFalse(body.contains("replayCoverageLost"),
        "离开/换世界/会话代次取消属于「取消」，只 finish 收账；最终缺口唯一来源是 Bridge.coverageGap"
            + "（task-54 口径：取消与最终缺口分开）");
  }

  @Test
  void identityMarkerTravelsWithThePacket() throws IOException {
    String code = stripComments(read("ReplayPackets.java"));
    assertTrue(code.contains("extends NetworkMarker"),
        "身份必须是随包走的 NetworkMarker 子类：它的存活期与包一致（savedMarkers 以包对象为弱键）");
    assertTrue(code.contains("instanceof ReplayMarker"), "判定只认本插件自己的标记类型");
    assertFalse(code.contains("ThreadLocal"), "不得使用跨线程 ThreadLocal");
    assertFalse(code.matches("(?s).*static[^;\\n]*(Map|Set)<.*"),
        "不得引入全局身份表：容量/时限淘汰会把在途包提前移除，之后迟到写出就会被误认成真实变更");
  }

  private static String read(String file) throws IOException {
    return Files.readString(MAIN.resolve(file));
  }

  /** 剥掉行注释与块注释，避免注释里提到类名/方法名造成误判。 */
  private static String stripComments(String text) {
    return text.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
  }

  /** 取以给定声明开头的第一个方法体（含花括号配对）。 */
  private static String bodyOf(String code, String declaration) {
    int at = code.indexOf(declaration);
    if (at < 0) {
      return null;
    }
    int brace = code.indexOf('{', at);
    if (brace < 0) {
      return null;
    }
    int depth = 0;
    for (int i = brace; i < code.length(); i++) {
      char current = code.charAt(i);
      if (current == '{') {
        depth++;
      } else if (current == '}') {
        depth--;
        if (depth == 0) {
          return code.substring(brace, i + 1);
        }
      }
    }
    return null;
  }
}
