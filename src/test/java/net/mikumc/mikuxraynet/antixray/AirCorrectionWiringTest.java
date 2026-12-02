package net.mikumc.mikuxraynet.antixray;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * 挖掘空气格纠正的<b>接线守门</b>（源码级，与真实入口相连）：这些不变量一旦被改坏，功能会静默失效、串世界或把
 * 真实放置吞掉，而只测纯判定是发现不了的。
 *
 * <p>与本仓库既有的 {@code arch} 守门用例同一手法（读源码字符串，不加载服务端）。
 */
class AirCorrectionWiringTest {

  private static final String MAIN = "src/main/java/net/mikumc/mikuxraynet/";

  private static String read(String relative) throws IOException {
    return Files.readString(Path.of(MAIN + relative));
  }

  private static String corrector() throws IOException {
    return read("antixray/DigAirCorrector.java");
  }

  /**
   * <b>发布阻断回归</b>：纠正器必须在「proximity.enabled=false 早退」<b>之前</b>装配。
   *
   * <p>事故是普通沙，空气格不在矿物伪装索引里；若把它挂在邻近显形器上（该实例只在索引存在时创建），
   * 预显一关整条纠正就消失。
   */
  @Test
  void correctionIsWiredBeforeThePreRevealGuard() throws IOException {
    String runtime = read("AntiXrayRuntime.java");
    int start = runtime.indexOf("new DigAirCorrector(");
    int guard = runtime.indexOf("if (chunkIndex == null || revealed == null)");
    assertTrue(start > 0, "startProximity 必须装配 DigAirCorrector");
    assertTrue(guard > 0, "未找到邻近显形的索引早退（用例锚点失效）");
    assertTrue(start < guard, "纠正器必须在「索引为空早退」之前启动，否则预显关闭时整条纠正消失");
    assertTrue(runtime.contains("corrector.stop()"), "停用路径必须注销纠正器");
  }

  /** 纠正判定里不得出现矿物索引 / 已显形集合（含 {@code containsPosition}）——它们是上一版早退的根因。 */
  @Test
  void correctionDecisionDoesNotDependOnOreIndex() throws IOException {
    String policy = read("antixray/AirCorrectionPolicy.java");
    for (String forbidden : new String[] {"chunkIndex", "revealedSet", "containsPosition"}) {
      assertFalse(policy.contains(forbidden), "AirCorrectionPolicy 不得引用 " + forbidden);
      assertFalse(corrector().contains(forbidden), "DigAirCorrector 不得引用 " + forbidden);
    }
  }

  /**
   * 回显必须是<b>随包身份</b>：纠正包带 {@code ReplayPackets.marker}，出站观察者按身份跳过；
   * 不得使用按坐标计时的回显（那会把同格随后的真实放置当成回显吞掉）。
   */
  @Test
  void correctionUsesPacketIdentityMarkerInsteadOfCoordinateEcho() throws IOException {
    String corrector = corrector();
    assertTrue(corrector.contains("ReplayPackets.marker("), "必须给纠正包打随包身份标记");
    assertTrue(corrector.contains("sendServerPacket("), "必须用 sendServerPacket 发出带标记的包");
    for (String forbidden : new String[] {"markOurReveal", "consumeOurRevealEcho", "revealEcho"}) {
      assertFalse(corrector.contains(forbidden), "不得使用按坐标的显形回显：" + forbidden);
    }
  }

  /**
   * <b>同格 air → 真放置的负例（机制侧）</b>：身份标记只随那一个包存在。打标的包被观察者跳过；
   * 未打标的包（= 随后的真实放置）绝不能被误判成我们的回发。
   */
  @Test
  void identityMarkerCoversOnlyTheCorrectionPacket() {
    assertTrue(ReplayPackets.isReplayMarker(ReplayPackets.marker(null)),
        "纠正包必须带随包身份标记（观察者据此跳过）");
    assertFalse(ReplayPackets.isReplayMarker(null), "未打标的包（随后的真实放置）不得被误判成我们的回发");
  }

  /**
   * 会话/世界必须按<b>代次</b>核（A→B→A）：入站时抓 {@code WorldContext}，执行时比对同一实例 + 世界对象，
   * 只比世界名会把旧世界的坐标当成当前世界的坐标去读。
   */
  @Test
  void sessionIsCheckedByWorldContextGeneration() throws IOException {
    String corrector = corrector();
    assertTrue(corrector.contains("PlayerWorldIndex.context("), "入站时抓完整上下文（含代次）");
    assertTrue(corrector.contains("AirCorrectionPolicy.sameSession("), "执行时按上下文代次 + 世界对象核对");
  }

