package net.mikumc.mikuxraynet.antixray;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.UUID;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

/**
 * {@link AirCorrectionPolicy} 的口径测试：纯值判定 + 准星几何 + 限频，不触碰世界/封包。
 *
 * <p>这组用例的首要目的是钉住<b>发布阻断的那个回归</b>：事故是普通沙，它的空气格不在矿物伪装清单里，
 * 判定里绝不能把「索引 / 已显形 / 预显开关」当必要条件，否则真实现场在第一道闸门就早退。
 */
class AirCorrectionPolicyTest {

  private static final UUID PLAYER = new UUID(0x1111L, 0x2222L);

  @Test
  void onlyAirTargetsAreEligible() {
    assertTrue(AirCorrectionPolicy.isAirTarget(Material.AIR));
    assertTrue(AirCorrectionPolicy.isAirTarget(Material.CAVE_AIR), "洞穴空气同样是空气");
    assertTrue(AirCorrectionPolicy.isAirTarget(Material.VOID_AIR));
    assertFalse(AirCorrectionPolicy.isAirTarget(Material.SAND), "沙是真实方块：绝不回发（否则就是按需透视）");
    assertFalse(AirCorrectionPolicy.isAirTarget(Material.STONE));
    assertFalse(AirCorrectionPolicy.isAirTarget(Material.DIAMOND_ORE), "矿物更不行（最典型的透视目标）");
    assertFalse(AirCorrectionPolicy.isAirTarget(Material.WATER), "流体不是空气：回发它会把水改成空气");
    assertFalse(AirCorrectionPolicy.isAirTarget(null), "拿不到方块口径时按「不发」处理");
  }

  /**
   * <b>发布阻断回归</b>：事故现场是普通沙（空气格不在矿物伪装索引里）+ 可能预显关闭。判定函数里根本没有
   * 索引/已显形/预显开关这三个入参，所以这一组合只要其它八项成立就必然放行——用反射把签名钉死。
   */
  @Test
  void plainSandAirWithNoOreIndexIsCorrected() {
    assertTrue(AirCorrectionPolicy.eligible(true, true, true, true, true, true, true, true),
        "八项成立即放行；判定不含矿物索引/已显形/预显开关");
    Method eligible = null;
    for (Method method : AirCorrectionPolicy.class.getDeclaredMethods()) {
      if (method.getName().equals("eligible") && !method.isSynthetic()) {
        eligible = method;
      }
    }
    assertTrue(eligible != null, "未找到 eligible 判定入口");
    assertEquals(8, eligible.getParameterCount(), "闸门数量变化必须同步本用例");
    for (Class<?> type : eligible.getParameterTypes()) {
      assertEquals(boolean.class, type, "全部闸门都是纯布尔值（不接收索引/世界对象）");
    }
    assertTrue(Modifier.isStatic(eligible.getModifiers()));
  }

  /** 八道闸门缺一不可：任何一项为假都不得回发。 */
  @Test
  void everyGateIsRequired() {
    assertFalse(AirCorrectionPolicy.eligible(false, true, true, true, true, true, true, true), "纠正器未运行");
    assertFalse(AirCorrectionPolicy.eligible(true, false, true, true, true, true, true, true),
        "会话/世界不匹配（换维、重登后的旧任务）");
    assertFalse(AirCorrectionPolicy.eligible(true, true, false, true, true, true, true, true),
        "不拥有该区块（Folia 跨区域）");
    assertFalse(AirCorrectionPolicy.eligible(true, true, true, false, true, true, true, true), "区块未加载");
    assertFalse(AirCorrectionPolicy.eligible(true, true, true, true, false, true, true, true),
        "该玩家尚未收到该区块");
    assertFalse(AirCorrectionPolicy.eligible(true, true, true, true, true, false, true, true), "超出可及距离");
    assertFalse(AirCorrectionPolicy.eligible(true, true, true, true, true, true, false, true),
        "不在准星视线上或被墙挡住");
    assertFalse(AirCorrectionPolicy.eligible(true, true, true, true, true, true, true, false), "目标不是空气");
  }

