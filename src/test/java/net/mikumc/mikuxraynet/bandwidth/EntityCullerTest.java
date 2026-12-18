package net.mikumc.mikuxraynet.bandwidth;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.papermc.paper.event.player.PlayerTrackEntityEvent;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import net.mikumc.mikuxraynet.config.BandwidthConfig;
import net.mikumc.mikuxraynet.occlusion.OcclusionEngine;
import net.mikumc.mikuxraynet.occlusion.OcclusionStats;
import net.mikumc.mikuxraynet.occlusion.OcclusionStores;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.ComplexEntityPart;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.BoundingBox;
import org.junit.jupiter.api.Test;

/**
 * 实体射线剔除的「隐藏 → 恢复」账本回归。
 *
 * <p>真机反馈「实体隐藏 721 / 恢复 299」的不对称是否安全，取决于三件事：① 隐藏与恢复的触发条件成对；
 * ② 实体失效（死亡 / 卸载）时隐藏记录被清理（不泄漏映射）；③ 停用 / 退出有全量恢复入口。
 * 本测试把这三件事逐一钉死。
 *
 * <p><b>遮挡结论的来源</b>：本模块只有异步位图一条射线路径，遮挡结论由专用池算出后经
 * {@code publishAsync} 回投。离线无法构造真实位图与引擎结果，因此这里对「账本类」断言直接把结论
 * （{@code evaluate(..., allBlocked, ...)}）喂给评估入口，对「回投类」断言直接调用
 * {@link EntityCuller#publishAsync} 模拟专用池算完后的回投——两者都不依赖后台线程时序，结果确定。
 *
 * <p>Bukkit 运行时在离线测试环境不可用（服务器的注册 / 调度都是静态状态），因此这里用
 * {@link Proxy} 动态代理 Bukkit 接口作为替身——不引入任何新依赖（pom 只有 junit-jupiter），
 * 也不需要 Mockito 之类的框架。
 */
class EntityCullerTest {

  private static final Logger LOGGER = Logger.getLogger("EntityCullerTest");

  /** 全部用例统一使用的世界名（与 {@link WorldStub} 默认名一致）。 */
  private static final String WORLD_NAME = "world";

  @Test
  void hiddenEntityIsShownAgainWhenTheViewIsClear() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(101, new WorldStub());

    culler.evaluate(player.proxy(), entity.proxy(), true);
    assertEquals(1L, stats.entitiesHidden.sum(), "被完全遮挡必须隐藏");
    assertEquals(1, culler.hiddenCount(), "隐藏账本必须有记录");
    assertEquals(0L, stats.entitiesShown.sum());

    // 重复判定仍然遮挡：不得重复计入隐藏数、不得重复登记（账本按 (玩家, 实体) 去重）
    culler.evaluate(player.proxy(), entity.proxy(), true);
    assertEquals(1L, stats.entitiesHidden.sum(), "同一实体重复判定只算一次隐藏");
    assertEquals(1, culler.hiddenCount());