  /**
   * 视线覆盖的列必须按<b>包围盒全遍历</b>：斜穿区块角点时抽样中点会漏掉两列（见策略层负例）。
   */
  @Test
  void sightLineChecksEveryColumnInTheBoundingBox() throws IOException {
    String corrector = corrector();
    assertTrue(corrector.contains("AirCorrectionPolicy.segmentChunkBounds("), "必须先求列包围盒");
    assertTrue(corrector.contains("AirCorrectionPolicy.allColumnsReady("), "再逐列核「已加载 + 归本线程」");
    for (String forbidden : new String[] {"midX", "midZ", "rayChunksOwned"}) {
      assertFalse(corrector.contains(forbidden), "不得退回抽样中点/终点的旧实现：" + forbidden);
    }
  }

  /** 可及距离取玩家实际方块交互距离，不得把固定 6.5 写成生存可及。 */
  @Test
  void reachComesFromPlayerBlockInteractionRange() throws IOException {
    String corrector = corrector();
    assertTrue(corrector.contains("Attribute.BLOCK_INTERACTION_RANGE"), "读玩家实际属性");
    assertTrue(corrector.contains("AirCorrectionPolicy.interactionReach("), "经策略层换算（含缺省与硬上限）");
    assertFalse(corrector.contains("6.5D"), "纠正器里不得出现写死的 6.5 可及距离");
  }

  /** 发包前必须自检写入有效：坐标/方块态没写进去就绝不发。 */
  @Test
  void writeValidityIsCheckedBeforeSending() throws IOException {
    String corrector = corrector();
    assertTrue(corrector.contains("readBack"), "写入后必须回读坐标");
    assertTrue(corrector.contains("invalidPackets"), "写入无效要单独计数（真机可见）");
  }

  /** BLOCK_DIG 必须按动作过滤（丢弃/换手/释放使用不是点方块），且位置取自 BlockPosition 修饰符。 */
  @Test
  void digPacketsAreFilteredByAction() throws IOException {
    String corrector = corrector();
    assertTrue(corrector.contains("getPlayerDigTypes()"), "BLOCK_DIG 必须读动作类型");
    assertTrue(corrector.contains("START_DESTROY_BLOCK") && corrector.contains("STOP_DESTROY_BLOCK")
        && corrector.contains("ABORT_DESTROY_BLOCK"), "只有三种破坏动作才算点方块");
    assertTrue(corrector.contains("getBlockPositionModifier()"), "BLOCK_DIG 的位置取自 BlockPosition 修饰符");
  }

  /** USE_ITEM_ON 的坐标在嵌套 hit result 里（不是第 0 个 BlockPosition 修饰符）。 */
  @Test
  void useItemOnReadsNestedHitResult() throws IOException {
    String corrector = corrector();
    assertTrue(corrector.contains("getMovingBlockPositions()"), "USE_ITEM_ON 必须读嵌套 hit result");
    assertTrue(corrector.contains("getBlockPosition()"), "嵌套 hit result 里取方块坐标");
  }

  /**
   * Netty 段（入站回调 + 解析）只读包与限频：不得出现读世界/读眼位/属性/发包调用。
   *
   * <p>{@code PacketThreadPurityTest} 已按方法名禁掉 {@code .getWorld(} / {@code .getLocation(}；这里补上本路径
   * 特有的几类，防止日后把判定挪回封包线程。
   */
  @Test
  void nettySectionNeverTouchesTheWorld() throws IOException {
    String corrector = corrector();
    int callback = corrector.indexOf("public void onPacketReceiving(");
    int regionThread = corrector.indexOf("private void correct(");
    assertTrue(callback > 0 && regionThread > callback, "未找到入站回调/区域线程方法（用例锚点失效）");
    String nettySection = corrector.substring(callback, regionThread);
    assertTrue(nettySection.contains("Schedulers.onEntity("), "Netty 段必须把判定投递给玩家所属线程");
    for (String forbidden : new String[] {".getWorld(", ".getEyeLocation(", ".getBlockData(",
        ".rayTraceBlocks(", ".sendServerPacket(", ".sendBlockChange(", ".getAttribute("}) {
      assertFalse(nettySection.contains(forbidden), "Netty 段不得调用 " + forbidden);
    }
  }