  /**
   * 准星几何：只有「视线进入该格 AABB 且在可及距离内」才返回非负参数。
   *
   * <p>目标格在服务端是空气，射线会穿过去，因此不能靠「第一个命中就是它」；这里判的是几何进入点，
   * 调用方再用 {@code rayTraceBlocks} 确认进入之前没有遮挡。
   */
  @Test
  void crosshairRayEntersVisibleCellsOnly() {
    // 眼在 (0.5, 64.5, 0.5) 朝 +Z
    assertEquals(3.5D, AirCorrectionPolicy.rayEnterDistance(0.5D, 64.5D, 0.5D, 0.0D, 0.0D, 1.0D, 0, 64, 4),
        1.0E-9D, "正前方 4 格：进入距离 3.5");
    assertTrue(AirCorrectionPolicy.rayEnterDistance(0.5D, 64.5D, 0.5D, 0.0D, 0.0D, 1.0D, 0, 64, -1) < 0.0D,
        "背后（+Z 视线的反方向）不通过");
    assertTrue(AirCorrectionPolicy.rayEnterDistance(0.5D, 64.5D, 0.5D, 0.0D, 0.0D, 1.0D, 1, 64, 4) < 0.0D,
        "侧向偏出一格不通过");
    assertEquals(0.0D, AirCorrectionPolicy.rayEnterDistance(0.5D, 64.5D, 0.5D, 0.0D, 0.0D, 1.0D, 0, 64, 0),
        1.0E-9D, "眼睛就在该格内：进入距离 0（是否被挡交给调用方的射线判定）");
    // 朝 -Z：负方向与负坐标同样成立
    assertEquals(3.5D, AirCorrectionPolicy.rayEnterDistance(0.5D, 64.5D, 0.5D, 0.0D, 0.0D, -1.0D, 0, 64, -4),
        1.0E-9D);
    assertEquals(2.5D, AirCorrectionPolicy.rayEnterDistance(-0.5D, 64.5D, -0.5D, 0.0D, 0.0D, -1.0D, -1, 64, -4),
        1.0E-9D, "负坐标 + 负方向");
    // 与视线平行且不在该轴的区间内：不通过
    assertTrue(AirCorrectionPolicy.rayEnterDistance(0.5D, 70.5D, 0.5D, 0.0D, 0.0D, 1.0D, 0, 64, 4) < 0.0D,
        "眼睛在目标格正上方 6 格且视线水平：不经过该格");
  }

  /** A→B→A：世界名回到原值但代次已变，必须拒绝（否则会拿旧世界的坐标去读新世界）。 */
  @Test
  void sessionGenerationRejectsWorldRoundTrip() {
    assertTrue(AirCorrectionPolicy.sameSession(true, true, "world", "world"), "同实例 + 同世界对象 + 同名");
    assertFalse(AirCorrectionPolicy.sameSession(false, true, "world", "world"),
        "上下文实例已换代（A→B→A）：名字相同也必须拒绝");
    assertFalse(AirCorrectionPolicy.sameSession(true, false, "world", "world"),
        "世界对象不同（同名不同实例 / 世界重载）");
    assertFalse(AirCorrectionPolicy.sameSession(true, true, "world", "world_nether"));
    assertFalse(AirCorrectionPolicy.sameSession(true, true, null, "world"), "没有封包侧世界名 → 拒绝");
  }

