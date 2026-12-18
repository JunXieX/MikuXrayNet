package net.mikumc.mikuxraynet.bandwidth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import net.mikumc.mikuxraynet.bandwidth.BlockChangeBatch.Update;
import net.mikumc.mikuxraynet.util.PlayerWorldIndex.WorldContext;
import org.bukkit.World;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 「已封存、尚未写出」这段窗口里发生的<b>直接下发</b>必须最终胜出 —— 发送顺序的确定性回归。
 *
 * <p><b>要防的现场</b>：某格旧态 SAND 进了合并窗口 → 窗口到期、{@code flushInternal} 把 {@code Pending}
 * 摘出表并开始聚簇 → 同一格来了「立即 AIR」直发（玩家挖掉它），客户端立刻变成空气 → 合并包这才写出，
 * 把 SAND 盖回去。若该格此后再无更新，客户端<b>永久</b>停在 SAND（挖不掉的假方块），不是一帧抖动。
 *
 * <p><b>本文件覆盖两类东西</b>：① 纯逻辑（{@link BlockChangeMerger.LateWrites} 登记簿与
 * {@link BlockChangeMerger#planLateCorrections} 补正计划）在具体交付顺序下的终态；
 * ② 生产接线（登记簿发布时点、两条写出路径都要补正、补发包闸早于入缓冲、切世界后不再补）的源码守门。
 * 链路本身依赖 ProtocolLib 封包与玩家实体，离线造不出来，因此「写出」用一个显式的线序模型表示：
 * 一次 {@code write} 就是一次真正抵达客户端的包，终态取最后一次写。
 */
class BlockChangeLateDeliveryTest {

  private static final int X = 12;
  private static final int Y = 64;
  private static final int Z = -7;

  private static WorldContext context(String worldName, long session) {
    // World 引用传 null：登记簿只比世界名与代次，不碰世界对象（离线用例也是同样的语义）
    return new WorldContext(worldName, null, World.Environment.NORMAL, -64, 24, session);
  }

  private static Update<String> at(int x, int y, int z, String state) {
    return new Update<>(x, y, z, state);
  }

  private static List<List<Update<String>>> one(int x, int y, int z, String state) {
    return List.of(List.of(at(x, y, z, state)));
  }

  private static Map<BlockChangeMerger.Coord, Long> none() {
    return new LinkedHashMap<>();
  }

  /**
   * 客户端最终态：按写出顺序应用，最后一次写决定该格的值。
   *
   * <p>这就是「实际交付次序」的模型——顺序敏感才是本文件的意义，所以这里宁可显式记录序列。
   */
  private static final class Wire {
    private final Map<String, String> last = new LinkedHashMap<>();
    private final List<String> order = new ArrayList<>();

    void write(BlockChangeMerger.Coord coord, String state) {
      last.put(key(coord), state);
      order.add(key(coord) + "=" + state);
    }

    String state(BlockChangeMerger.Coord coord) {
      return last.get(key(coord));
    }

    List<String> order() {
      return order;
    }

    private static String key(BlockChangeMerger.Coord coord) {
      return coord.x() + "," + coord.y() + "," + coord.z();
    }
  }

  /** 把一轮补正计划按「写出」应用上去（生产里由 sendSection 完成，这里只关心线序与终值）。 */
  private static void applyPlan(Wire wire, BlockChangeMerger.LatePlan<String> plan) {
    for (Map.Entry<BlockChangeMerger.Coord, BlockChangeMerger.LateWrites.Delivery<String>> entry
        : plan.entries().entrySet()) {
      wire.write(entry.getKey(), entry.getValue().data());
    }
  }

  @Test
  void batchPassAfterDetachPreservesTheMostRecentBlock() {
    var registry = new BlockChangeMerger.LateWriteRegistry<String>();
    UUID player = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    WorldContext world = context("world", 7L);
    var coord = new BlockChangeMerger.Coord(X, Y, Z);
    assertFalse(registry.needsPassTracking(player, false));
    assertTrue(registry.needsPassTracking(player, true));
    var sealed = registry.begin(player, world);
    try {
      List<Update<String>> direct = new ArrayList<>();
      for (int i = 0; i < BlockChangeMerger.MULTI_BLOCK_BATCH_THRESHOLD; i++) {
        direct.add(at(X + i, Y, Z, "AIR"));
      }
      assertTrue(BlockChangeMerger.bypassesMerge(true, direct.size()));
      assertFalse(registry.needsPassTracking(other, false), "其他接收者的批次不应触发解包");
      if (registry.needsPassTracking(player, false)) {
        registry.record(player, world, direct);
      }
      var plan = BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), sealed, none());
      assertTrue(plan.entries().containsKey(coord), "已摘出待发窗口的大包直通仍须覆盖旧沙");
      assertEquals("AIR", plan.entries().get(coord).data());
    } finally {
      registry.finish(player, sealed);
    }
    assertFalse(registry.needsPassTracking(player, false));
  }

  @Test
  @DisplayName("负例 1 · 旧批已摘出→同格新空气直发→旧批到达：补正后终态必须是空气")
  void lateAirWinsOverOlderSealedWrite() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 7L);
    BlockChangeMerger.Coord coord = new BlockChangeMerger.Coord(X, Y, Z);

    // ① 封存：旧批（SAND）已从 pending 摘出，尚未写出
    BlockChangeMerger.LateWrites<String> log = registry.begin(player, world);
    // ② 封存之后、写出之前：同一格的「立即 AIR」直发（玩家把这块挖掉）
    registry.record(player, world, List.of(at(X, Y, Z, "AIR")));

    // ③ 旧批这才写出：没有补正时客户端最终停在 SAND —— 这就是 bug 现场
    Wire wire = new Wire();
    wire.write(coord, "AIR");
    wire.write(coord, "SAND");
    assertEquals("SAND", wire.state(coord), "不补正时的错误终态（这条断言就是 bug 本身）");

    // ④ 交付完成后补正
    BlockChangeMerger.LatePlan<String> plan =
        BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), log, none());
    assertEquals(1, plan.entries().size(), "本批写出的这一格必须进补正计划");
    applyPlan(wire, plan);
    assertEquals("AIR", wire.state(coord), "补正之后终态必须是空气（该格此后再无更新也不留鬼影）");
    assertEquals(List.of("12,64,-7=AIR", "12,64,-7=SAND", "12,64,-7=AIR"), wire.order(),
        "实际交付次序：直发 → 旧批 → 补正");

    registry.finish(player, log);
    assertTrue(registry.isEmpty(), "批次交付结束后登记簿必须摘除（不留常驻内存）");
  }

  @Test
  @DisplayName("负例 2 · 旧批在途 + 新窗口仍有 pending：直发必须同时记给两者，旧批才不会以旧值收尾")
  void deliveryIsRecordedForBothTheInflightBatchAndTheNewWindow() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 7L);
    BlockChangeMerger.Coord coord = new BlockChangeMerger.Coord(X, Y, Z);

    // 批 A：已摘出、正在写出（在途）；批 B：新窗口已经在 pending 里（尚未交付）
    BlockChangeMerger.LateWrites<String> inflightA = registry.begin(player, world);
    BlockChangeMerger.LateWrites<String> windowB = registry.begin(player, world);

    // 近身直发同一格空气。生产里这一步同时做两件事：写进 B 的 passed，并登记到所有在途批次（含 A）。
    registry.record(player, world, List.of(at(X, Y, Z, "AIR")));

    Wire wire = new Wire();
    wire.write(coord, "AIR");
    wire.write(coord, "SAND"); // A 写出旧值
    applyPlan(wire, BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), inflightA, none()));
    assertEquals("AIR", wire.state(coord), "A 必须在写出后补正；只记给 B 的 passed 救不了已摘表的 A");

    // B 之后交付时，同坐标已由 passed 剔除（这里用空计划表达「无旧值可写」）
    assertTrue(BlockChangeMerger.planLateCorrections(List.of(List.of()), windowB, none()).entries()
        .isEmpty(), "B 的成员已被 last-write-wins 剔除，不会再写出旧值");
  }

  @Test
  @DisplayName("负例 3 · 同一格：先空气、后合法放置 —— 补正必须发最新那次放置")
  void laterPlacementSupersedesEarlierAir() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 7L);
    BlockChangeMerger.Coord coord = new BlockChangeMerger.Coord(X, Y, Z);

    BlockChangeMerger.LateWrites<String> log = registry.begin(player, world);
    registry.record(player, world, List.of(at(X, Y, Z, "AIR")));
    registry.record(player, world, List.of(at(X, Y, Z, "STONE")));

    Wire wire = new Wire();
    wire.write(coord, "DIRT");
    applyPlan(wire, BlockChangeMerger.planLateCorrections(one(X, Y, Z, "DIRT"), log, none()));
    assertEquals("STONE", wire.state(coord), "补正按每坐标版本取最新：后放的合法方块必须保留");
  }

  @Test
  @DisplayName("负例 4 · 多玩家：一个玩家的直发不会进另一个玩家的补正计划")
  void lateDeliveriesAreIsolatedPerPlayer() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    WorldContext world = context("world", 7L);
    UUID alpha = UUID.randomUUID();
    UUID beta = UUID.randomUUID();
    BlockChangeMerger.LateWrites<String> alphaLog = registry.begin(alpha, world);
    BlockChangeMerger.LateWrites<String> betaLog = registry.begin(beta, world);

    registry.record(alpha, world, List.of(at(X, Y, Z, "AIR")));

    assertEquals(1, BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), alphaLog, none())
        .entries().size(), "alpha 自己的直发必须补正");
    assertTrue(BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), betaLog, none())
        .entries().isEmpty(), "beta 的同格旧批不得被 alpha 的直发影响");
  }

  @Test
  @DisplayName("负例 5 · 切世界/重连：不属于同一代世界的直发不登记、不补正")
  void deliveriesFromAnotherWorldGenerationAreDropped() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    UUID player = UUID.randomUUID();
    BlockChangeMerger.LateWrites<String> log = registry.begin(player, context("world", 7L));

    registry.record(player, context("world_nether", 8L), List.of(at(X, Y, Z, "AIR")));
    assertTrue(BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), log, none()).entries()
        .isEmpty(), "另一维度/另一代的直发不能拿来补正本批");

    // 同名世界但代次不同（同名重连）：世界名一样，只有代次能区分
    registry.record(player, context("world", 9L), List.of(at(X, Y, Z, "AIR")));
    assertTrue(BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), log, none()).entries()
        .isEmpty(), "同名世界重连后也属于另一代，必须丢弃");
  }

  @Test
  @DisplayName("负例 6 · 失败路径：本批没有写出任何坐标时补正计划为空（不凭空发纠正包）")
  void noWriteMeansNoCorrection() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 7L);
    BlockChangeMerger.LateWrites<String> log = registry.begin(player, world);
    registry.record(player, world, List.of(at(X, Y, Z, "AIR")));

    // 整批被丢弃 / 玩家离线 / 连接换代：survivors 为空 → 没有任何写出 → 不该补
    assertTrue(BlockChangeMerger.planLateCorrections(List.of(), log, none()).entries().isEmpty());
    // 本批写出的是别的坐标：同格直发不属于本批，同样不补
    assertTrue(BlockChangeMerger.planLateCorrections(one(X + 9, Y, Z + 3, "SAND"), log, none())
        .entries().isEmpty());
  }

  @Test
  @DisplayName("负例 7 · 两个在途批次：同一笔直发对两条都可见，各自补正、互不顶掉")
  void twoInFlightBatchesBothSeeTheDelivery() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 7L);
    BlockChangeMerger.LateWrites<String> first = registry.begin(player, world);
    BlockChangeMerger.LateWrites<String> second = registry.begin(player, world);
    assertEquals(2, registry.activeBatches(), "同一玩家可以同时有两个在途批次（冲刷 + 内联交付）");

    registry.record(player, world, List.of(at(X, Y, Z, "AIR")));
    assertEquals(1, BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), first, none())
        .entries().size());
    assertEquals(1, BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), second, none())
        .entries().size(), "后一条不顶掉前一条：两条都得看得到这笔直发");

    registry.finish(player, first);
    assertEquals(1, registry.activeBatches());
    assertEquals(1, BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), second, none())
        .entries().size(), "先结束的那条摘表后，另一条的登记仍然有效");
    registry.finish(player, second);
    assertTrue(registry.isEmpty());
  }

  @Test
  @DisplayName("负例 8 · 每坐标版本：一个坐标推进不会跳过另一个坐标的慢发布")
  void perCoordinateVersionsDoNotSkipOtherCoordinates() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 7L);
    BlockChangeMerger.LateWrites<String> log = registry.begin(player, world);
    BlockChangeMerger.Coord left = new BlockChangeMerger.Coord(X, Y, Z);
    BlockChangeMerger.Coord right = new BlockChangeMerger.Coord(X + 1, Y, Z);

    // 坐标 A 版本推到 3（全局 floor 设计会把它当成「已推进」），坐标 B 只到 1
    registry.record(player, world, List.of(at(X, Y, Z, "A1")));
    registry.record(player, world, List.of(at(X, Y, Z, "A2")));
    registry.record(player, world, List.of(at(X, Y, Z, "A3")));
    registry.record(player, world, List.of(at(X + 1, Y, Z, "B1")));

    BlockChangeMerger.LatePlan<String> plan = BlockChangeMerger.planLateCorrections(
        List.of(List.of(at(X, Y, Z, "SAND"), at(X + 1, Y, Z, "SAND"))), log, none());
    assertEquals("A3", plan.entries().get(left).data());
    assertEquals("B1", plan.entries().get(right).data(), "B 的版本不受 A 影响，绝不能被跳过");
    assertEquals(3L, plan.written().get(left).longValue());
    assertEquals(1L, plan.written().get(right).longValue());

    // 下一轮：A 已写到 3、B 已写到 1；只补新增
    registry.record(player, world, List.of(at(X + 1, Y, Z, "B2")));
    BlockChangeMerger.LatePlan<String> next = BlockChangeMerger.planLateCorrections(
        List.of(List.of(at(X, Y, Z, "SAND"), at(X + 1, Y, Z, "SAND"))), log, plan.written());
    assertFalse(next.entries().containsKey(left), "A 没有新增 → 不重复发");
    assertEquals("B2", next.entries().get(right).data());
  }

  @Test
  @DisplayName("负例 9 · 收尾自检：仍高于已写版本时必须能被 hasNewerThan 检出（不以旧值收工）")
  void tailSelfCheckSeesRemainingNewerDeliveries() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 7L);
    BlockChangeMerger.LateWrites<String> log = registry.begin(player, world);
    BlockChangeMerger.Coord coord = new BlockChangeMerger.Coord(X, Y, Z);

    registry.record(player, world, List.of(at(X, Y, Z, "AIR")));
    BlockChangeMerger.LatePlan<String> plan =
        BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), log, none());
    Map<BlockChangeMerger.Coord, Long> written = new LinkedHashMap<>(plan.written());
    assertFalse(log.hasNewerThan(one(X, Y, Z, "SAND"), written), "刚写完这一版：自检必须判「已收敛」");

    registry.record(player, world, List.of(at(X, Y, Z, "STONE")));
    assertTrue(log.hasNewerThan(one(X, Y, Z, "SAND"), written),
        "收尾之后仍有更新必须被检出：据此再补一次，绝不以旧值收尾");
    BlockChangeMerger.LatePlan<String> tail =
        BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), log, written);
    assertEquals("STONE", tail.entries().get(coord).data());
  }

  @Test
  @DisplayName("负例 10 · 同格在最后一次读/写之间改变：写出后复核必须补最新值，否则停在旧态")
  void deliveryBetweenLastReadAndWriteIsClosedByPostWriteProbe() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 7L);
    BlockChangeMerger.Coord coord = new BlockChangeMerger.Coord(X, Y, Z);
    BlockChangeMerger.LateWrites<String> log = registry.begin(player, world);

    registry.record(player, world, List.of(at(X, Y, Z, "AIR")));
    // 最后一次读取：看到 AIR(v1)
    BlockChangeMerger.LatePlan<String> plan =
        BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), log, none());
    assertEquals("AIR", plan.entries().get(coord).data());

    // 读取之后、写出之前又来一笔（STONE, v2）——这就是不许声称已消除的那段窗口
    registry.record(player, world, List.of(at(X, Y, Z, "STONE")));

    Wire wire = new Wire();
    wire.write(coord, "SAND");
    applyPlan(wire, plan); // 写出 v1
    assertEquals("AIR", wire.state(coord), "此刻客户端停在 v1：这正是只有收尾校正时的残余");

    // 写出后复核（随包 post-listener 到达时执行）：只对本包坐标再读一次
    BlockChangeMerger.LatePlan<String> recheck =
        BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), log, plan.written());
    assertEquals("STONE", recheck.entries().get(coord).data(), "复核必须看到读/写之间新增的那笔");
    applyPlan(wire, recheck);
    assertEquals("STONE", wire.state(coord), "写出后复核补上最新值 → 终态正确");

    // 且不会形成补发链：再复核一次必须为空
    assertTrue(BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), log, recheck.written())
        .entries().isEmpty(), "复核只补一次，不形成链");
  }

  @Test
  @DisplayName("负例 11 · 提交后、回调前又有新直发：登记簿必须仍然可见，复核要能补上它")
  void deliveryAfterSubmitButBeforeCallbackIsStillCorrected() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 7L);
    BlockChangeMerger.Coord coord = new BlockChangeMerger.Coord(X, Y, Z);
    BlockChangeMerger.LateWrites<String> log = registry.begin(player, world);

    registry.record(player, world, List.of(at(X, Y, Z, "AIR")));
    BlockChangeMerger.LatePlan<String> plan =
        BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), log, none());
    Wire wire = new Wire();
    wire.write(coord, "SAND");
    applyPlan(wire, plan);                       // 补正包已提交（入队）

    // 提交之后、事件循环写出并回调之前，又发生一次同格直发
    registry.record(player, world, List.of(at(X, Y, Z, "STONE")));
    assertEquals("AIR", wire.state(coord), "此刻包还没真正写出，终态仍是上一版");

    // 回调（写出后复核）必须能看到它——前提是登记簿此刻仍然可见（B3：不能在 deliver 返回时就摘表）
    BlockChangeMerger.LatePlan<String> recheck =
        BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), log, plan.written());
    assertEquals("STONE", recheck.entries().get(coord).data(),
        "登记簿若已摘表，这里会看不到 STONE —— 正是 B3 要防的漏");
    applyPlan(wire, recheck);
    assertEquals("STONE", wire.state(coord), "复核补上后终态正确");

    registry.finish(player, log);                 // 最后一个回调结束才摘
    assertTrue(registry.isEmpty());
  }

  @Test
  void firstSectionMayFinishBeforeTheNextSectionIsSubmitted() {
    var registry = new BlockChangeMerger.LateWriteRegistry<String>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 7L);
    var log = registry.begin(player, world);
    try (var timer = new ManualLeaseTimer()) {
      var lease = new BlockChangeMerger.LateLogLease(timer, () -> registry.finish(player, log));
      lease.arm();
      lease.release(); // 第一段已经写出；发送方尚未提交第二段。
      lease.arm();
      registry.record(player, world, List.of(at(X, Y + 16, Z, "AIR")));
      lease.finishSubmission(); // 发送方结束，第二段仍在途。
      var plan = BlockChangeMerger.planLateCorrections(one(X, Y + 16, Z, "SAND"), log, none());
      var latest = plan.entries().get(new BlockChangeMerger.Coord(X, Y + 16, Z));
      assertTrue(latest != null, "第一段先回执时，第二段仍须收到同格的新状态");
      assertEquals("AIR", latest.data());
      lease.release();
      assertTrue(registry.isEmpty(), "发送方和最后一个回执结束后才摘除登记簿");
    }
  }

  @Test
  void inlineCallbacksAndAnEmptyBatchNeedNoTimeout() {
    try (var timer = new ManualLeaseTimer()) {
      var removals = new java.util.concurrent.atomic.AtomicInteger();
      var lease = new BlockChangeMerger.LateLogLease(timer, removals::incrementAndGet);
      lease.arm();
      lease.release();
      lease.arm();
      lease.release();
      assertEquals(0, removals.get());
      lease.finishSubmission();
      assertEquals(1, removals.get());
      new BlockChangeMerger.LateLogLease(timer, removals::incrementAndGet).finishSubmission();
      assertEquals(2, removals.get());
      assertTrue(timer.getQueue().isEmpty());
      assertEquals(0, timer.schedules);
    }
  }

  @Test
  void missingCallbackExpiresOnceAndALateCallbackDoesNotUnregisterAgain() {
    try (var timer = new ManualLeaseTimer()) {
      var removals = new java.util.concurrent.atomic.AtomicInteger();
      var lease = new BlockChangeMerger.LateLogLease(timer, removals::incrementAndGet);
      lease.arm();
      assertEquals(0, timer.schedules, "尚在提交时不应启动回执超时");
      lease.finishSubmission();
      assertEquals(0, removals.get());
      assertEquals(1, timer.schedules);
      assertEquals(1000L, timer.delayMillis);
      timer.getQueue().element().run(); // 手动推进真实的 ScheduledFuture，不等待墙钟。
      assertEquals(1, removals.get());
      lease.release();
      assertEquals(1, removals.get());
    }
  }

  @Test
  void stoppedExecutorCannotStrandARegistration() {
    try (var timer = new ManualLeaseTimer()) {
      var removals = new java.util.concurrent.atomic.AtomicInteger();
      var lease = new BlockChangeMerger.LateLogLease(timer, removals::incrementAndGet);
      lease.arm();
      timer.shutdown();
      lease.finishSubmission();
      assertEquals(1, removals.get());
      lease.release();
      assertEquals(1, removals.get());
    }
  }

  private static final class ManualLeaseTimer extends ScheduledThreadPoolExecutor {
    int schedules;
    long delayMillis;

    ManualLeaseTimer() {
      super(1);
      setRemoveOnCancelPolicy(true);
      setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    @Override
    public java.util.concurrent.ScheduledFuture<?> schedule(Runnable task, long delay,
        java.util.concurrent.TimeUnit unit) {
      schedules++;
      delayMillis = unit.toMillis(delay);
      return super.schedule(task, 1, java.util.concurrent.TimeUnit.DAYS);
    }
  }

  @Test
  @DisplayName("直发快路：没有在途批次时不登记（登记簿为空，且之后开的批次看不到更早的直发）")
  void recordWithoutInflightBatchIsNoOp() {
    BlockChangeMerger.LateWriteRegistry<String> registry = new BlockChangeMerger.LateWriteRegistry<>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 7L);

    registry.record(player, world, List.of(at(X, Y, Z, "AIR")));
    assertTrue(registry.isEmpty(), "没有在途批次时登记是纯 no-op");

    BlockChangeMerger.LateWrites<String> log = registry.begin(player, world);
    assertTrue(BlockChangeMerger.planLateCorrections(one(X, Y, Z, "SAND"), log, none()).entries()
        .isEmpty(), "批次开始之前的直发比本批更旧，不该补正");
  }

  @Test
  @DisplayName("接线守门：登记先于 flushed 置位；两条写出路径都补正；切世界后不再补；补发包闸早于入缓冲")
  void wiringOrderIsPinned() throws Exception {
    String merger = source("bandwidth/BlockChangeMerger.java");

    for (String signature : new String[] {
        "private boolean flushInternal(Pending target) {",
        "private void discard(Pending target, ThrottleStats.DiscardSource source, String destination) {"}) {
      String body = methodBody(merger, signature);
      assertTrue(body.length() > 400, signature + " 必须仍存在");
      int begin = body.indexOf("lateWrites.begin(");
      int cas = body.indexOf("flushed.compareAndSet(false, true)");
      assertTrue(begin >= 0, signature + " 必须在封存前发布登记簿");
      assertTrue(cas > begin,
          "登记簿必须发布在 flushed 置位之前：置位后封包线程不再往缓冲记账，中间不能有记账真空");
      assertTrue(body.contains("leaseFor(target.uuid, lateLog)"),
          signature + " 必须在封存时创建租约（摘表由租约统一收口，不在 finally 直接 finish）");
    }

    String deliver = methodBody(merger, "private void deliver(UUID playerId");
    assertEquals(2, countOf(deliver, "correctLateDeliveries("),
        "成功路径与「校验失败改逐条补发」路径都必须补正");
    assertTrue(deliver.indexOf("correctLateDeliveries(") > deliver.indexOf("trySendMerged("),
        "补正必须在写出之后：先写出本批，再按最新直发值补帧");

    String correct = methodBody(merger, "private void correctLateDeliveries(");
    assertTrue(correct.contains("stillDeliverable("),
        "每一轮补写前都要复核连接/世界：切世界后的晚补会把旧世界坐标画进新世界");
    assertTrue(correct.indexOf("stillDeliverable(") < correct.indexOf("sendLatePlan("),
        "复核必须早于补写");
    assertTrue(correct.contains("hasNewerThan("), "收尾必须自检：仍有更新时不得以旧值收工");

    String sendLate = methodBody(merger, "private void sendLatePlan(");
    assertTrue(sendLate.contains("sendSection(player, section.getKey(), blocks, true, post)"),
        "补正包必须走 echo 发送：MONITOR 观察者仍会看到 filters=false 的包，必须让它按回声早退");
    assertTrue(sendLate.contains("TailOrderProbe("),
        "每个实际发出的 section 都要挂写出后复核（独审 B2：收尾轮没有下一轮，只挂最后一个会漏）");
    assertTrue(sendLate.contains("probeTail && lease != null") && !sendLate.contains("--remaining"),
        "每个 section 各自持有独立回调，不再按「最后一个」挑选");
    assertTrue(sendLate.contains("lease.arm()") && sendLate.contains("lease.release()"),
        "本包构造失败时释放本次预留，不拿全局能力标记代替单包回执");
    for (String signature : new String[] {
        "private boolean flushInternal(Pending target) {",
        "private void discard(Pending target, ThrottleStats.DiscardSource source, String destination) {"}) {
      String body = methodBody(merger, signature);
      assertTrue(body.contains("lateLease.finishSubmission()"),
          signature + " 必须在「没有回调在飞」时才摘表（B3），不能在 deliver 返回时就 finish");
      assertFalse(body.contains("lateWrites.finish("),
          signature + " 不得直接摘表：摘表统一走租约");
    }
    String probe = methodBody(merger, "private final class TailOrderProbe extends PacketPostAdapter {");
    assertTrue(probe.contains("lease.release()"), "回调必须在 finally 里释放租约");
    assertTrue(probe.indexOf("lease.release()") > probe.indexOf("onPostEvent"),
        "释放必须在回调体内（写出完成）而不是构造时");
    assertTrue(probe.contains("sendLatePlan(player, playerId, connection, pinned, lateLog, recheck, false, null)"),
        "复核后的补写不得再挂回调：只补一次，不形成链（这条在 probe 体内，不在 sendLatePlan 体内）");
    String echo = methodBody(merger,
        "private boolean sendSection(Player player, SectionKey section, List<Update<WrappedBlockData>> blocks,");
    assertTrue(echo.contains("ReplayPackets.marker("),
        "echo 包必须带随包回声标记，否则 observeUpdatesWithoutRevealer 会把补正记成世界变更（自记账）");
    int echoSendAt = echo.indexOf("sendServerPacket(player, packet, marker, false)");
    int plainSendAt = echo.indexOf("sendServerPacket(player, packet, false)");
    assertTrue(echoSendAt > 0 && plainSendAt > echoSendAt,
        "echo 分支（带 marker）必须在前：后面那条无标记发送是 else 分支，"
            + "不是 catch 里的兜底（catch 兜底在 echo 分支内部，位于 marker 发送之后）");

    String onSending = methodBody(merger, "public void onPacketSending(PacketEvent event) {");
    int replay = onSending.indexOf("ReplayPackets.isReplay(");
    assertTrue(replay >= 0, "补发包身份闸必须存在");
    assertTrue(replay < onSending.indexOf("bypassesMerge("), "补发包闸必须早于批量直通判定");
    assertTrue(replay < onSending.indexOf("computeIfAbsent("), "补发包闸必须早于任何入缓冲路径");
    int gateAt = onSending.indexOf("orderingUnavailable.get()");
    assertTrue(gateAt >= 0 && gateAt < onSending.indexOf("computeIfAbsent("),
        "有序交付能力不可用时必须在入缓冲之前直通：从源头不延迟、不取消原包");
    String echoSend = methodBody(merger,
        "private boolean sendSection(Player player, SectionKey section, List<Update<WrappedBlockData>> blocks,");
    assertTrue(echoSend.contains("orderingUnavailable.compareAndSet(false, true)")
            && echoSend.contains("scheduleFlushAll()"),
        "回声/回调发不出去时必须置位能力闸并立刻交付既有缓冲（不让已取消的原包丢掉）");
    assertTrue(onSending.contains("rememberDeliveredOnUnverified(event, PlayerWorldIndex.context("),
        "补发包直通时仍要作废旧态（缓冲/在途批次里的同坐标旧值）");

    assertEquals(2, countOf(merger, "recordLateDelivery(event, playerId, context);"),
        "两条坐标-only 直发路径都必须登记到在途批次（新窗口的 passed 救不了已摘表的旧批）");
    String parsed = methodBody(merger, "private void rememberDelivered(UUID playerId");
    assertTrue(parsed.contains("rememberPass("), "已解析值的直发仍要作废旧态");
    assertTrue(parsed.contains("lateWrites.record("), "已解析值的直发同样要登记到在途批次");
    String unverified = methodBody(merger, "private void rememberDeliveredOnUnverified(");
    assertTrue(unverified.contains("rememberDeliveredCoords("), "未知/冲突路径同样要记账");
  }

  private static String source(String relative) throws Exception {
    return Files.readString(Path.of("src/main/java/net/mikumc/mikuxraynet/" + relative))
        .replace("\r\n", "\n");
  }

  /** 取方法体：从签名截到其后第一个「两空格缩进的右花括号」（与 arch 守门同一取法）。 */
  private static String methodBody(String source, String signature) {
    int start = source.indexOf(signature);
    if (start < 0) {
      return "";
    }
    int end = source.indexOf("\n  }", start);
    return end < 0 ? source.substring(start) : source.substring(start, end);
  }

  private static int countOf(String text, String token) {
    int count = 0;
    int from = 0;
    while (true) {
      int at = text.indexOf(token, from);
      if (at < 0) {
        return count;
      }
      count++;
      from = at + token.length();
    }
  }

  @Test
  void inflightBatchesRetainOnlyTheirOwnCoordinates() {
    var registry = new BlockChangeMerger.LateWriteRegistry<String>();
    UUID player = UUID.randomUUID();
    WorldContext world = context("world", 23L);
    var left = new BlockChangeMerger.Coord(0, Y, Z);
    var right = new BlockChangeMerger.Coord(1, Y, Z);
    var a = registry.begin(player, world, Set.of(left));
    var b = registry.begin(player, world, Set.of(right));
    List<Update<String>> direct = new ArrayList<>();
    for (int i = 0; i < 4096; i++) {
      direct.add(at(i, Y, Z, "AIR"));
    }
    registry.record(player, world, direct);
    registry.record(player, world, List.of(at(0, Y, Z, "STONE")));
    assertEquals(1, a.size());
    assertEquals(1, b.size());
    assertEquals("STONE", a.newest(left, 1L).data());
    assertEquals("AIR", b.newest(right, 0L).data());
    assertTrue(a.newest(right, 0L) == null);
    assertTrue(b.newest(left, 0L) == null);
    registry.finish(player, a);
    registry.finish(player, b);
    assertTrue(registry.isEmpty());
  }
}