  /** 结构自检必须存在：包结构不符时整体停用（绝不做「注册上却永远不生效」的静默 handler）。 */
  @Test
  void selfCheckDisablesInsteadOfStayingSilentlyDead() throws IOException {
    String corrector = corrector();
    assertTrue(corrector.contains("selfCheck()"), "必须做包结构自检");
    assertTrue(corrector.contains("disabled = true"), "自检失败必须整体停用");
    assertTrue(corrector.contains("BLOCK_DIG") && corrector.contains("USE_ITEM_ON"),
        "两类入站包都必须注册");
  }

  /**
   * <b>独审 P1 回归</b>：停显形不得顺手停空气纠正。
   *
   * <p>关显形、热重载、显形装配失败都会走 {@code stopProximity}；纠正器与显形开关无关（事故是普通沙），
   * 绑在那里就会出现「一关预显，幽灵方块又回来」。它的注销只能在真正停机路径上。
   */
  @Test
  void correctorIsOnlyStoppedByTheRealTeardown() throws IOException {
    String runtime = read("AntiXrayRuntime.java");
    int stopProximity = runtime.indexOf("private void stopProximity(boolean clearIndexes) {");
    int closeDiskCache = runtime.indexOf("private void closeDiskCache() {");
    assertTrue(stopProximity > 0 && closeDiskCache > stopProximity, "用例锚点失效");
    assertFalse(runtime.substring(stopProximity, closeDiskCache).contains("digAirCorrector"),
        "stopProximity 不得引用纠正器（关显形/热重载/装配失败都会走这里）");
    int disable = runtime.indexOf("void stopForDisable() {");
    int restart = runtime.indexOf("void restartProximity() {");
    assertTrue(disable > 0 && restart > disable, "用例锚点失效");
    assertTrue(runtime.substring(disable, restart).contains("stopDigAirCorrector()"),
        "真正停机必须注销纠正器");
    assertTrue(runtime.contains("private void stopDigAirCorrector()"), "注销入口必须存在");
  }

  /** 注销入口必须幂等：先置空字段再停（重复调用是空操作，热重载新装配不会拿到正在停的实例）。 */
  @Test
  void correctorTeardownIsIdempotent() throws IOException {
    String runtime = read("AntiXrayRuntime.java");
    int method = runtime.indexOf("private void stopDigAirCorrector() {");
    int next = runtime.indexOf("void stopForDisable() {");
    assertTrue(method > 0 && next > method, "用例锚点失效");
    String body = runtime.substring(method, next);
    assertTrue(body.indexOf("digAirCorrector = null;") < body.indexOf("corrector.stop()"),
        "必须先置空再停");
  }

  /** 注册走可注入的序列（可离线测「一半失败逆序回滚」），且 start 幂等。 */
  @Test
  void registrationSequenceIsInjectableAndIdempotent() throws IOException {
    String corrector = corrector();
    assertTrue(corrector.contains("static boolean register(Registrar registrar)"), "注册序列必须可离线测");
    assertTrue(corrector.contains("static void unregister(Registrar registrar)"), "注销序列必须可离线测");
    int start = corrector.indexOf("public boolean start() {");
    int stop = corrector.indexOf("public void stop() {");
    assertTrue(start > 0 && stop > start, "用例锚点失效");
    String body = corrector.substring(start, stop);
    assertTrue(body.contains("if (registered) {"), "二次注册必须幂等（不重复挂监听）");
    assertTrue(body.contains("register(registrar)"), "start 必须走同一条注册序列");
  }

  /** 发包异常必须可见：独立计数并进入停用汇总行。 */
  @Test
  void sendFailureIsVisibleInTheStopSummary() throws IOException {
    String corrector = corrector();
    assertTrue(corrector.contains("sendFailed"), "发包异常要单独计数");
    int summary = corrector.indexOf("挖掘空气格纠正汇总");
    assertTrue(summary > 0, "停用汇总行必须存在");
    assertTrue(corrector.substring(summary).contains("sendFailed.sum()"), "汇总行必须包含发包失败");
  }

  /** 纠正包是单播空气：不得取消原包、不得写世界。 */
  @Test
  void correctionIsPureUnicastAndNeverCancelsInput() throws IOException {
    String corrector = corrector();
    for (String forbidden : new String[] {"setCancelled(true)", "setBlockData(", ".setType(",
        "World#setBlock"}) {
      assertFalse(corrector.contains(forbidden), "不得过滤原输入/写世界：" + forbidden);
    }
  }
}