  /**
   * 斜穿区块角点：包围盒必须覆盖<b>全部</b>被扫过的列。抽样起点/中点/终点时，中点落在对角列上，
   * (minX,maxZ)/(maxX,minZ) 两列会被漏掉，而射线可能擦过它们。
   */
  @Test
  void cornerClippingSegmentCoversEveryTouchedColumn() {
    int[] bounds = AirCorrectionPolicy.segmentChunkBounds(15.9D, 15.9D, 16.1D, 16.1D);
    assertArrayEquals(new int[] {0, 1, 0, 1}, bounds, "跨 X、Z 两条边 → 2×2 列");
    assertTrue(AirCorrectionPolicy.allColumnsReady(bounds, (chunkX, chunkZ) -> true));
    assertFalse(AirCorrectionPolicy.allColumnsReady(bounds, (chunkX, chunkZ) -> !(chunkX == 1 && chunkZ == 0)),
        "(1,0) 列不可用必须整体拒绝（旧的中点抽样会漏掉它）");
    assertFalse(AirCorrectionPolicy.allColumnsReady(bounds, (chunkX, chunkZ) -> !(chunkX == 0 && chunkZ == 1)),
        "(0,1) 列不可用必须整体拒绝");
    assertArrayEquals(new int[] {0, 0, 0, 0}, AirCorrectionPolicy.segmentChunkBounds(0.5D, 0.5D, 1.5D, 1.5D));
    assertArrayEquals(new int[] {-1, 0, -1, -1},
        AirCorrectionPolicy.segmentChunkBounds(-0.5D, -0.5D, 0.5D, -0.5D), "负坐标跨边界");
    assertFalse(AirCorrectionPolicy.allColumnsReady(null, (chunkX, chunkZ) -> true));
  }

  /** 可及距离取玩家实际属性值；读不到退回原版默认 4.5；硬上限 6.5（不宣称生存可及）。 */
  @Test
  void interactionReachFollowsAttributeWithFallbackAndCap() {
    assertEquals(4.5D, AirCorrectionPolicy.interactionReach(4.5D), 1.0E-9D);
    assertEquals(5.0D, AirCorrectionPolicy.interactionReach(5.0D), 1.0E-9D, "自定义距离以实况为准");
    assertEquals(AirCorrectionPolicy.FALLBACK_BLOCK_INTERACTION_RANGE,
        AirCorrectionPolicy.interactionReach(Double.NaN), 1.0E-9D, "读不到属性 → 原版默认");
    assertEquals(AirCorrectionPolicy.FALLBACK_BLOCK_INTERACTION_RANGE,
        AirCorrectionPolicy.interactionReach(0.0D), 1.0E-9D);
    assertEquals(AirCorrectionPolicy.MAX_BLOCK_INTERACTION_RANGE,
        AirCorrectionPolicy.interactionReach(64.0D), 1.0E-9D, "属性被放大也受硬上限约束");
  }

  @Test
  void limiterCapsPerWindowAndDedupesCoordinate() {
    AirCorrectionPolicy.Limiter limiter = new AirCorrectionPolicy.Limiter();
    for (int i = 0; i < AirCorrectionPolicy.MAX_CORRECTIONS_PER_WINDOW; i++) {
      assertEquals(AirCorrectionPolicy.Claim.GRANTED, limiter.claim(PLAYER, 10L, i, 64, 0),
          "窗口内前 " + AirCorrectionPolicy.MAX_CORRECTIONS_PER_WINDOW + " 个放行");
    }
    assertEquals(AirCorrectionPolicy.Claim.RATE_LIMITED, limiter.claim(PLAYER, 10L, 99, 64, 0),
        "同一窗口第 N+1 个被限频");
    assertEquals(AirCorrectionPolicy.Claim.GRANTED, limiter.claim(PLAYER, 11L, 99, 64, 0),
        "新窗口重置额度；被限频的坐标没有被记账");
    assertEquals(AirCorrectionPolicy.Claim.DUPLICATE, limiter.claim(PLAYER, 12L, 99, 64, 0),
        "同一坐标在去重窗口内只处理一次（START/STOP/ABORT 与连点）");
    assertEquals(AirCorrectionPolicy.Claim.GRANTED,
        limiter.claim(PLAYER, 11L + AirCorrectionPolicy.DEDUPE_WINDOWS, 99, 64, 0),
        "去重窗口过后允许再次纠正同一格");
  }

  @Test
  void manyEarlierTargetsDoNotDropDuplicatesFromTheCurrentWindow() {
    var limiter = new AirCorrectionPolicy.Limiter();
    for (int i = 0; i < 63; i++) {
      assertEquals(AirCorrectionPolicy.Claim.GRANTED, limiter.claim(PLAYER, i, i, 64, 0));
    }
    assertEquals(AirCorrectionPolicy.Claim.GRANTED, limiter.claim(PLAYER, 100, 80, 64, 0));
    assertEquals(AirCorrectionPolicy.Claim.GRANTED, limiter.claim(PLAYER, 100, 81, 64, 0));
    assertEquals(AirCorrectionPolicy.Claim.DUPLICATE, limiter.claim(PLAYER, 100, 80, 64, 0));
  }