    // 视线通畅（判定为不被挡）→ 必须恢复显示，且账本同步摘除
    culler.evaluate(player.proxy(), entity.proxy(), false);
    assertEquals(1L, stats.entitiesShown.sum(), "重新可见必须调用 showEntity");
    assertEquals(1, player.showCalls.get(), "恢复必须真的下发 showEntity（否则会残留看不见的怪）");
    assertEquals(0, culler.hiddenCount(), "恢复后账本必须同步摘除");
  }

  /** 实体失效（死亡 / 区块卸载）时只清账本，不调用 showEntity——服务端已自然回收，这正是 721 vs 299 的一部分。 */
  @Test
  void invalidEntityIsDroppedFromTheLedgerWithoutCountingAsShown() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(202, new WorldStub());

    culler.evaluate(player.proxy(), entity.proxy(), true);
    assertEquals(1, culler.hiddenCount());

    entity.valid = false;
    culler.evaluate(player.proxy(), entity.proxy(), false);

    assertEquals(0, culler.hiddenCount(), "失效实体的隐藏记录必须清理，避免映射泄漏");
    assertEquals(0L, stats.entitiesShown.sum(), "已被服务端自然回收的实体不需要（也不该）showEntity");
    assertEquals(0, player.showCalls.get());
  }

  /** 玩家离线时的判定同样只清账本（玩家已看不到实体，恢复无意义）。 */
  @Test
  void offlinePlayerIsDroppedFromTheLedger() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(303, new WorldStub());

    culler.evaluate(player.proxy(), entity.proxy(), true);
    assertEquals(1, culler.hiddenCount());

    player.online = false;
    culler.evaluate(player.proxy(), entity.proxy(), false);

    assertEquals(0, culler.hiddenCount(), "离线玩家的隐藏记录必须清理");
    assertEquals(0L, stats.entitiesShown.sum());
  }

  /** {@link EntityCuller#drainPlayer} 是「全量恢复」的唯一入口：取出并移除该玩家的全部隐藏条目。 */
  @Test
  void drainPlayerHandsOverEveryHiddenEntryForFullRestore() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();

    for (int i = 0; i < 3; i++) {
      culler.evaluate(player.proxy(), new EntityStub(400 + i, world).proxy(), true);
    }
    assertEquals(3, culler.hiddenCount());

    Map<Integer, EntityCuller.HiddenEntry> drained = culler.drainPlayer(player.id());
    assertEquals(3, drained.size(), "必须一次性交出全部隐藏条目");
    assertEquals(0, culler.hiddenCount(), "交出后账本必须为空");
  }

  private static EntityCuller newCuller(ThrottleStats stats) {
    // 启用实体剔除与射线判定；强制可见距离 2 格，均为不影响本测试的取值。
    // 视锥剔除默认关闭：既有用例只关心账本与复检链路，不应受视锥子项影响（视锥行为由专门的用例覆盖）。
    // 不接线遮挡仓库 → 射线遮挡判定在离线环境不可用（走 fail-open 保持可见），账本类断言直接喂结论即可。
    return new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8, frustumOff()), stats);
  }

  /** 关闭视锥剔除的子项（既有用例用）：FOV/距离门取值在此配置下无意义。 */
  private static BandwidthConfig.EntityCulling.Frustum frustumOff() {
    return new BandwidthConfig.EntityCulling.Frustum(false, 110.0D, 0.0D);
  }

  // ------------------------------------------------- 周期复检轮转队列

  /**
   * 轮转覆盖：按位置推进游标，在 {@code ceil(追踪数 / step)} 轮内覆盖全部追踪实体。
   *
   * <p>这是「先可见、之后才被挡住」实体能被收敛到隐藏的前提——旧实现只复检「已隐藏」集合，
   * 因此这类实体永远不会再被评估。
   */
  @Test
  void rotationCoversEveryTrackedEntityWithinBudgetedCycles() {
    EntityCuller.TrackedRotation rotation = new EntityCuller.TrackedRotation();
    int total = 50;
    int step = 10;
    for (int i = 0; i < total; i++) {
      rotation.add(new EntityStub(1000 + i, new WorldStub()).proxy());
    }
    assertEquals(total, rotation.size(), "轮转队列必须登记全部追踪实体");

    Set<Integer> covered = new HashSet<>();
    int cycles = 0;
    int maxCycles = (total + step - 1) / step;
    while (covered.size() < total && cycles < maxCycles) {
      List<Entity> batch = rotation.nextBatch(step);
      assertTrue(batch.size() <= step, "每轮取出的条数不得超过 step（实际 " + batch.size() + "）");
      for (Entity entity : batch) {
        covered.add(entity.getEntityId());
      }
      cycles++;
    }

    assertEquals(total, covered.size(),
        "50 个追踪实体、step 10 → 必须在 " + maxCycles + " 轮内全部取出一次（实际 " + cycles + "）");
  }

  /**
   * 轮转必须推进游标、且<b>不跳过任何实体</b>——已隐藏者同样要排到复检轮次。
   *
   * <p>这正是「遮挡物被炸开后恢复可见」在远距离的唯一入口：通道①对远距离条目刻意不提交判定，
   * 若轮转再跳过已隐藏者，被遮挡隐藏的实体就会一直不可见（直到玩家走近强制可见距离或重新追踪）。
   */
  @Test
  void rotationIncludesHiddenEntitiesSoTheyCanBeReEvaluated() {
    EntityCuller.TrackedRotation rotation = new EntityCuller.TrackedRotation();
    for (int i = 0; i < 6; i++) {
      rotation.add(new EntityStub(2000 + i, new WorldStub()).proxy());
    }

    assertEquals(Set.of(2000, 2001, 2002), idsOf(rotation.nextBatch(3)),
        "第一批必须是最早加入的三个（分片按位置推进）");
    assertEquals(Set.of(2003, 2004, 2005), idsOf(rotation.nextBatch(3)),
        "游标必须照常推进到下一批（否则会饿死后面的实体）");
    assertEquals(Set.of(2000, 2001, 2002), idsOf(rotation.nextBatch(3)),
        "游标必须回绕，保证有限轮内覆盖全部追踪实体");
  }

  /**
   * 「先可见、之后才被遮挡」的实体必须能被收敛到隐藏（走真实 {@code onTrack} → {@code publishAsync} 回投链路）。
   *
   * <p>离线无法跑真实位图射线，因此这里直接调用 {@link EntityCuller#publishAsync} 模拟「专用池算出
   * 完全遮挡并回投」这一步；通道②会提交该实体（提交动作在实体线程同步发生），可见隐藏链路是通的。
   */
  @Test
  void trackedEntityBecomesHiddenOnceEngineReportsOcclusion() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = newCuller(stats);

    // 50 个追踪实体，位置远离玩家（超出强制可见距离 2 格、且视锥关闭）→ 走射线判定通道
    for (int i = 0; i < 50; i++) {
      culler.onTrack(new PlayerTrackEntityEvent(player.proxy(),
          new EntityStub(3000 + i, world).proxy()));
    }
    assertEquals(0, culler.hiddenCount(), "入场首评只提交判定，回投前不得隐藏");

    // 逐个回投「完全遮挡」的判定结果（模拟专用池算完）
    for (int i = 0; i < 50; i++) {
      EntityStub stub = new EntityStub(3000 + i, world);
      culler.publishAsync(player.proxy(), stub.proxy(), WORLD_NAME,
          asyncResult(stub.id(), player), true, true);
    }
    assertEquals(50, culler.hiddenCount(), "回投「完全遮挡」必须把实体隐藏");
    assertEquals(50L, stats.recheckHidden.sum(), "「复检致隐藏」计数必须反映真实收敛（而非恒为 0）");
  }

  /**
   * 通道①的成本上界：已隐藏实体即便「视线已通畅」，只要仍在强制可见距离外，通道①就不提交判定。
   *
   * <p>本用例的实体只由 {@code evaluate} 直接造出、<b>未进入轮转队列</b>，因此本轮复检只可能来自通道①
   * （远距离的再评估由通道②轮转负责，见下一个用例），据此钉死「通道①绝不为远距离条目提交判定」。
   */
  @Test
  void restoreChannelDoesNotReEvaluateFarHiddenEntities() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = newCuller(stats);

    EntityStub far = new EntityStub(7101, world); // 默认位置 (100,65,100)，远超强制可见距离 2 格
    culler.evaluate(player.proxy(), far.proxy(), true);
    assertEquals(1, culler.hiddenCount());

    runRecheckCycles(culler, player, 10, 1);
    assertEquals(1, culler.hiddenCount(),
        "通道①对远距离实体只做近距离恢复，不提交判定 → 它保持隐藏（它的恢复由通道②轮转负责）");
    assertEquals(0L, stats.recheckShown.sum());
  }

  /**
   * 远距离已隐藏实体必须留在轮转队列里、每周期继续被提交（「遮挡物被炸开后恢复」的唯一入口）。
   *
   * <p>走真实入口：实体经 {@code onTrack} 登记进轮转队列并被隐藏，随后每次复检都必须把它提交出去
   * （无论它是否已隐藏），否则它在远距离永远没有再次评估的机会。
   */
  @Test
  void farTrackedEntityKeepsBeingSubmittedByRotation() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = newCuller(stats);

    EntityStub far = new EntityStub(7301, world);
    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), far.proxy()));
    culler.publishAsync(player.proxy(), far.proxy(), WORLD_NAME,
        asyncResult(far.id(), player), true, true);
    assertEquals(1, culler.hiddenCount(), "前置：该实体已被隐藏并登记进轮转队列");

    // 遮挡物消失（墙被炸开/挖开）：轮转复检必须持续提交它 → 回投「通畅」即恢复可见
    culler.recheck(player.proxy());
    culler.publishAsync(player.proxy(), far.proxy(), WORLD_NAME,
        asyncResult(far.id(), player), false, true);

    assertEquals(0, culler.hiddenCount(),
        "遮挡物消失后必须经轮转复检恢复可见（否则玩家在远处一直看不到这个实体）");
    assertEquals(1L, stats.recheckShown.sum(), "恢复应计入「复检致恢复」");
    assertEquals(1, player.showCalls.get(), "必须真的下发 showEntity");
  }

  /**
   * 强制可见距离内的实体一律可见（安全策略）：即便判定为被遮挡，复检也必须把它恢复为可见，
   * 绝不隐藏它。
   */
  @Test
  void entityWithinForceVisibleDistanceIsRestoredAndNeverHidden() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = newCuller(stats);

    // 与玩家重合（强制可见距离内）；直接置为隐藏，模拟「曾被隐藏」
    EntityStub near = new EntityStub(7201, world, 0.5D, 65.0D, 0.5D);
    culler.evaluate(player.proxy(), near.proxy(), true);
    assertEquals(1, culler.hiddenCount());
    long hiddenBefore = stats.entitiesHidden.sum();

    culler.recheck(player.proxy());
    assertEquals(0, culler.hiddenCount(), "强制可见距离内的隐藏实体必须被恢复（安全策略）");
    assertEquals(1L, stats.recheckShown.sum(), "恢复应计入「复检致恢复」");
    assertEquals(hiddenBefore, stats.entitiesHidden.sum(), "强制可见距离内绝不新增隐藏");
  }

  /**
   * Folia 回归：已隐藏实体<b>离开本区域</b>后，周期复检不得读取它的任何状态，且<b>必须保留账本条目</b>。
   *
   * <p>真机症状（Lophine 26.3 / Folia）：{@code EntityCuller.recheck} 在玩家所在区域线程上读跨区域实体的
   * entityId → {@code TickThread.ensureTickThread} <b>先打 ERROR 再抛</b> IllegalStateException，
   * 任务每轮刷屏。这里把「跨区域实体」建模为「归属判定为 false + 一旦被读状态就抛」——
   * 实现里只要还有一次越界读取，本用例即失败。
   *
   * <p><b>为什么条目必须保留（不是泄漏）</b>：{@code owns} 是「当前线程是否拥有该实体的 region」，
   * 玩家移动会让它从 false 变回 true。一旦按「跨区域就删账本」处理，该实体回到本区域时
   * {@code showIfHidden} 再也找不到记录 → 永久隐藏到玩家重登（「该显示却仍隐藏」的方向错误）。
   * 条目本身是有界的：玩家退出、插件停用都会整体清空 {@code hidden}。
   */
  @Test
  void foreignRegionEntityIsSkippedWithoutTouchingItsState() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    // 两者放在不同位置：恢复阶段要能区分「跨区域那条被正确恢复」与「本区域那条仍保持隐藏」
    EntityStub foreign = new EntityStub(7001, world, 300.0D, 65.0D, 300.0D);
    EntityStub owned = new EntityStub(7002, world);
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 7, frustumOff()), stats,
        entity -> !(entity == foreign.proxy() && foreign.foreign), playerId -> false);

    // 先在「同区域」时把两者隐藏（此时读状态合法），随后 foreign 离开本区域
    culler.evaluate(player.proxy(), foreign.proxy(), true);
    culler.evaluate(player.proxy(), owned.proxy(), true);
    assertEquals(2, culler.hiddenCount());
    int readsBefore = foreign.stateReads();
    foreign.foreign = true;

    culler.recheck(player.proxy()); // 关键：不得抛异常（更不得读 foreign 的状态）

    assertEquals(readsBefore, foreign.stateReads(), "跨区域实体一次状态都不得被读取");
    assertEquals(2, culler.hiddenCount(),
        "跨区域条目必须保留（归还会变回 true，删了就会永久隐藏到重登）");

    // 归属恢复（玩家移动回来）后，该条目必须重新生效：近身 → 立即恢复显示
    foreign.foreign = false;
    player.setPosition(300.0D, 65.0D, 300.0D); // 移到 foreign 处 → 强制可见距离内
    culler.recheck(player.proxy());

    assertEquals(1, culler.hiddenCount(), "归属恢复后该实体必须能被正常恢复（证明条目未被删）");
    assertTrue(foreign.stateReads() > readsBefore,
        "归属恢复后应当重新读取该实体的状态（说明条目重新参与复检）");
  }

  /**
   * Folia 回归：玩家退出时，其隐藏列表里的<b>跨区域</b>实体不得被读取任何状态。
   *
   * <p>{@link EntityCuller#onQuit} 与 {@link EntityCuller#restoreAll} 旧实现直接对全部隐藏实体调
   * {@code show}（内部读 {@code isValid}）；跨区域实体会触发 TickThread 校验（真机先打 ERROR 再抛），
   * 虽有 try/catch 兜住不崩，但会周期性刷 ERROR 日志。这里用「一旦被读取就抛 + 读取计数」的替身，
   * 断言退出恢复路径对跨区域实体一次都没碰。
   */
  @Test
  void quitDoesNotTouchForeignRegionEntities() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityStub foreign = new EntityStub(8001, world);
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 7, frustumOff()), stats,
        entity -> entity != foreign.proxy(), playerId -> false);

    culler.evaluate(player.proxy(), foreign.proxy(), true);
    assertEquals(1, culler.hiddenCount());
    int readsBeforeQuit = foreign.stateReads();
    foreign.foreign = true;

    // 用非废弃构造：Paper 已把退出消息迁到 Adventure Component，并把带 QuitReason 的 3 参重载作为
    // 唯一未标记待移除的入口（两个 2 参重载 (Player, String) 与 (Player, Component) 均 forRemoval=true）。
    // 本用例只驱动 onQuit 读 getPlayer()，消息与退出原因的内容都无关紧要。
    assertDoesNotThrow(
        () -> culler.onQuit(new PlayerQuitEvent(player.proxy(), Component.empty(),
            PlayerQuitEvent.QuitReason.DISCONNECTED)),
        "退出恢复不得因跨区域实体抛异常");
    assertEquals(readsBeforeQuit, foreign.stateReads(),
        "跨区域实体的任何状态读取都会在 Folia 上刷 ERROR，退出恢复必须完全跳过它");
    assertEquals(0, culler.hiddenCount(), "账本随退出清空（跨区域实体的恢复交由其所在区域）");
  }

  /** 已隐藏实体与全部追踪实体每周期都提交复检（通道②不再有条数封顶）。 */
  @Test
  void recheckSubmitsEveryHiddenEntityAndEveryTrackedEntity() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();

    // 3 个「入场即被遮挡」的实体：位置离玩家很远（不触发强制可见）→ 复检走通道①；
    // 通道①只做近距离恢复（RESTORE_ONLY），远距离不提交判定，故它们保持隐藏，仍计入「复检提交数」
    for (int i = 0; i < 3; i++) {
      culler.evaluate(player.proxy(), new EntityStub(4000 + i, world).proxy(), true);
    }
    assertEquals(3, culler.hiddenCount());

    // 10 个「远超强制可见距离」的追踪实体：经真实 onTrack 路径登记进轮转队列，且不会被隐藏
    // （位图未接线 → fail-open），从而不占用「已隐藏实体」那条通道。
    // 刻意放在远处：强制可见距离内（近距）的实体由通道① 同拍处理，通道② 会整段跳过它们
    // （见 nearSkipInBatchChannelChangesOnlyTheSubmitCount），那样测不出「通道② 无条数封顶」。
    for (int i = 0; i < 10; i++) {
      EntityStub stub = new EntityStub(5000 + i, world, 200.0D + i, 65.0D, 200.0D);
      culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), stub.proxy()));
    }

    culler.recheck(player.proxy());
    assertEquals(3L + 10L, stats.recheckSubmitted.sum(),
        "每周期 = 已隐藏实体全量复检（3）+ 全部追踪实体（10，无条数封顶）");

    culler.recheck(player.proxy());
    assertEquals(2L * (3 + 10), stats.recheckSubmitted.sum(),
        "已隐藏实体仍须每周期复检（行为不退化）");
    assertEquals(0L, stats.recheckSkippedNear.sum(), "夹具全部在强制可见距离之外，通道② 不应跳过任何实体");
  }

  /**
   * 计数去重：同一实体「既已隐藏、又在轮转队列」时，单周期内的「复检提交」只应计一次。
   *
   * <p>通道①（已隐藏全量复检）与通道②（轮转）会各自遍历到它，若各计一次会让 {@code /mxnet status}
   * 的「实体复检」虚增。去重只影响计数口径，通道②的判定提交照旧执行。
   */
  @Test
  void recheckCountsHiddenAndRotatedEntityOncePerPass() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = newCuller(stats);

    EntityStub entity = new EntityStub(4300, world); // 距玩家约 141 格：远超强制可见距离
    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), entity.proxy()));
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), true, true);
    assertEquals(1, culler.hiddenCount(), "前置：该实体已被隐藏且已登记进轮转队列");

    culler.recheck(player.proxy());
    assertEquals(1L, stats.recheckSubmitted.sum(),
        "既已隐藏又在轮转队列：单周期只计一次复检提交（通道②必须去重）");
  }

  /** 复检通道的计数归属：由遮挡新隐藏 / 恢复可见都要计入「复检致隐藏 / 复检致恢复」。 */
  @Test
  void recheckEvaluationsAttributeNewHidesAndRestores() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(6001, new WorldStub());

    culler.evaluate(player.proxy(), entity.proxy(), false, true);
    assertEquals(0L, stats.recheckHidden.sum(), "视线通畅时复检不得隐藏");
    assertEquals(0, culler.hiddenCount());

    culler.evaluate(player.proxy(), entity.proxy(), true, true);
    assertEquals(1L, stats.recheckHidden.sum(), "复检发现新遮挡必须计入「复检致隐藏」");
    assertEquals(1, culler.hiddenCount());

    culler.evaluate(player.proxy(), entity.proxy(), false, true);
    assertEquals(1L, stats.recheckShown.sum(), "复检重新可见必须计入「复检致恢复」");
    assertEquals(0, culler.hiddenCount());
  }

  /**
   * 登录期快照语义：<b>进入服务器那一刻</b>已带 {@code mikuxraynet.bypass}（即已登记进
   * {@link net.mikumc.mikuxraynet.util.BypassRegistry} 登录快照）的玩家，周期复检必须恢复其
   * <b>全部</b>已隐藏实体，且不再提交任何射线复检。
   */
  @Test
  void recheckRestoresAllHiddenEntitiesForPlayerBypassedAtLogin() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityStub first = new EntityStub(6101, world);
    EntityStub second = new EntityStub(6102, world);
    // 注入「该玩家在登录期快照中」；归属默认按本区域（与生产 Paper 行为一致）
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8, frustumOff()), stats,
        entity -> true, playerId -> playerId.equals(player.id()));

    culler.evaluate(player.proxy(), first.proxy(), true);
    culler.evaluate(player.proxy(), second.proxy(), true);
    assertEquals(2, culler.hiddenCount());
    long submittedBefore = stats.recheckSubmitted.sum();

    culler.recheck(player.proxy());

    assertEquals(0, culler.hiddenCount(), "登录时已带直通权限：账本必须清空（实体恢复可见）");
    assertEquals(2, player.showCalls.get(), "必须对每个被隐藏实体下发 showEntity");
    assertEquals(submittedBefore, stats.recheckSubmitted.sum(), "直通玩家不再提交任何射线复检");
  }

  /**
   * 语义一致性回归：<b>运行期</b>才被授予 {@code mikuxraynet.bypass} 的玩家<b>不会即时生效</b>——
   * 直通判定只读登录期快照，必须重新进入服务器（退出→重登）才按新权限重算，因此本轮复检照常评估、
   * 不恢复已隐藏实体（这是用户要的语义，不是缺陷）。同时本用例也钉死「周期路径不得查权限」。
   */
  @Test
  void runtimeGrantedBypassDoesNotTakeEffectUntilRelogin() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityStub entity = new EntityStub(6201, world);
    // 快照里没有该玩家（登录时未带权限）
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8, frustumOff()), stats,
        owned -> true, playerId -> false);

    culler.evaluate(player.proxy(), entity.proxy(), true);
    assertEquals(1, culler.hiddenCount());
    long submittedBefore = stats.recheckSubmitted.sum();

    culler.recheck(player.proxy());

    assertEquals(1, culler.hiddenCount(), "运行期授权的玩家不在登录快照里：本轮不得恢复，需重进服务器");
    assertEquals(0, player.showCalls.get(), "未直通玩家不得下发 showEntity");
    assertEquals(submittedBefore + 1L, stats.recheckSubmitted.sum(),
        "未直通玩家照常复检其已隐藏实体（周期路径不得查权限）");
  }

  /**
   * 红线：遮挡位图 / 引擎不可用（未接线）时不得隐藏，实体保持可见（fail-open）。
   *
   * <p>位图缺失属「无数据 = 不遮挡 = 少藏」的安全方向：射线遮挡判定整体跳过，实体保持可见；
   * 只有视锥剔除仍可生效。
   */
  @Test
  void missingOcclusionEngineKeepsEntitiesVisible() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats); // 不接线遮挡仓库 → 引擎未起
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(7001, new WorldStub());

    assertFalse(culler.asyncOcclusionActive(), "未接线时遮挡判定不可用");

    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), entity.proxy()));
    culler.recheck(player.proxy());

    assertEquals(0, culler.hiddenCount(), "位图不可用时不得隐藏（fail-open，绝不误藏）");
    assertEquals(0L, stats.entitiesHidden.sum());
    assertEquals(0L, stats.recheckHidden.sum());
  }

  /**
   * 有效采样上限与常量一致：包围盒「朝向玩家一侧」的可见顶点数为 7，正对应
   * {@code entity-culling.ray-samples} 的上限 {@link BandwidthConfig#MAX_RAY_SAMPLES}=7。
   */
  @Test
  void visibleVerticesCountMatchesRaySampleCap() {
    assertEquals(7, BandwidthConfig.MAX_RAY_SAMPLES, "上限常量本身即 7");

    double[][] vertices = EntityCuller.visibleVertices(0.5D, 64.5D, 0.5D,
        10.0D, 64.0D, 10.0D, 11.0D, 66.0D, 11.0D);
    assertEquals(BandwidthConfig.MAX_RAY_SAMPLES, vertices.length,
        "普通包围盒的可见顶点数应恰为上限 7（与 ray-samples 的有效钳制一致）");

    // 极小包围盒退化为 1 个中心点，同样不得超过上限
    double[][] tiny = EntityCuller.visibleVertices(0.5D, 64.5D, 0.5D,
        10.0D, 64.0D, 10.0D, 10.05D, 64.05D, 10.05D);
    assertTrue(tiny.length <= BandwidthConfig.MAX_RAY_SAMPLES, "小包围盒的顶点数不得超过上限");
  }

  /**
   * 停用并发闭合：{@code stop()} 首行置 {@code stopping} 后，任何迟到的复检/评估
   * <b>都不得再隐藏实体</b>——否则会把 {@code restoreAll()} 刚恢复的实体重新藏回（玩家持续不可见）。
   *
   * <p>离线不可构造完整停用链路（{@code restoreAll} 依赖 {@code Bukkit.getOnlinePlayers()}），
   * 因此这里以反射置位 {@code stopping}，只钉死「迟到隐藏被拒」这一关键不变量。
   */
  @Test
  void stopPreventsLateHides() throws Exception {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(9001, new WorldStub());

    setStopping(culler);
    culler.evaluate(player.proxy(), entity.proxy(), true);

    assertEquals(0L, stats.entitiesHidden.sum(),
        "停用开始后不得再隐藏实体（否则会把刚被恢复的实体重新藏回）");
    assertEquals(0, culler.hiddenCount(), "停用开始后账本不得新增记录");
  }

  private static void setStopping(EntityCuller culler) throws Exception {
    Field field = EntityCuller.class.getDeclaredField("stopping");
    field.setAccessible(true);
    field.setBoolean(culler, true);
  }

  // ------------------------------------------------- 遮挡判定（异步位图回投链路）

  /**
   * 构造「已接线遮挡判定」的剔除器（不调 {@code start()}：它依赖 Bukkit 的事件注册，离线不可用）。
   *
   * @param hysteresisCycles 防抖连续次数（0/1 = 立即）
   * @param raySamples       每实体最多尝试的候选顶点数
   */
  private static EntityCuller newAsyncCuller(ThrottleStats stats, OcclusionStores stores,
      OcclusionStats counters, int hysteresisCycles, int raySamples) {
    BandwidthConfig.EntityCulling config = new BandwidthConfig.EntityCulling(true, true, 2.0D, 10,
        raySamples, frustumOff(),
        new BandwidthConfig.EntityCulling.AsyncOcclusion(2.0D, 1, 0, 3, hysteresisCycles));
    return new EntityCuller(new PluginStub().proxy(), config, stats, entity -> true,
        playerId -> false, stores, counters);
  }

  /** 造一条异步回投（内容无关紧要：发布侧只读 {@code entityId}，世界名由参数单独传入）。 */
  private static OcclusionEngine.Request asyncResult(int entityId, PlayerStub player) {
    return new OcclusionEngine.Request(player.id(), entityId, WORLD_NAME, 0L, 0.0D, 0.0D, 0.0D,
        new double[] {1.0D, 1.0D, 1.0D}, (request, occluded) -> {
        });
  }

  /**
   * 遮挡判定<b>取消条数封顶</b>：每周期提交「全部追踪实体」（而非按预算切片）。
   *
   * <p>这是异步化的理由——收敛延迟不再随在线实体数线性增长。提交数是确定性的（提交在实体线程上
   * 同步发生），故断言与引擎线程处理进度无关。
   */
  @Test
  void asyncSubmitsEveryTrackedEntityWithoutCountCap() {
    ThrottleStats stats = new ThrottleStats();
    OcclusionStats counters = new OcclusionStats();
    OcclusionStores stores = new OcclusionStores();
    EntityCuller culler = newAsyncCuller(stats, stores, counters, 1, 8);
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    try {
      culler.startEngine();
      assertTrue(culler.asyncOcclusionActive(), "给出仓库与计数后必须真正接线（否则本用例无意义）");

      int tracked = 30;
      for (int i = 0; i < tracked; i++) {
        // 位置距玩家约 141 格（远超强制可见距离 2 格）→ 走射线判定通道
        culler.onTrack(new PlayerTrackEntityEvent(player.proxy(),
            new EntityStub(31_000 + i, world).proxy()));
      }
      assertEquals(tracked, counters.submitted.sum(),
          "入场首评即全部提交（不受条数封顶）");

      culler.recheck(player.proxy());
      assertEquals(2L * tracked, counters.submitted.sum(),
          "每个复检周期提交全部追踪实体（无条数封顶）");
    } finally {
      culler.closeEngine();
    }
  }

  /** 回投：判定为「完全遮挡」即隐藏，判定为「通畅」即恢复，且恢复/隐藏都计入复检口径。 */
  @Test
  void asyncPublishHidesAndRestoresThroughTheLedger() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler =
        newAsyncCuller(stats, new OcclusionStores(), new OcclusionStats(), 1, 8);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(32_001, new WorldStub());

    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), true, true);
    assertEquals(1, culler.hiddenCount(), "判定为完全遮挡时必须隐藏");
    assertEquals(1L, stats.recheckHidden.sum(), "复检致隐藏必须计入复检口径");

    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), false, true);
    assertEquals(0, culler.hiddenCount(), "判定为通畅时必须恢复并摘除账本");
    assertEquals(1, player.showCalls.get(), "恢复必须真的下发 showEntity");
    assertEquals(1L, stats.recheckShown.sum());
  }

  /**
   * 回投的世界作废守卫：实体已换到另一个世界时，按旧世界几何算出的迟到结果必须丢弃
   * （否则会出现「用 A 世界的墙挡住 B 世界的实体」这类错误隐藏）。
   */
  @Test
  void asyncPublishDiscardsResultFromAnotherWorld() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler =
        newAsyncCuller(stats, new OcclusionStores(), new OcclusionStats(), 1, 8);
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityStub entity = new EntityStub(33_001, world);

    // 前置：实体已被隐藏（模拟「上一周期判定为遮挡」）
    culler.evaluate(player.proxy(), entity.proxy(), true);
    assertEquals(1, culler.hiddenCount());
    long hiddenBefore = stats.entitiesHidden.sum();

    // 结果来自旧世界，但实体已传送到世界 "world_nether" → 必须作废
    world.rename("world_nether");
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), false, true);

    assertEquals(1, culler.hiddenCount(), "跨世界的迟到结果必须作废：不得恢复，也不得再隐藏");
    assertEquals(0, player.showCalls.get(), "作废的结果不得下发任何可见性操作");
    assertEquals(hiddenBefore, stats.entitiesHidden.sum());
  }

  /** 回投：实体已失效 → 只清账本，不发 showEntity（服务端已自然回收）。 */
  @Test
  void asyncPublishDropsInvalidEntityFromLedger() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler =
        newAsyncCuller(stats, new OcclusionStores(), new OcclusionStats(), 1, 8);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(34_001, new WorldStub());

    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), true, true);
    assertEquals(1, culler.hiddenCount());

    entity.valid = false;
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), false, true);

    assertEquals(0, culler.hiddenCount(), "失效实体的隐藏记录必须清理");
    assertEquals(0, player.showCalls.get(), "已被服务端回收的实体不该收到 showEntity");
  }

  /** 回投：玩家已离线 → 不改变任何显示状态（玩家已看不到该实体，恢复无意义）。 */
  @Test
  void asyncPublishIsSkippedForOfflinePlayer() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler =
        newAsyncCuller(stats, new OcclusionStores(), new OcclusionStats(), 1, 8);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(35_001, new WorldStub());

    player.online = false;
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), true, true);

    assertEquals(0, culler.hiddenCount(), "离线玩家不得新增隐藏记录");
    assertEquals(0L, stats.entitiesHidden.sum());
  }

  /**
   * 回投：Folia 跨区域实体的迟到结果必须整条丢弃——读它的任何状态都会先打 ERROR 再抛异常。
   *
   * <p>归属判定在此注入为「只有 36_001 之外的实体属于本区域」，并要求该实体一旦被读状态就抛（见
   * {@link EntityStub#foreign}），因此实现里只要还有一次越界读取，本用例即失败。
   */
  @Test
  void asyncPublishSkipsForeignRegionEntityWithoutTouchingIt() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityStub foreign = new EntityStub(36_001, world);
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8, frustumOff(),
            new BandwidthConfig.EntityCulling.AsyncOcclusion(2.0D, 1, 0, 3, 1)),
        stats, entity -> entity != foreign.proxy(), playerId -> false,
        new OcclusionStores(), new OcclusionStats());

    // 先在「同区域」时把它藏起来（此时读状态合法）
    culler.evaluate(player.proxy(), foreign.proxy(), true);
    assertEquals(1, culler.hiddenCount());
    int readsBefore = foreign.stateReads();
    foreign.foreign = true;

    culler.publishAsync(player.proxy(), foreign.proxy(), WORLD_NAME,
        asyncResult(foreign.id(), player), true, true);

    assertEquals(readsBefore, foreign.stateReads(),
        "跨区域实体的状态读取会在 Folia 上刷 ERROR，回投侧必须完全跳过它");
    assertEquals(1, culler.hiddenCount(), "跨区域实体本轮既不清理也不报错");
  }

  /** 回投：停用已开始 → 迟到的隐藏结果必须被拒（否则会把刚刚恢复的实体重新藏回）。 */
  @Test
  void asyncPublishIsRejectedAfterStopBegins() throws Exception {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler =
        newAsyncCuller(stats, new OcclusionStores(), new OcclusionStats(), 1, 8);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(37_001, new WorldStub());

    setStopping(culler);
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), true, true);

    assertEquals(0, culler.hiddenCount(), "停用开始后不得再隐藏实体");
    assertEquals(0L, stats.entitiesHidden.sum());
  }

  /**
   * 防抖（{@code occlusion-hysteresis-cycles}）：同一实体的判定需连续 N 个周期一致才允许切换显示状态。
   *
   * <p>这条判据压制「刚好被挡 / 刚好可见」的边界抖动；延迟有硬上界（N × 复检周期），且强制可见距离内的
   * 恢复完全不走本路径，故安全下限不受影响。
   */
  @Test
  void asyncHysteresisRequiresConsecutiveAgreement() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newAsyncCuller(stats, new OcclusionStores(), new OcclusionStats(), 2, 8);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(38_001, new WorldStub());

    // 第 1 次「遮挡」：连续次数 1 < 2 → 维持现状（仍可见）
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), true, true);
    assertEquals(0, culler.hiddenCount(), "防抖未达次数前不得切换（避免边界抖动导致闪烁）");

    // 第 2 次「遮挡」：连续次数 2 → 允许切换
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), true, true);
    assertEquals(1, culler.hiddenCount(), "连续两次一致后必须隐藏");

    // 第 1 次「通畅」：连续次数重新计为 1 → 仍保持隐藏
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), false, true);
    assertEquals(1, culler.hiddenCount(), "恢复同样要连续一致才生效");

    // 第 2 次「通畅」→ 恢复
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), false, true);
    assertEquals(0, culler.hiddenCount(), "连续两次通畅后必须恢复");
    assertEquals(1, player.showCalls.get());
  }

  /**
   * 「视锥优先」不变：锥外 + 超距的实体由<b>纯数学</b>视锥判定隐藏，不占用遮挡判定引擎
   * （拿不到位图也照样剔除）。这是「视锥分支不退化」的守门用例。
   */
  @Test
  void asyncPathKeepsFrustumCullingSynchronous() {
    ThrottleStats stats = new ThrottleStats();
    OcclusionStats counters = new OcclusionStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 2.0D),
            new BandwidthConfig.EntityCulling.AsyncOcclusion(2.0D, 1, 0, 3, 1)),
        stats, entity -> true, playerId -> false, new OcclusionStores(), counters);
    try {
      culler.startEngine();
      // 玩家朝 +Z；实体在其斜后方且距约 141 格（远超距离门 2 格）→ 应被视锥剔除
      EntityStub behind = new EntityStub(39_001, world, 100.0D, 65.0D, -100.0D);
      culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), behind.proxy()));

      assertEquals(1L, stats.frustumHidden.sum(), "锥外 + 超距的实体必须被视锥剔除");
      assertEquals(1, culler.hiddenCount());
      assertEquals(0L, counters.submitted.sum(),
          "视锥剔除不提交射线判定（它本来就拿不到位图也能判定）");
    } finally {
      culler.closeEngine();
    }
  }

  /**
   * 假实体回归：<b>入场首评在追踪事件内隐藏实体时必须取消该事件</b>。
   *
   * <p>真机表现：带宽优化开启后，客户端能看到一个服务端并不存在的实体（例如蜘蛛），不能交互、
   * 不会移动，重登或换世界后才消失。根因是包序——Paper 的 {@code ChunkMap.TrackedEntity#updatePlayer}
   * 先把玩家加入 {@code seenBy}、再触发 {@link PlayerTrackEntityEvent}，<b>事件通过之后</b>才
   * {@code addPairing}（发 spawn 包）；而本模块的入场首评会在事件内同步隐藏实体（视锥剔除是纯数学
   * 分支，不等异步池），{@code hideEntity} 会立刻把玩家移出 {@code seenBy} 并发 destroy。
   * 若事件照常通过，客户端就收到「先 destroy、后 spawn」，留下一个服务端不再追踪的实体：
   * 后续既没有移动包，实体被移除时也没有 destroy，只能靠重登/换世界清除。
   */
  @Test
  void hideInsideTrackEventCancelsTheEventSoNoGhostSpawnIsSent() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 2.0D)),
        stats, entity -> true, playerId -> false);

    // 玩家朝 +Z；实体在其斜后方且距约 141 格（远超距离门 2 格）→ 视锥剔除在事件内同步隐藏它
    EntityStub behind = new EntityStub(39_101, world, 100.0D, 65.0D, -100.0D);
    PlayerTrackEntityEvent event = new PlayerTrackEntityEvent(player.proxy(), behind.proxy());
    culler.onTrack(event);

    assertEquals(1, culler.hiddenCount(), "锥外 + 超距的实体仍必须被隐藏");
    assertTrue(event.isCancelled(),
        "事件内隐藏了实体就必须取消事件：Paper 会在此之后补发 spawn，不取消就会留下假实体");
  }

  /** 没有发生隐藏时不得取消追踪事件（否则实体会被误判为「不展示」，玩家看不到本该可见的实体）。 */
  @Test
  void visibleEntityKeepsTheTrackEventUncancelled() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 2.0D)),
        stats, entity -> true, playerId -> false);

    // 强制可见距离（2 格）内：任何通道都不得隐藏，事件必须原样通过
    EntityStub near = new EntityStub(39_102, world, 1.2D, 65.0D, 1.2D);
    PlayerTrackEntityEvent event = new PlayerTrackEntityEvent(player.proxy(), near.proxy());
    culler.onTrack(event);

    assertEquals(0, culler.hiddenCount(), "强制可见距离内的实体绝不能被隐藏");
    assertFalse(event.isCancelled(), "没有隐藏实体时不得取消追踪事件");
  }

  // ------------------------------------------------- 视锥剔除（entity-culling.frustum）

  /**
   * 视锥剔除：位于视野锥之外、且在距离门之外的实体被隐藏；玩家转头后，复检以<b>纯数学</b>复判把它恢复
   * （不提交射线判定）。这正是「转头后 ≤ 1 个复检周期补发」的实现，也是该子项不产生「转头就永久消失」的关键。
   */
  @Test
  void entityBehindThePlayerIsHiddenAndRestoredAfterTurning() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 2.0D)),
        stats, entity -> true, playerId -> false);

    // 玩家朝 +Z（yaw=0）看向前方；实体在其<b>斜后方</b>且距离约 141 格（远超距离门 2 格）
    EntityStub behind = new EntityStub(9101, world, 100.0D, 65.0D, -100.0D);
    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), behind.proxy()));

    assertEquals(1L, stats.frustumHidden.sum(), "锥外 + 超距的实体必须被视锥剔除隐藏");
    assertEquals(1, culler.hiddenCount());
    assertEquals(0L, stats.entitiesShown.sum());

    // 仍背对着它：复检不得恢复（否则会在转头前反复显隐）
    culler.recheck(player.proxy());
    assertEquals(1, culler.hiddenCount(), "仍在锥外时复检不得恢复");
    assertEquals(0L, stats.frustumShown.sum());

    // 转头面向它：下一次复检按纯数学复判恢复（射线通道判为不遮挡，故实体保持可见）
    player.faceYaw(-135.0F);
    culler.recheck(player.proxy());

    assertEquals(0, culler.hiddenCount(), "回到视野锥内必须恢复显示（转头后 ≤ 1 个复检周期）");
    assertEquals(1L, stats.frustumShown.sum(), "视锥恢复必须计入「视锥剔除·恢复」口径");
    assertEquals(1L, stats.entitiesShown.sum());
  }

  /** 视野锥内的实体不做视锥剔除（即便距离很远）；这是「玩家看得见的实体绝不隐藏」的红线。 */
  @Test
  void entityInsideFrustumIsNeverHiddenByFrustumCulling() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 2.0D)),
        stats, entity -> true, playerId -> false);

    // 玩家朝 +Z；实体在正前偏 45°（在 110° FOV 的水平视野内）、距离约 141 格
    EntityStub front = new EntityStub(9102, world, 100.0D, 65.0D, 100.0D);
    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), front.proxy()));

    assertEquals(0, culler.hiddenCount(), "视野锥内的实体绝不能被视锥剔除");
    assertEquals(0L, stats.frustumHidden.sum());
  }

  /** 视锥距离门：锥外但未超过距离门的实体不剔除（避免近处实体在转头瞬间「消失再出现」）。 */
  @Test
  void entityOutsideFrustumWithinDistanceGateIsKeptVisible() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    // 距离门 200 格：实体在斜后方但只有约 141 格 → 未超过距离门，不得剔除
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 200.0D)),
        stats, entity -> true, playerId -> false);

    EntityStub behind = new EntityStub(9103, world, 100.0D, 65.0D, -100.0D);
    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), behind.proxy()));

    assertEquals(0, culler.hiddenCount(), "未超过距离门时不得做视锥剔除");
    assertEquals(0L, stats.frustumHidden.sum());
  }

  /**
   * 不振荡红线：因<b>射线遮挡</b>隐藏的远距离实体，即便玩家转头把它转出视野锥，复检也不得恢复它
   * （它不是视锥隐藏的条目）。否则「锥内恢复 → 轮转再隐藏」会每周期反复显隐。
   */
  @Test
  void occlusionHiddenEntityIsNotRestoredByTheFrustumChannel() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 2.0D)),
        stats, entity -> true, playerId -> false);

    // 视野锥内 + 回投「完全遮挡」→ 由射线通道隐藏（账本标记 frustumCulled=false）
    EntityStub front = new EntityStub(9104, world, 100.0D, 65.0D, 100.0D);
    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), front.proxy()));
    culler.publishAsync(player.proxy(), front.proxy(), WORLD_NAME,
        asyncResult(front.id(), player), true, true);
    assertEquals(1, culler.hiddenCount());
    assertEquals(0L, stats.frustumHidden.sum(), "视野锥内隐藏只能来自射线通道，不得计入视锥口径");

    // 转头把它转出视野锥：它现在是「锥外」，但并非视锥隐藏的条目 → 复检不得恢复
    player.faceYaw(180.0F);
    culler.recheck(player.proxy());

    assertEquals(1, culler.hiddenCount(),
        "射线隐藏的实体不得被视锥通道恢复（否则会与轮转判定反复显隐）");
    assertEquals(0L, stats.frustumShown.sum());
  }

  /**
   * 大型实体的视锥角点回归：中心已在锥外、但包围盒有一角仍在锥内时必须判为<b>可见</b>。
   *
   * <p>只看中心会让末影龙 / 巨人这类实体在「中心出锥、身体仍占屏幕边缘」时被误藏，表现为平移视角时
   * 「闪现」。此处把玩家朝 +Z（yaw 0），实体中心偏航约 80°（超出水平半角约 73.3° → 锥外），
   * 而靠近视线一侧的角偏航约 64.5°（锥内）。
   */
  @Test
  void largeEntityWhoseCenterIsOutsideButCornerIsInsideIsNotCulled() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 2.0D)),
        stats, entity -> true, playerId -> false);

    // 中心 (99, 65, 17.9)：偏航约 80°（锥外）；包围盒 40×40，中心与 location 一致
    EntityStub large = new EntityStub(9201, world, 99.0D, 65.0D, 17.9D);
    large.box(79.0D, 64.0D, -2.1D, 119.0D, 66.0D, 37.9D);
    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), large.proxy()));

    assertEquals(0, culler.hiddenCount(),
        "中心在锥外但包围盒角在锥内时不得剔除（否则大型实体在屏幕边缘会「闪现」）");
    assertEquals(0L, stats.frustumHidden.sum());
  }

  /** 对照：大型实体完全在玩家背后（中心与四角全在锥外）时，仍必须被视锥剔除。 */
  @Test
  void largeEntityFullyOutsideTheFrustumIsStillCulled() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 2.0D)),
        stats, entity -> true, playerId -> false);

    EntityStub large = new EntityStub(9202, world, 100.0D, 65.0D, -100.0D);
    large.box(80.0D, 64.0D, -120.0D, 120.0D, 66.0D, -80.0D);
    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), large.proxy()));

    assertEquals(1L, stats.frustumHidden.sum(), "完全在视野之外的实体仍必须被剔除");
    assertEquals(1, culler.hiddenCount());
  }

  /**
   * 视锥计数的标记升级回归：账本条目由「射线隐藏」升级为「视锥隐藏」时必须补计一次
   * {@code frustumHidden}，否则恢复侧（通道①）会计 {@code frustumShown} 而隐藏侧从未计过，
   * {@code /mxnet status} 会出现「视锥剔除 恢复 > 隐藏」的自相矛盾。
   */
  @Test
  void frustumMarkerUpgradeIsCountedSoHiddenAndShownStayConsistent() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 2.0D)),
        stats, entity -> true, playerId -> false);

    // ① 先由射线遮挡通道隐藏（账本标记 frustumCulled=false）
    EntityStub behind = new EntityStub(9301, world, 100.0D, 65.0D, -100.0D);
    culler.evaluate(player.proxy(), behind.proxy(), true);
    assertEquals(1L, stats.entitiesHidden.sum());
    assertEquals(0L, stats.frustumHidden.sum(), "射线隐藏不得计入视锥口径");

    // ② 重新追踪：该实体此刻「锥外 + 超距」→ 标记升级为视锥隐藏，必须补计一次
    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), behind.proxy()));
    assertEquals(1, culler.hiddenCount(), "标记升级不得重复登记（仍是同一条账本）");
    assertEquals(1L, stats.entitiesHidden.sum(), "标记升级不是「新隐藏」，不得再计一次总隐藏数");
    assertEquals(1L, stats.frustumHidden.sum(), "标记由射线升级为视锥时必须补计视锥隐藏");

    // ③ 转头朝它 → 通道①按视锥条目恢复
    player.faceYaw(-135.0F);
    culler.recheck(player.proxy());

    assertEquals(0, culler.hiddenCount(), "回到视野锥内必须恢复");
    assertEquals(1L, stats.frustumShown.sum());
    assertEquals(stats.frustumHidden.sum(), stats.frustumShown.sum(),
        "视锥「隐藏 / 恢复」两侧口径必须自洽（恢复不得多于隐藏）");
  }

  /**
   * B4 回归：多工作线程下同一实体的判定可能「后完成但更旧」。更旧的结论必须整条丢弃——否则它会把新结论
   * 刚写好的状态覆盖回去（刚因「看得见」恢复的实体又被打回隐藏，违反「实体绝不能被误隐藏」）。
   * 提交序单调递增：只有不小于已应用序号的结论才允许生效，更新的结论照常应用。
   */
  @Test
  void staleAsyncResultWithOlderSubmitSeqIsDiscarded() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler =
        newAsyncCuller(stats, new OcclusionStores(), new OcclusionStats(), 1, 8);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(37_001, new WorldStub());

    // 新结论先回投（序号 2）：完全遮挡 → 隐藏
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), true, true, 2L);
    assertEquals(1, culler.hiddenCount(), "新结论必须生效");

    // 旧结论后回投（序号 1，判为通畅）：必须丢弃，不得把刚隐藏的实体显示出来
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), false, true, 1L);
    assertEquals(1, culler.hiddenCount(), "更旧的结论不得覆盖新结论");
    assertEquals(0, player.showCalls.get(), "被丢弃的旧结论不得下发任何可见性操作");

    // 更新的结论（序号 3）仍必须正常应用（闸门只丢「更旧」，不拦「更新」）
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), false, true, 3L);
    assertEquals(0, culler.hiddenCount(), "更新的结论必须照常应用");
    assertEquals(1, player.showCalls.get());
  }

  /**
   * B7 回归：远距离的「射线隐藏」条目在复检中被改判为「视锥隐藏」时，除了补计 {@code frustumHidden}，
   * 还必须补计 {@code recheckHidden}（这同样属于「复检发现新遮挡」），否则该口径系统性偏低。
   */
  @Test
  void frustumMarkerUpgradeIsCountedAsRecheckHidden() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 2.0D)),
        stats, entity -> true, playerId -> false);
    EntityStub entity = new EntityStub(9401, world, 100.0D, 65.0D, -100.0D);

    // ① 入场首评（非复检）由射线通道隐藏：不计复检、不计视锥
    culler.evaluate(player.proxy(), entity.proxy(), true, false, false);
    assertEquals(1L, stats.entitiesHidden.sum());
    assertEquals(0L, stats.recheckHidden.sum());
    assertEquals(0L, stats.frustumHidden.sum());

    // ② 复检改判为「锥外 + 超距」→ 标记升级：视锥口径与复检致隐藏各补一笔
    culler.evaluate(player.proxy(), entity.proxy(), true, true, true);
    assertEquals(1L, stats.frustumHidden.sum(), "标记由射线升级为视锥时必须补计视锥隐藏");
    assertEquals(1L, stats.recheckHidden.sum(), "标记升级属于复检发现的新遮挡，必须计入复检致隐藏");
    assertEquals(1, culler.hiddenCount(), "标记升级不是新隐藏：账本仍只有一条");
    assertEquals(1L, stats.entitiesHidden.sum());
  }

  // ------------------------------------------------- M1：失效条目剪枝（跨区域安全）与 M2：通道② 近距跳过

  /**
   * M1 主回归：通道①对「已失效」的条目<b>不必等归属</b>就能摘除，而「存活」的条目一律保留。
   *
   * <p>旧顺序（先 {@code owns} 后 {@code isValid}）下，实体所在区块卸载后 {@code owns} 恒为 false，
   * 这些条目永远走不到有效性分支，于是 {@code hidden} 与 {@code rotations} 只增不减——这正是本轮修的缺陷。
   * 跨区域判定为「存活」的条目<b>必须保留</b>（归属会随玩家移动变回 true，删了就永久隐藏到重登）。
   */
  @Test
  void firstPassPrunesStaleEntriesEvenWhenTheyAreForeign() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityStub dead = new EntityStub(50_001, world);
    EntityStub aliveForeign = new EntityStub(50_002, world);
    EntityStub alive = new EntityStub(50_003, world);
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8, frustumOff()), stats,
        entity -> !((entity == dead.proxy() && dead.foreign)
            || (entity == aliveForeign.proxy() && aliveForeign.foreign)),
        playerId -> false);

    culler.evaluate(player.proxy(), dead.proxy(), true);
    culler.evaluate(player.proxy(), aliveForeign.proxy(), true);
    culler.evaluate(player.proxy(), alive.proxy(), true);
    assertEquals(3, culler.hiddenCount());

    // 区块卸载（实体被服务端移除）+ 已不在本区域：旧顺序永远摘不掉的那一类
    dead.valid = false;
    dead.foreign = true;
    aliveForeign.foreign = true;
    int deadReadsBefore = dead.stateReads();
    int aliveForeignReadsBefore = aliveForeign.stateReads();

    culler.recheck(player.proxy());

    assertEquals(2, culler.hiddenCount(),
        "已失效的跨区域条目必须被摘除，存活的两条必须保留：" + culler.hiddenCount());
    assertEquals(1L, stats.recheckFirstPassStale.sum(), "摘除失效必须计数（M1 的验收主口径）");
    assertEquals(3L, stats.recheckFirstPassScanned.sum(), "三条都扫描到");
    assertEquals(2L, stats.recheckFirstPassScanned.sum() - stats.recheckFirstPassStale.sum(),
        "「扫描 = 保留 + 摘除失效」必须成立");
    assertEquals(deadReadsBefore, dead.stateReads(),
        "跨区域条目除了有效性之外不得被读取：其余读取在 Folia 上会先打 ERROR 再抛");
    assertEquals(aliveForeignReadsBefore, aliveForeign.stateReads(), "存活的跨区域条目同样不得被碰");
    assertTrue(dead.validityReads() > 0,
        "跨区域的「失效」只能靠有效性判定得出：CraftEntity#isValid 是纯字段读，跨区域也安全");
  }

  /**
   * M1：通道②从轮转队列里摘除已失效条目，且<b>不读实体</b>（按实例摘、用条目自带的 id 清状态）。
   *
   * <p>死条目留在轮转里不只是浪费一次 {@code owns}：它还会占满每周期配额，把真实实体的再评估周期
   * 从 1 拍拖到 2 拍以上（「该显示却仍隐藏」的时间上限被悄悄抬高）。
   */
  @Test
  void batchPrunesStaleRotationEntriesWithoutReadingTheEntity() throws Exception {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    EntityStub dead = new EntityStub(51_001, new WorldStub());
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8, frustumOff()), stats,
        entity -> !(entity == dead.proxy() && dead.foreign), playerId -> false);

    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), dead.proxy()));
    assertEquals(1, rotationSize(culler, player.id()));

    dead.valid = false;
    dead.foreign = true;
    int readsBefore = dead.stateReads();

    culler.recheck(player.proxy());

    assertEquals(0, rotationSize(culler, player.id()), "失效条目必须从轮转队列摘除");
    assertEquals(1L, stats.recheckBatchStale.sum());
    assertEquals(readsBefore, dead.stateReads(),
        "摘除必须按实例进行（不读 getEntityId 等任何状态）");
  }

  /**
   * M1：entityId 被复用时，摘除旧实例<b>不得</b>连带删掉新实例的账本条目。
   *
   * <p>账本按 id 存、摘除按<b>引用</b>比：轮转队列里躺着旧实例（已失效），账本里是同 id 的新实例。
   * 若按 id 盲删，新实例会失去「应恢复」的记录 → 永久隐藏到重登。
   */
  @Test
  void prunedStaleEntryNeverRemovesTheNewInstanceSharingItsId() throws Exception {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityStub oldInstance = new EntityStub(52_001, world);
    EntityCuller culler = newCuller(stats);

    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), oldInstance.proxy()));
    assertEquals(1, rotationSize(culler, player.id()), "前置：旧实例在轮转队列里");

    // id 复用：新实例占用同一个 id 并被隐藏（账本键是 id，旧记录被新实例顶替）
    EntityStub newInstance = new EntityStub(52_001, world);
    culler.evaluate(player.proxy(), newInstance.proxy(), true);
    assertEquals(1, culler.hiddenCount(), "前置：账本里是复用该 id 的新实例");

    oldInstance.valid = false;
    culler.recheck(player.proxy());

    assertEquals(1L, stats.recheckBatchStale.sum(), "轮转里的旧实例必须被摘除");
    assertEquals(0, rotationSize(culler, player.id()), "旧实例必须离开轮转队列");
    assertEquals(1, culler.hiddenCount(),
        "新实例的账本条目绝不能被旧实例的摘除连带删掉（否则它永久保持隐藏）");
  }

  /**
   * M1：摘除队首之后游标必须回退，否则下一批会跳过实体——该实体在若干周期内不再被复检
   * （对已隐藏者就是「该恢复却一直隐藏」）。
   */
  @Test
  void prunedRotationEntryKeepsTheCursorFromSkippingTheNextEntity() {
    EntityCuller.TrackedRotation rotation = new EntityCuller.TrackedRotation();
    EntityStub first = new EntityStub(53_001, new WorldStub());
    EntityStub second = new EntityStub(53_002, new WorldStub());
    EntityStub third = new EntityStub(53_003, new WorldStub());
    rotation.add(first.proxy());
    rotation.add(second.proxy());
    rotation.add(third.proxy());

    assertEquals(Set.of(53_001, 53_002), idsOf(rotation.nextBatch(2)), "前置：第一批按位置推进");
    assertEquals(53_001, rotation.remove(first.proxy()),
        "按实例摘除必须返回加入时捕获的 id（供清辅助状态，无需读实体）");
    assertEquals(Set.of(53_003), idsOf(rotation.nextBatch(1)),
        "摘除位于游标之前时必须回退游标：否则会跳过一环，该实体本轮不再复检");
  }

  /**
   * M1：失效但<b>归属仍为真</b>的条目行为不变——摘账本、不 {@code showEntity}、计入通道①失效。
   *
   * <p>这条钉死「优化只改了判断题的<b>顺序</b>，没有改结论」：在归属可用时旧路径本来就摘得掉。
   */
  @Test
  void staleEntriesArePrunedOnTheOwningThreadToo() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    EntityStub dead = new EntityStub(54_001, new WorldStub());

    culler.evaluate(player.proxy(), dead.proxy(), true);
    assertEquals(1, culler.hiddenCount());

    dead.valid = false;
    culler.recheck(player.proxy());

    assertEquals(0, culler.hiddenCount(), "本区域的失效条目同样必须摘除（旧路径不变）");
    assertEquals(0, player.showCalls.get(), "已被服务端回收的实体不需要（也不该）showEntity");
    assertEquals(1L, stats.recheckFirstPassStale.sum());
  }

  /**
   * 「走远 → 区块卸载 → 回来」的零容忍回归：卸载后账本不得留下死条目，实体重新加载后不得继承隐藏状态。
   *
   * <p>安全依据（Folia 26.2 字节码）：实体离开可访问集合时 {@code valid} 被置 false，
   * 同一方法里 {@code CraftPlayer#onEntityRemove} 会清掉该实体的玩家侧隐藏项——所以摘除死条目既不会
   * 漏恢复，也不会让「回来」的实体继续不可见。
   */
  @Test
  void chunkUnloadPrunesTheEntryAndTheReturningEntityIsNotLeftHidden() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityStub oldInstance = new EntityStub(55_001, world);

    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), oldInstance.proxy()));
    culler.publishAsync(player.proxy(), oldInstance.proxy(), WORLD_NAME,
        asyncResult(oldInstance.id(), player), true, true);
    assertEquals(1, culler.hiddenCount(), "前置：曾因遮挡被隐藏");

    // 区块卸载（服务端移除实体并释放玩家侧隐藏状态）
    oldInstance.valid = false;
    culler.recheck(player.proxy());
    assertEquals(0, culler.hiddenCount(), "卸载后账本不得留下死条目");
    assertEquals(0, player.showCalls.get(), "服务端已释放隐藏状态，无需也无法再 showEntity");

    // 回来：同一个 entityId 的新实例重新被追踪 → 不得沿用任何旧隐藏记录
    EntityStub reloaded = new EntityStub(55_001, world);
    PlayerTrackEntityEvent event = new PlayerTrackEntityEvent(player.proxy(), reloaded.proxy());
    culler.onTrack(event);

    assertFalse(event.isCancelled(),
        "旧账本已被摘除：重新加载的实体必须正常展示（该显示却仍隐藏是零容忍）");
    assertEquals(0, culler.hiddenCount(), "新实例不得继承任何隐藏状态");
  }

  /**
   * 换维度（同一实例换 world）的条目<b>必须保留</b>：Paper 在 {@code onTrackingEnd} 里对
   * {@code removalReason == CHANGED_DIMENSION} 刻意<b>不</b>清玩家侧隐藏项，实体对象会在新世界继续活着。
   *
   * <p>反向风险：若把它当普通「已卸载」摘掉，玩家之后进入那个世界就再也找不到恢复依据
   * （实体一旦被隐藏就永久不可见，直到重登）——这与「该显示却仍隐藏」零容忍直接冲突。
   */
  @Test
  void dimensionChangeKeepsTheEntrySoItCanBeRestoredInTheNewWorld() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityStub entity = new EntityStub(59_001, world);

    culler.evaluate(player.proxy(), entity.proxy(), true);
    assertEquals(1, culler.hiddenCount(), "前置：实体已被隐藏");

    // 离开旧世界（valid=false）+ 同一实例换到另一个世界（世界名不同，与服务端一致）
    WorldStub nether = new WorldStub();
    nether.rename("world_nether");
    entity.valid = false;
    entity.changeWorld(nether);
    culler.recheck(player.proxy());

    assertEquals(1, culler.hiddenCount(),
        "换维度的条目必须保留：Paper 不清它的玩家侧隐藏项，实体还会在新世界活着");
    assertEquals(0L, stats.recheckFirstPassStale.sum(), "换维度的条目不得计入「摘除失效」");

    // 回到玩家所在世界（名字相同即视为同一世界）并重新有效：条目必须重新驱动恢复
    entity.changeWorld(world);
    entity.valid = true;
    player.setPosition(100.0D, 65.0D, 100.0D);
    culler.recheck(player.proxy());

    assertEquals(0, culler.hiddenCount(), "回到近距必须恢复：保留条目正是为了这一刻");
    assertEquals(1, player.showCalls.get());
  }

  /**
   * 末影龙部件（{@link ComplexEntityPart}）的特殊处理：它的 {@code isValid} 在 Folia 上会走
   * {@code CraftComplexPart#getHandle} → {@code TickThread} 校验，因此<b>只能</b>在归属通过后判有效性。
   *
   * <p>反过来（把它当成普通实体提前判有效）就会跨区域抛异常并刷 ERROR；而把它当成「失效」去摘账本则
   * 会造成永久隐藏。这条用例把两个方向都钉死。
   */
  @Test
  void complexEntityPartValidityIsOnlyProbedAfterOwnership() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    EntityStub part = EntityStub.complexPart(56_001, new WorldStub());
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8, frustumOff()), stats,
        entity -> !(entity == part.proxy() && part.foreign), playerId -> false);

    culler.evaluate(player.proxy(), part.proxy(), true);
    assertEquals(1, culler.hiddenCount());
    part.foreign = true;

    assertDoesNotThrow(() -> culler.recheck(player.proxy()),
        "复杂部件的有效性不能跨区域判：复检必须退回「先问归属」的旧顺序，不得抛异常");
    assertEquals(1, culler.hiddenCount(),
        "判不出有效性的条目必须保留（绝不能当成失效去摘——那会永久隐藏）");

    // 归属恢复后：失效的部件必须被正常摘除
    part.foreign = false;
    part.valid = false;
    culler.recheck(player.proxy());
    assertEquals(0, culler.hiddenCount());
    assertEquals(1L, stats.recheckFirstPassStale.sum());
  }

  /**
   * M2 A（近距跳过）等价性：同一夹具下，「近距跳过」与「不跳过」两条路径的可见性结论必须逐位相等，
   * 且复检提交数的差值恰好等于跳过数。
   *
   * <p>对照实现用 {@code force-visible-distance = 0} 得到（此时没有任何实体算「近」，通道② 会照旧提交它们），
   * 其余配置与夹具完全相同——这正是「只差这一处改动」的 A/B。
   */
  @Test
  void nearSkipInBatchChannelChangesOnlyTheSubmitCount() {
    // A：生产语义（强制可见距离 2 格）
    ThrottleStats statsA = new ThrottleStats();
    EntityCuller cullerA = newCuller(statsA);
    PlayerStub playerA = new PlayerStub();
    WorldStub worldA = new WorldStub();
    trackNearAndFar(cullerA, playerA, worldA);
    cullerA.recheck(playerA.proxy());

    // B：同一夹具，但强制可见距离为 0 ⇒ 没有任何实体算「近」，通道② 照旧全部提交
    ThrottleStats statsB = new ThrottleStats();
    EntityCuller cullerB = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 0.0D, 10, 8, frustumOff()), statsB);
    PlayerStub playerB = new PlayerStub();
    WorldStub worldB = new WorldStub();
    trackNearAndFar(cullerB, playerB, worldB);
    cullerB.recheck(playerB.proxy());

    assertEquals(statsA.recheckHidden.sum(), statsB.recheckHidden.sum(), "复检致隐藏必须逐位相等");
    assertEquals(statsA.recheckShown.sum(), statsB.recheckShown.sum(), "复检致恢复必须逐位相等");
    assertEquals(statsA.frustumHidden.sum(), statsB.frustumHidden.sum(), "视锥隐藏必须逐位相等");
    assertEquals(statsA.frustumShown.sum(), statsB.frustumShown.sum(), "视锥恢复必须逐位相等");
    assertEquals(0L, statsA.entitiesHidden.sum(), "夹具里没有可隐藏的实体");
    assertEquals(0L, statsB.entitiesHidden.sum());
    assertEquals(0, playerA.showCalls.get(), "近距跳过不产生任何可见性动作");
    assertEquals(0, playerB.showCalls.get());

    assertEquals(3L, statsA.recheckSkippedNear.sum(), "三个近距实体必须被跳过");
    assertEquals(0L, statsB.recheckSkippedNear.sum(), "对照版不跳过任何实体");
    assertEquals(statsB.recheckSubmitted.sum() - statsA.recheckSubmitted.sum(),
        statsA.recheckSkippedNear.sum(),
        "提交数的差值必须恰好等于跳过数（跳过发生在计数之前）");
  }

  /**
   * M2 A 的顺序不变式：通道① 先跑、通道② 后跑 ——近距已隐藏实体只被恢复<b>一次</b>，
   * 通道② 随后整段跳过（不得再提交一次判定、也不得重复 showEntity）。
   */
  @Test
  void nearHiddenEntityIsRestoredOnceByFirstPassAndSkippedBySecondPass() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityStub entity = new EntityStub(57_001, world);

    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), entity.proxy()));
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), true, true);
    assertEquals(1, culler.hiddenCount(), "前置：远距离实体已被隐藏");

    player.setPosition(100.0D, 65.0D, 100.0D); // 走到实体身上 → 强制可见距离内
    culler.recheck(player.proxy());

    assertEquals(0, culler.hiddenCount(), "强制可见距离内的隐藏实体必须恢复（安全策略）");
    assertEquals(1, player.showCalls.get(), "只能恢复一次：通道② 不得重复下发 showEntity");
    assertEquals(1L, stats.recheckShown.sum());
    assertEquals(1L, stats.recheckSkippedNear.sum(), "通道② 必须对近距实体整段跳过");
  }

  /**
   * M2 B（玩家侧快照上提）：同一拍内玩家坐标与朝向只读一次，不随实体数增长。
   *
   * <p>旧实现是每实体 6 次玩家 getter（{@code View} 里 4 次 + 每次视锥判定 2 次）。这里用「视锥开 + 两个
   * 远距离（锥外）实体」的夹具，让每次评估都必须读坐标与朝向，从而暴露上提是否真的发生。
   */
  @Test
  void playerReadsAreHoistedOutOfThePerEntityLoop() {
    ThrottleStats stats = new ThrottleStats();
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityCuller culler = new EntityCuller(new PluginStub().proxy(),
        new BandwidthConfig.EntityCulling(true, true, 2.0D, 10, 8,
            new BandwidthConfig.EntityCulling.Frustum(true, 110.0D, 2.0D)),
        stats, entity -> true, playerId -> false);

    for (int i = 0; i < 2; i++) {
      EntityStub behind = new EntityStub(58_000 + i, world, 100.0D, 65.0D, -100.0D);
      culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), behind.proxy()));
    }
    assertEquals(2L, stats.frustumHidden.sum(), "前置：两个实体都被视锥剔除");

    player.resetReadCounters();
    culler.recheck(player.proxy());
    int positionReadsTwoEntities = player.positionReads();
    int orientationReadsTwoEntities = player.orientationReads();

    // 实体数翻倍：读取次数必须完全不变（旧实现是每实体 6 次玩家 getter）
    for (int i = 2; i < 4; i++) {
      EntityStub behind = new EntityStub(58_000 + i, world, 100.0D, 65.0D, -100.0D);
      culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), behind.proxy()));
    }
    player.resetReadCounters();
    culler.recheck(player.proxy());

    assertEquals(3, positionReadsTwoEntities,
        "每拍只读一次 x/y/z（上提为快照）；实际每拍 " + positionReadsTwoEntities + " 次");
    assertEquals(2, orientationReadsTwoEntities,
        "每拍只读一次 yaw 与一次 pitch（视线快照整拍复用）；实际每拍 "
            + orientationReadsTwoEntities + " 次");
    assertEquals(positionReadsTwoEntities, player.positionReads(),
        "实体数翻倍后玩家坐标读取次数不得变化（证明已在循环外上提）");
    assertEquals(orientationReadsTwoEntities, player.orientationReads(),
        "实体数翻倍后朝向读取次数不得变化");
  }

  /** A/B 夹具：三个近距实体（≤2 格）+ 两个远距实体，全部经真实 onTrack 登记进轮转队列。 */
  private static void trackNearAndFar(EntityCuller culler, PlayerStub player, WorldStub world) {
    int[] ids = {60_001, 60_002, 60_003, 60_004, 60_005};
    double[][] positions = {
        {1.0D, 65.0D, 1.0D}, {1.2D, 65.0D, 0.5D}, {0.5D, 65.0D, 1.2D},
        {100.0D, 65.0D, 100.0D}, {120.0D, 65.0D, 120.0D},
    };
    for (int i = 0; i < ids.length; i++) {
      EntityStub stub = new EntityStub(ids[i], world,
          positions[i][0], positions[i][1], positions[i][2]);
      culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), stub.proxy()));
    }
  }

  @SuppressWarnings("unchecked")
  private static int rotationSize(EntityCuller culler, UUID playerId) throws Exception {
    Field field = EntityCuller.class.getDeclaredField("rotations");
    field.setAccessible(true);
    Map<UUID, EntityCuller.TrackedRotation> map =
        (Map<UUID, EntityCuller.TrackedRotation>) field.get(culler);
    EntityCuller.TrackedRotation rotation = map.get(playerId);
    return rotation == null ? 0 : rotation.size();
  }

  private static Set<Integer> idsOf(List<Entity> entities) {
    Set<Integer> ids = new HashSet<>();
    for (Entity entity : entities) {
      ids.add(entity.getEntityId());
    }
    return ids;
  }

  /** 走 {@code ceil(size / step)} 轮复检，使轮转队列覆盖全部追踪实体。 */
  private static void runRecheckCycles(EntityCuller culler, PlayerStub player, int step, int size) {
    int cycles = (size + step - 1) / step;
    for (int i = 0; i < cycles; i++) {
      culler.recheck(player.proxy());
    }
  }

  /** 接口方法的默认返回值（未显式打桩的方法一律走这里）。 */
  private static Object defaultValue(Class<?> type) {
    if (!type.isPrimitive()) {
      return null;
    }
    if (type == boolean.class) {
      return false;
    }
    if (type == char.class) {
      return (char) 0;
    }
    if (type == byte.class) {
      return (byte) 0;
    }
    if (type == short.class) {
      return (short) 0;
    }
    if (type == int.class) {
      return 0;
    }
    if (type == long.class) {
      return 0L;
    }
    if (type == float.class) {
      return 0F;
    }
    if (type == double.class) {
      return 0D;
    }
    return null;
  }

  private static boolean isObjectMethod(Method method) {
    String name = method.getName();
    return name.equals("hashCode") || name.equals("equals") || name.equals("toString");
  }

  /** 玩家替身：只打桩 EntityCuller 真正会读到的方法。 */
  private static final class PlayerStub implements InvocationHandler {

    private final UUID id = UUID.randomUUID();
    private final AtomicInteger showCalls = new AtomicInteger();
    private final Player proxy = (Player) Proxy.newProxyInstance(
        Player.class.getClassLoader(), new Class<?>[] {Player.class}, this);
    /** 位置与 {@link EntityStub} 的默认位置不同，但坐标本身不重要（只用于距离比较）。 */
    private final Location location = new Location(null, 0.5D, 65.0D, 0.5D);
    /** 世界替身：带宽侧世界黑名单判定会读 {@code getWorld().getName()}，默认名 "world"（不在任何黑名单）。 */
    private final WorldStub world = new WorldStub();
    private volatile boolean online = true;
    /** 坐标读取次数（getX/getY/getZ）：验证玩家侧快照每拍只读一次、不随实体数增长。 */
    private final AtomicInteger positionReads = new AtomicInteger();
    /** 朝向读取次数（getYaw/getPitch）：同上（视线快照整拍复用）。 */
    private final AtomicInteger orientationReads = new AtomicInteger();

    Player proxy() {
      return proxy;
    }

    UUID id() {
      return id;
    }

    /** 转头：视锥判定的方向来自 {@code Location#getDirection()}，改 yaw 即可模拟玩家转身。 */
    void faceYaw(float yaw) {
      location.setYaw(yaw);
    }

    /** 清零读计数（用于只统计某一拍的玩家读取次数）。 */
    void resetReadCounters() {
      positionReads.set(0);
      orientationReads.set(0);
    }

    int positionReads() {
      return positionReads.get();
    }

    int orientationReads() {
      return orientationReads.get();
    }

    /** 移动玩家位置（用于验证「跨区域条目在归属恢复后重新生效」）。 */
    void setPosition(double x, double y, double z) {
      location.setX(x);
      location.setY(y);
      location.setZ(z);
    }

    @Override
    public Object invoke(Object ignored, Method method, Object[] args) {
      if (isObjectMethod(method)) {
        return "hashCode".equals(method.getName()) ? System.identityHashCode(proxy)
            : ("equals".equals(method.getName()) ? proxy == args[0] : "PlayerStub");
      }
      return switch (method.getName()) {
        case "getUniqueId" -> id;
        case "isOnline" -> online;
        // EntityCuller 的直通判定只读 BypassRegistry 登录期快照，任何路径都不得查询 Bukkit 权限
        // （事件路径与周期复检均然）；一旦有人把 hasPermission 加回来，这里立刻失败。
        case "hasPermission" -> throw new UnsupportedOperationException(
            "EntityCuller 不得查询 Bukkit 权限，直通判定只读 BypassRegistry 登录期快照");
        case "getLocation", "getEyeLocation" -> location;
        case "getWorld" -> world.proxy();
        // 强制可见距离闸门改用零分配坐标 getter（不再 new Location）读取玩家位置
        case "getX" -> {
          positionReads.incrementAndGet();
          yield location.getX();
        }
        case "getY" -> {
          positionReads.incrementAndGet();
          yield location.getY();
        }
        case "getZ" -> {
          positionReads.incrementAndGet();
          yield location.getZ();
        }
        // 视锥判定改用「yaw/pitch + eyeHeight」手算方向（生产不再 new Location / Vector）。
        // eyeHeight 取 0：本替身的 getEyeLocation() 直接返回 location（Y 未额外加眼高），
        // 两者必须一致，否则「眼睛高度」会与改造前不同、让视锥用例的几何前提悄悄漂移。
        case "getYaw" -> {
          orientationReads.incrementAndGet();
          yield location.getYaw();
        }
        case "getPitch" -> {
          orientationReads.incrementAndGet();
          yield location.getPitch();
        }
        case "getEyeHeight" -> 0.0D;
        case "hideEntity" -> null;
        case "showEntity" -> {
          showCalls.incrementAndGet();
          yield null;
        }
        default -> defaultValue(method.getReturnType());
      };
    }
  }

  /** 实体替身：EntityCuller 会读 entityId / isValid / getWorld / getLocation / getBoundingBox。 */
  private static final class EntityStub implements InvocationHandler {

    private final int id;
    /** 可换：换维度是<b>同一个实体实例</b>换 level（Paper 不会清玩家侧隐藏项）。 */
    private WorldStub world;
    private final Entity proxy;
    private final Location location;
    private volatile BoundingBox box;
    private volatile boolean valid = true;
    /** 模拟「实体已离开本区域」：任何状态读取都像 Folia 那样抛异常（真机还会先打一条 ERROR）。 */
    private volatile boolean foreign;
    /**
     * 是否扮演 {@link ComplexEntityPart}（末影龙部件）：它的 {@code isValid} 在 Folia 上会经
     * {@code CraftComplexPart#getHandle} 走 {@code TickThread} 校验，因此跨区域读取同样会抛。
     */
    private final boolean complexPart;
    /** 被读取状态的次数（跨区域回归用：一次都不能被碰到）。 */
    private final AtomicInteger stateReads = new AtomicInteger();
    /**
     * 被读「有效性」的次数。
     *
     * <p><b>为什么与 {@link #stateReads} 分开</b>：Folia 26.2 的字节码（{@code CraftEntity#isValid}）
     * 表明它是两次纯字段读、不经 {@code getHandle}，因此跨区域调用是安全的——这正是 M1 把有效性判定
     * 提到归属判定之前的前提。替身必须如实建模这一条，否则测出来的只是替身的假设。
     */
    private final AtomicInteger validityReads = new AtomicInteger();

    EntityStub(int id, WorldStub world) {
      this(id, world, 100.0D, 65.0D, 100.0D, false);
    }

    EntityStub(int id, WorldStub world, double x, double y, double z) {
      this(id, world, x, y, z, false);
    }

    private EntityStub(int id, WorldStub world, double x, double y, double z, boolean complexPart) {
      this.id = id;
      this.world = world;
      this.complexPart = complexPart;
      this.location = new Location(null, x, y, z);
      this.box = new BoundingBox(x, y, z, x + 0.6D, y + 1.8D, z + 0.6D);
      Class<?>[] types = complexPart
          ? new Class<?>[] {Entity.class, ComplexEntityPart.class}
          : new Class<?>[] {Entity.class};
      this.proxy = (Entity) Proxy.newProxyInstance(Entity.class.getClassLoader(), types, this);
    }

    /** 末影龙部件替身：{@code isValid} 跨区域读取会抛（模拟 CraftComplexPart#getHandle 的线程校验）。 */
    static EntityStub complexPart(int id, WorldStub world) {
      return new EntityStub(id, world, 100.0D, 65.0D, 100.0D, true);
    }

    /** 模拟「同一个实体实例被换到另一个世界」（{@code Entity#setLevel}，实例不变）。 */
    void changeWorld(WorldStub next) {
      this.world = next;
    }

    /** 覆盖包围盒（大型实体的视锥角点回归用）：须让包围盒中心与 {@code location} 一致。 */
    void box(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
      this.box = new BoundingBox(minX, minY, minZ, maxX, maxY, maxZ);
    }

    Entity proxy() {
      return proxy;
    }

    int id() {
      return id;
    }

    int stateReads() {
      return stateReads.get();
    }

    /** 被读「有效性」的次数（跨区域安全读，与 {@link #stateReads} 分列）。 */
    int validityReads() {
      return validityReads.get();
    }

    @Override
    public Object invoke(Object ignored, Method method, Object[] args) {
      if (isObjectMethod(method)) {
        return "hashCode".equals(method.getName()) ? System.identityHashCode(proxy)
            : ("equals".equals(method.getName()) ? proxy == args[0] : "EntityStub#" + id);
      }
      // isValid 单独处理：Folia 26.2 上它是两次纯字段读（CraftEntity#isValid → isAlive() + valid），
      // 不经 getHandle，因此跨区域调用安全、也不计入「状态读取」。唯一例外是末影龙部件：
      // CraftComplexPart#isValid 走 getParent() → getHandle() → TickThread，跨区域照样抛。
      if ("isValid".equals(method.getName())) {
        validityReads.incrementAndGet();
        if (complexPart && foreign) {
          throw new IllegalStateException("模拟 Folia 跨区域访问（复杂部件）：entity#" + id);
        }
        return valid;
      }
      // getWorld 同样跨区域安全：CraftEntity#getWorld() = entity.level().getWorld()，
      // Entity#level() 与 Level#getWorld() 都是字段读（字节码已核），不经 getHandle。
      if ("getWorld".equals(method.getName())) {
        return world.proxy();
      }
      stateReads.incrementAndGet();
      if (foreign) {
        // 跨区域读取：真机上 TickThread.ensureTickThread 先 ERROR 再抛，这里只要被读到就抛
        throw new IllegalStateException("模拟 Folia 跨区域访问：entity#" + id);
      }
      return switch (method.getName()) {
        case "getEntityId" -> id;
        case "getLocation" -> location;
        case "getBoundingBox" -> box;
        // 强制可见距离闸门改用零分配坐标 getter
        case "getX" -> location.getX();
        case "getY" -> location.getY();
        case "getZ" -> location.getZ();
        // 载具/乘客关系：默认无关（getPassengers 必须返回非 null，否则 isEmpty 会 NPE）
        case "getPassengers" -> List.of();
        case "getVehicle" -> null;
        default -> defaultValue(method.getReturnType());
      };
    }
  }

  /** 世界替身：只提供世界名（位图按世界分域、回投据此作废跨世界结果）。 */
  private static final class WorldStub implements InvocationHandler {

    private final World proxy = (World) Proxy.newProxyInstance(
        World.class.getClassLoader(), new Class<?>[] {World.class}, this);
    /** 世界名（回投用它选取该世界的遮挡表、并作废跨世界迟到结果）。 */
    private String name = WORLD_NAME;

    World proxy() {
      return proxy;
    }

    /** 换名（模拟「实体已传送到另一个世界」）。 */
    void rename(String newName) {
      this.name = newName;
    }

    @Override
    public Object invoke(Object ignored, Method method, Object[] args) {
      if (isObjectMethod(method)) {
        return "hashCode".equals(method.getName()) ? System.identityHashCode(proxy)
            : ("equals".equals(method.getName()) ? proxy == args[0] : "WorldStub");
      }
      return switch (method.getName()) {
        case "getName" -> name;
        default -> defaultValue(method.getReturnType());
      };
    }
  }

  /**
   * <b>B4 账本生命周期回归（第 10 轮 P3 补测）</b>：提交序号账本必须随「实体失效 / 玩家退出」清理。
   *
   * <p>为什么必须钉住：{@code appliedSeq} 是第 9 轮新增的乱序保护账本；若失效判定或退出路径漏清，
   * 它会随「曾出现过的实体」无界增长（entityId 被复用后旧条目也只剩噪音）。生产触发点：
   * {@code evaluate} 的失效分支 → {@code removeEntityState}，以及 {@code onQuit} 的整表摘除。
   *
   * <p>用生产侧唯一序号写入点 {@code acceptSubmitSeq}（回投路径）填充账本，再走真实清理入口；
   * 断言「失效只摘对应实体、退出整表清空」，反向（漏清 / 连坐）都会判红。
   */
  @Test
  void invalidEntityAndQuitRemoveSubmitSeqLedger() throws Exception {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    WorldStub world = new WorldStub();
    EntityStub live = new EntityStub(88_001, world);
    EntityStub dead = new EntityStub(88_002, world);

    Method accept = EntityCuller.class.getDeclaredMethod(
        "acceptSubmitSeq", UUID.class, int.class, long.class);
    accept.setAccessible(true);
    assertTrue((Boolean) accept.invoke(culler, player.id(), live.id(), 1L));
    assertTrue((Boolean) accept.invoke(culler, player.id(), dead.id(), 2L));
    assertEquals(2, submitSeqLedgerSize(culler, player.id()), "前置：两个实体都写入了提交序号");

    // ① 实体失效：evaluate 的失效分支必须把该实体的提交序号一并摘除（防抖账本同路径）
    dead.valid = false;
    culler.evaluate(player.proxy(), dead.proxy(), false);
    assertEquals(1, submitSeqLedgerSize(culler, player.id()),
        "失效实体必须从提交序号账本移除");
    assertTrue(submitSeqLedgerContains(culler, player.id(), live.id()),
        "其它实体的提交序号条目不得被连带清掉");

    // ② 玩家退出：整张玩家账本丢弃（玩家已离线，任何判定结果都不可能再用于切换显示状态）
    culler.onQuit(new PlayerQuitEvent(player.proxy(), Component.empty(),
        PlayerQuitEvent.QuitReason.DISCONNECTED));
    assertEquals(0, submitSeqLedgerSize(culler, player.id()),
        "玩家退出后该玩家的提交序号账本必须清空");
  }

  @SuppressWarnings("unchecked")
  private static Map<UUID, Map<Integer, Long>> submitSeqLedger(EntityCuller culler)
      throws Exception {
    Field field = EntityCuller.class.getDeclaredField("appliedSeq");
    field.setAccessible(true);
    return (Map<UUID, Map<Integer, Long>>) field.get(culler);
  }

  private static int submitSeqLedgerSize(EntityCuller culler, UUID playerId) throws Exception {
    Map<Integer, Long> ledger = submitSeqLedger(culler).get(playerId);
    return ledger == null ? 0 : ledger.size();
  }

  private static boolean submitSeqLedgerContains(EntityCuller culler, UUID playerId, int entityId)
      throws Exception {
    Map<Integer, Long> ledger = submitSeqLedger(culler).get(playerId);
    return ledger != null && ledger.containsKey(entityId);
  }

  /** 插件替身：只提供 Logger。 */
  private static final class PluginStub implements InvocationHandler {

    private final Plugin proxy = (Plugin) Proxy.newProxyInstance(
        Plugin.class.getClassLoader(), new Class<?>[] {Plugin.class}, this);

    Plugin proxy() {
      return proxy;
    }

    @Override
    public Object invoke(Object ignored, Method method, Object[] args) {
      if (isObjectMethod(method)) {
        return "hashCode".equals(method.getName()) ? System.identityHashCode(proxy)
            : ("equals".equals(method.getName()) ? proxy == args[0] : "PluginStub");
      }
      return switch (method.getName()) {
        case "getLogger" -> LOGGER;
        case "getName" -> "EntityCullerTest";
        default -> defaultValue(method.getReturnType());
      };
    }
  }

  @Test
  void playerWorldChangeInvalidatesPendingRaysAndSkipsForeignRotation() {
    ThrottleStats stats = new ThrottleStats();
    EntityCuller culler = newCuller(stats);
    PlayerStub player = new PlayerStub();
    EntityStub entity = new EntityStub(91_001, new WorldStub());
    culler.onTrack(new PlayerTrackEntityEvent(player.proxy(), entity.proxy()));
    player.world.rename("world_nether");
    culler.publishAsync(player.proxy(), entity.proxy(), WORLD_NAME,
        asyncResult(entity.id(), player), true, true, 3L);
    assertEquals(0, culler.hiddenCount(), "玩家已离开，原世界迟到的遮挡判定失效");
    player.world.rename(WORLD_NAME);
    culler.evaluate(player.proxy(), entity.proxy(), true);
    player.world.rename("world_nether");
    player.setPosition(100.0D, 65.0D, 100.0D);
    culler.recheck(player.proxy());
    assertEquals(1, culler.hiddenCount(), "不同世界的同坐标不触发近距恢复");
    assertEquals(0, player.showCalls.get());
    player.world.rename(WORLD_NAME);
    culler.recheck(player.proxy());
    assertEquals(0, culler.hiddenCount());
    assertEquals(1, player.showCalls.get());
  }

  @Test
  void duplicateIdRepairsRotationBeforeTheOldInstanceIsPruned() {
    var rotation = new EntityCuller.TrackedRotation();
    WorldStub world = new WorldStub();
    EntityStub old = new EntityStub(91_002, world);
    EntityStub next = new EntityStub(old.id(), world);
    rotation.add(old.proxy());
    var firstRegistration = rotation.registration(old.proxy());
    assertTrue(firstRegistration != null);
    assertFalse(rotation.add(old.proxy(), old.id()));
    assertTrue(firstRegistration == rotation.registration(old.proxy()));
    old.foreign = true;
    int before = old.stateReads();
    assertTrue(rotation.add(next.proxy(), next.id()));
    assertEquals(-1, rotation.remove(old.proxy()), "迟到的旧 untrack 不得删新实例");
    assertEquals(before, old.stateReads());
    assertTrue(rotation.registration(old.proxy()) == null);
    assertEquals(List.of(next.proxy()), rotation.nextBatch(4));
    var registration = rotation.registration(next.proxy());
    assertEquals(next.id(), rotation.remove(next.proxy()));
    rotation.add(next.proxy());
    assertTrue(registration != rotation.registration(next.proxy()), "同实例重进也必须更换登记");
  }

  @Test
  void removalAtCursorAndTailWrapsToTheFirstSurvivor() {
    var rotation = new EntityCuller.TrackedRotation();
    WorldStub world = new WorldStub();
    Entity a = new EntityStub(91_003, world).proxy();
    Entity b = new EntityStub(91_004, world).proxy();
    Entity c = new EntityStub(91_005, world).proxy();
    rotation.add(a);
    rotation.add(b);
    rotation.add(c);
    assertEquals(List.of(a), rotation.nextBatch(1));
    rotation.remove(b.getEntityId());
    assertEquals(List.of(c, a), rotation.nextBatch(2));
    rotation.remove(c);
    assertEquals(List.of(a), rotation.nextBatch(2));
    rotation.remove(a);
    assertTrue(rotation.nextBatch(1).isEmpty());
    rotation.add(c);
    assertEquals(List.of(c), rotation.nextBatch(1));
  }
}