  @Test
  void ringRetainsTwoFullWindowsAndExpiresOnlyOlderEntries() {
    var limiter = new AirCorrectionPolicy.Limiter();
    for (int i = 0; i < 8; i++) {
      assertEquals(AirCorrectionPolicy.Claim.GRANTED, limiter.claim(PLAYER, 90 + i / 4, i, 64, 0));
    }
    assertEquals(AirCorrectionPolicy.Claim.DUPLICATE, limiter.claim(PLAYER, 91, 0, 64, 0));
    assertEquals(AirCorrectionPolicy.Claim.GRANTED, limiter.claim(PLAYER, 92, 0, 64, 0));
    assertEquals(AirCorrectionPolicy.Claim.DUPLICATE, limiter.claim(PLAYER, 92, 4, 64, 0));
  }

  @Test
  void differentPlayersDoNotShareQuota() {
    AirCorrectionPolicy.Limiter limiter = new AirCorrectionPolicy.Limiter();
    UUID other = new UUID(0x3333L, 0x4444L);
    for (int i = 0; i < AirCorrectionPolicy.MAX_CORRECTIONS_PER_WINDOW; i++) {
      assertEquals(AirCorrectionPolicy.Claim.GRANTED, limiter.claim(PLAYER, 1L, i, 0, 0));
    }
    assertEquals(AirCorrectionPolicy.Claim.RATE_LIMITED, limiter.claim(PLAYER, 1L, 50, 0, 0));
    assertEquals(AirCorrectionPolicy.Claim.GRANTED, limiter.claim(other, 1L, 50, 0, 0),
        "额度按玩家隔离：一个人连点不该饿死别人");
    assertEquals(2, limiter.trackedPlayers());
  }

  @Test
  void clearPlayerReleasesSlotAndDedupe() {
    AirCorrectionPolicy.Limiter limiter = new AirCorrectionPolicy.Limiter();
    assertEquals(AirCorrectionPolicy.Claim.GRANTED, limiter.claim(PLAYER, 1L, 0, 0, 0));
    assertEquals(1, limiter.trackedPlayers());
    limiter.clearPlayer(PLAYER);
    assertEquals(0, limiter.trackedPlayers(), "退出即释放（随会话有界）");
    assertEquals(AirCorrectionPolicy.Claim.GRANTED, limiter.claim(PLAYER, 1L, 0, 0, 0),
        "重进后同窗口同坐标重新允许（旧会话的去重不得残留）");
    assertEquals(AirCorrectionPolicy.Claim.RATE_LIMITED, limiter.claim(null, 1L, 0, 0, 0),
        "空玩家一律拒绝（不建槽位）");
    limiter.clearPlayer(null);
  }

  @Test
  void windowsAndCoordinatePackingAreSafe() {
    assertEquals(0L, AirCorrectionPolicy.window(0L));
    assertEquals(0L, AirCorrectionPolicy.window(AirCorrectionPolicy.WINDOW_NANOS - 1L));
    assertEquals(1L, AirCorrectionPolicy.window(AirCorrectionPolicy.WINDOW_NANOS));
    assertEquals(3L, AirCorrectionPolicy.window(3L * AirCorrectionPolicy.WINDOW_NANOS));
    assertNotEquals(AirCorrectionPolicy.Limiter.pack(-1, -64, -1),
        AirCorrectionPolicy.Limiter.pack(1, 64, 1), "负坐标不得与正坐标撞键");
    assertEquals(AirCorrectionPolicy.Limiter.pack(-1, -64, -1),
        AirCorrectionPolicy.Limiter.pack(-1, -64, -1));
    assertNotEquals(AirCorrectionPolicy.Limiter.pack(0, -64, 0),
        AirCorrectionPolicy.Limiter.pack(0, -63, 0), "相邻 y 必须可区分");
  }
}