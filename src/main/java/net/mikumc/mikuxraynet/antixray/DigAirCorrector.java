package net.mikumc.mikuxraynet.antixray;

import com.comphenix.protocol.PacketType;
import com.comphenix.protocol.ProtocolManager;
import com.comphenix.protocol.events.ListenerPriority;
import com.comphenix.protocol.events.PacketAdapter;
import com.comphenix.protocol.events.PacketContainer;
import com.comphenix.protocol.events.PacketEvent;
import com.comphenix.protocol.wrappers.BlockPosition;
import com.comphenix.protocol.wrappers.EnumWrappers;
import com.comphenix.protocol.wrappers.MovingObjectPositionBlock;
import com.comphenix.protocol.wrappers.WrappedBlockData;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import net.mikumc.mikuxraynet.bandwidth.Schedulers;
import net.mikumc.mikuxraynet.bootstrap.PlatformSupport;
import net.mikumc.mikuxraynet.util.PlayerWorldIndex;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

/**
 * <b>入站</b>挖掘/右键包的观察者：服务端确认是空气的目标格，单播回发给发起玩家（清除客户端幽灵方块）。
 *
 * <p><b>为什么必须看入站包</b>：事故形态是「客户端显示有方块（真机报告是普通沙）、服务端早就是空气」。玩家对着它
 * 挖掘时服务端查不到方块，<b>不会派发任何 Bukkit 事件</b>，{@code revealDigTarget} 那条路径永远等不到这次点击；
 * 只有 {@code BLOCK_DIG} / {@code USE_ITEM_ON} 带着这个坐标。
 *
 * <p><b>本类与矿物伪装索引无关</b>（见 {@link AirCorrectionPolicy} 的说明）：索引、已显形集合、预显开关都
 * <b>不</b>参与「该不该纠正」。事故是普通沙，它的空气格根本不在伪装清单里——把这些当必要条件，真实故障会在
 * 第一道闸门就早退。纠正包用随包身份标记（{@link ReplayPackets}）让出站观察者跳过，因此也不需要任何坐标回显。
 *
 * <p><b>线程纪律</b>：同步注册（不扣包、不改线序）。Netty 线程上只做「解析包内坐标 + 类型过滤 + 限频去重」；
 * 一切读世界/读位置/发包都在 {@link Schedulers#onEntity} 投递到的玩家所属线程（Folia 区域线程 / Paper 主线程）。
 *
 * <p><b>API 已核实</b>（对运行时 ProtocolLib 5.4.0 的 {@code PacketContainer} 实测）：
 * <ul>
 *   <li>{@code BLOCK_DIG}：{@code getPlayerDigTypes()}（{@code START/ABORT/STOP_DESTROY_BLOCK} 才是点方块；
 *       {@code DROP_ITEM/DROP_ALL_ITEMS/RELEASE_USE_ITEM/SWAP_HELD_ITEMS} 不是）+ {@code getBlockPositionModifier()}；</li>
 *   <li>{@code USE_ITEM_ON}：坐标在<b>嵌套 hit result</b> 里，走 {@code getMovingBlockPositions()}` 再取
 *       {@code MovingObjectPositionBlock#getBlockPosition()}（不是第 0 个 BlockPosition 修饰符）。</li>
 * </ul>
 * 启动时还会做一次结构自检：结构不符就 <b>WARNING 并整体停用</b>（绝不做「注册上但永远不生效」的静默 handler）。
 */
public final class DigAirCorrector extends PacketAdapter implements Listener {

  private final ProtocolManager protocolManager;
  private final AirCorrectionPolicy.Limiter limiter = new AirCorrectionPolicy.Limiter();
  private volatile boolean registered;
  /** 结构自检失败时置位：宁可不做，也不做「注册上却永远不生效」的假 handler。 */
  private volatile boolean disabled;

  /** 分项计数（只增；供诊断与真机核实，不参与判定）。 */
  final LongAdder digTargets = new LongAdder();
  final LongAdder useTargets = new LongAdder();
  final LongAdder nonTargetActions = new LongAdder();
  final LongAdder unparsed = new LongAdder();
  final LongAdder duplicates = new LongAdder();
  final LongAdder rateLimited = new LongAdder();
  final LongAdder undeliverable = new LongAdder();
  final LongAdder corrected = new LongAdder();
  final LongAdder skipped = new LongAdder();
  /** 构包自检失败（写入无效）：宁可这条不发，也绝不发一个坐标/方块态没写进去的包。 */
  final LongAdder invalidPackets = new LongAdder();
  /** 发包本身抛异常（连接已断 / 管线被别的插件拒绝）：与 {@link #invalidPackets} 分开计数，便于定位。 */
  final LongAdder sendFailed = new LongAdder();

  public DigAirCorrector(Plugin plugin, ProtocolManager protocolManager) {
    // 只读观察者：用 MONITOR（不取消、不改写；排在其它监听器之后，避免影响它们对原包的处理顺序）
    super(plugin, ListenerPriority.MONITOR, PacketType.Play.Client.BLOCK_DIG,
        PacketType.Play.Client.USE_ITEM_ON);
    this.protocolManager = protocolManager;
  }

  /**
   * 注册原语：真实实现走 ProtocolLib / Bukkit 事件总线，单元测试可注入假实现（不需要服务端）。
   *
   * <p>把「注册 → 失败回滚」的顺序抽出来，是为了让「一半失败必须逆序清理」这条纪律可以被离线下测：
   * 顺序写死在 {@code try/catch} 里只能靠人眼保证。
   */
  interface Registrar {

    void addPacketListener() throws Throwable;

    void removePacketListener() throws Throwable;

    void registerQuitListener() throws Throwable;

    void unregisterQuitListener() throws Throwable;

    void warn(String message);
  }

  private final Registrar registrar = new Registrar() {
    @Override
    public void addPacketListener() {
      protocolManager.addPacketListener(DigAirCorrector.this);
    }

    @Override
    public void removePacketListener() {
      protocolManager.removePacketListener(DigAirCorrector.this);
    }

    @Override
    public void registerQuitListener() {
      getPlugin().getServer().getPluginManager().registerEvents(DigAirCorrector.this, getPlugin());
    }

    @Override
    public void unregisterQuitListener() {
      HandlerList.unregisterAll(DigAirCorrector.this);
    }

    @Override
    public void warn(String message) {
      getPlugin().getLogger().warning(message);
    }
  };

  /**
   * 依次注册包监听与退出监听；<b>后者失败必须逆序撤掉前者</b>。
   *
   * <p>否则会留下一个「已挂到 ProtocolLib 管线、却永远不会生效」的 {@code PacketAdapter}——它每个包都跑一遍，
   * 而 {@code registered == false} 又让它立刻返回，既泄漏又难查。回滚本身失败时记一条 WARNING（需要重启）。
   *
   * @return {@code true} = 两者都已注册；{@code false} = 已回滚到「什么都没注册」的状态
   */
  static boolean register(Registrar registrar) {
    try {
      registrar.addPacketListener();
    } catch (Throwable throwable) {
      registrar.warn("挖掘空气格纠正注册失败（包监听），已跳过：" + throwable);
      return false;
    }
    try {
      registrar.registerQuitListener();
      return true;
    } catch (Throwable throwable) {
      try {
        registrar.removePacketListener();
      } catch (Throwable rollback) {
        registrar.warn("挖掘空气格纠正回滚已注册的包监听失败（需重启服务器才能彻底清除）：" + rollback);
      }
      registrar.warn("挖掘空气格纠正注册失败（退出监听），已回滚包监听并跳过：" + throwable);
      return false;
    }
  }

  /** 注销顺序与注册相反；任何一步失败都不影响下一步（停用路径绝不能半途中断）。 */
  static void unregister(Registrar registrar) {
    try {
      registrar.removePacketListener();
    } catch (Throwable throwable) {
      registrar.warn("注销挖掘空气格纠正的包监听失败（通常可忽略）：" + throwable);
    }
    try {
      registrar.unregisterQuitListener();
    } catch (Throwable throwable) {
      registrar.warn("注销挖掘空气格纠正的退出监听失败（通常可忽略）：" + throwable);
    }
  }

  /**
   * 注册同步入站监听 + 退出清理（<b>幂等</b>：已在运行直接返回 {@code true}，绝不重复挂监听）。
   *
   * @return {@code true} = 已注册（结构自检通过）；{@code false} = 未注册（自检失败或注册异常，已回滚并留 WARNING）。
   *         调用方据此决定是否持有本实例——「注册上却永远不生效」的假 handler 比不注册更坏。
   */
  public boolean start() {
    if (registered) {
      return true;
    }
    if (!selfCheck()) {
      return false;
    }
    if (!register(registrar)) {
      return false;
    }
    registered = true;
    getPlugin().getLogger().fine("挖掘空气格纠正已启用：入站挖掘/右键命中服务端空气时只向发起玩家回发该格");
    return true;
  }

  /** 注销监听器；可重复调用（未注册时是空操作）、异常安全。 */
  public void stop() {
    if (!registered) {
      return;
    }
    // 先置位再注销：注销过程中若还有在途包进入回调，直接走 registered==false 的早退，不会读到已摘除的链表。
    registered = false;
    unregister(registrar);
    // 每次停用/热重载打一行汇总：真机验收与线上排障都靠它取数，不必把计数接进别人的诊断文件。
    getPlugin().getLogger().info("挖掘空气格纠正汇总：挖掘目标 " + digTargets.sum() + "，右键目标 "
        + useTargets.sum() + "，非点方块动作 " + nonTargetActions.sum() + "，解析失败 " + unparsed.sum()
        + "，纠正 " + corrected.sum() + "，跳过 " + skipped.sum() + "，去重 " + duplicates.sum()
        + "，限频 " + rateLimited.sum() + "，未投递 " + undeliverable.sum() + "，构包无效 "
        + invalidPackets.sum() + "，发包失败 " + sendFailed.sum());
  }

  /** 玩家退出：清掉其限频槽位（随会话有界）。 */
  @EventHandler(ignoreCancelled = true)
  public void onQuit(PlayerQuitEvent event) {
    limiter.clearPlayer(event.getPlayer().getUniqueId());
  }

  @Override
  public void onPacketReceiving(PacketEvent event) {
    Player player = event.getPlayer();
    if (player == null || disabled || !registered) {
      return;
    }
    ParsedTarget target = parse(event);
    if (target == null) {
      return;
    }
    // 会话/世界「代次」快照在封包线程可读（PlayerWorldIndex 返回不可变记录）：执行时比对<b>上下文实例</b>
    // 与世界对象，A→B→A 这种「名字回来了但代次变了」的串世界也能挡住（见 AirCorrectionPolicy#sameSession）。
    // 同一连接另由实体调度器保证：退役实体的任务不会执行（重登是新实体）。
    PlayerWorldIndex.WorldContext packetContext = PlayerWorldIndex.context(player.getUniqueId());
    if (packetContext == null) {
      return;
    }
    switch (limiter.claim(player.getUniqueId(), AirCorrectionPolicy.window(System.nanoTime()),
        target.x, target.y, target.z)) {
      case DUPLICATE -> {
        duplicates.increment();
        return;
      }
      case RATE_LIMITED -> {
        rateLimited.increment();
        return;
      }
      default -> {
        // GRANTED：继续调度
      }
    }
    int x = target.x;
    int y = target.y;
    int z = target.z;
    // 投递到玩家所属线程：那里才允许读世界/读位置/发包；调度没跑（实体退役、停用）就不补发——
    // 下一次挖掘/右键还会再触发。
    if (!Schedulers.onEntity(getPlugin(), player,
        () -> correct(player, packetContext, x, y, z))) {
      undeliverable.increment();
    }
  }

  /** 包内坐标与类型过滤（只读包，不碰世界）。 */
  private ParsedTarget parse(PacketEvent event) {
    PacketType type = event.getPacketType();
    try {
      if (type == PacketType.Play.Client.BLOCK_DIG) {
        EnumWrappers.PlayerDigType dig = event.getPacket().getPlayerDigTypes().readSafely(0);
        if (!isBlockTargeting(dig)) {
          nonTargetActions.increment();
          return null;
        }
        BlockPosition position = event.getPacket().getBlockPositionModifier().readSafely(0);
        if (position == null) {
          unparsed.increment();
          return null;
        }
        digTargets.increment();
        return new ParsedTarget(position.getX(), position.getY(), position.getZ());
      }
      if (type == PacketType.Play.Client.USE_ITEM_ON) {
        // 右键的坐标在嵌套 hit result 里（见类注释的 API 核实）
        MovingObjectPositionBlock hit = event.getPacket().getMovingBlockPositions().readSafely(0);
        BlockPosition position = hit == null ? null : hit.getBlockPosition();
        if (position == null) {
          unparsed.increment();
          return null;
        }
        useTargets.increment();
        return new ParsedTarget(position.getX(), position.getY(), position.getZ());
      }
    } catch (Throwable throwable) {
      // 解析失败：原包照常放行，什么都不做（绝不影响服务端对这次挖掘的处理）
      unparsed.increment();
    }
    return null;
  }

  /** 只有「开始/停止/中断破坏」才是点方块；丢弃物品、换手、释放使用都不是。 */
  private static boolean isBlockTargeting(EnumWrappers.PlayerDigType dig) {
    return dig == EnumWrappers.PlayerDigType.START_DESTROY_BLOCK
        || dig == EnumWrappers.PlayerDigType.STOP_DESTROY_BLOCK
        || dig == EnumWrappers.PlayerDigType.ABORT_DESTROY_BLOCK;
  }

  /**
   * 玩家所属线程：逐条过闸，只在<b>服务端读到空气</b>时把该格状态单播回发起玩家。
   *
   * <p>读方块与发包在同一个任务、同一线程上连续完成、中间没有让出点 ⇒ Folia 上「读完 air 之后被别处放置覆盖」
   * 不可能发生（该区块的写入只发生在拥有它的 region 线程上），不会用旧空气盖掉新放置的方块。
   *
   * <p>发包带 {@link ReplayPackets} 的随包身份标记：出站观察者按身份跳过，不记日志、不摘索引、不触发事件显形，
   * 也不存在按坐标计时的回显窗口——同格随后的真实放置不会被吞。
   */
  private void correct(Player player, PlayerWorldIndex.WorldContext packetContext, int x, int y, int z) {
    if (disabled || !registered) {
      skipped.increment();
      return;
    }
    World world = player.getWorld();
    String liveWorld = world == null ? null : world.getName();
    PlayerWorldIndex.WorldContext liveContext = PlayerWorldIndex.context(player.getUniqueId());
    // 会话/代次：上下文仍是我们抓到的那一个实例（同身份重复发布复用同一实例）且世界对象没换
    boolean session = AirCorrectionPolicy.sameSession(liveContext != null && liveContext == packetContext,
        packetContext.world() == null || packetContext.world() == world,
        packetContext.worldName(), liveWorld);
    boolean owns = session && ownsChunk(world, x >> 4, z >> 4);
    boolean loaded = owns && world.isChunkLoaded(x >> 4, z >> 4);
    boolean sent = loaded && chunkSent(player, x >> 4, z >> 4);
    Location eye = sent ? player.getEyeLocation() : null;
    if (eye == null) {
      skipped.increment();
      return;
    }
    double range = AirCorrectionPolicy.interactionReach(blockInteractionRange(player));
    boolean reach = MiningSight.inRange(eye.getX(), eye.getY(), eye.getZ(), x, y, z, range);
    BlockData data = reach ? readBlock(world, x, y, z) : null;
    // 正常挖掘命中的是真方块；只有空气才需要沿准星检查，发包前仍须确认无遮挡。
    boolean air = data != null && AirCorrectionPolicy.isAirTarget(data.getMaterial());
    boolean crosshair = air && onCrosshair(world, eye, x, y, z, range);
    if (!AirCorrectionPolicy.eligible(!disabled && registered, session, owns, loaded, sent, reach, crosshair,
        air)) {
      skipped.increment();
      return;
    }
    if (sendAir(player, x, y, z, data)) {
      corrected.increment();
    }
  }

  /**
   * 准星几何：目标格必须落在视线上（{@link AirCorrectionPolicy#rayEnterDistance}），且眼睛到该格之间没有遮挡。
   *
   * <p>目标格在服务端是空气，因此「第一个命中就是它」永远不可能成立；这里用「射线进入该格 AABB 之前的路径为空」
   * 表达同一个意思：隔墙、侧后方、超出视线的坐标一律不通过。
   */
  private static boolean onCrosshair(World world, Location eye, int x, int y, int z, double range) {
    Vector direction = eye.getDirection();
    double entry = AirCorrectionPolicy.rayEnterDistance(eye.getX(), eye.getY(), eye.getZ(),
        direction.getX(), direction.getY(), direction.getZ(), x, y, z);
    if (entry < 0.0D || entry > range) {
      return false;
    }
    // 视线扫过的<b>每一列</b>（至多 2×2）都必须已加载且归本线程：Folia 跨 region 读方块会先打 ERROR 再抛
    if (!rayColumnsReady(world, eye, eye.getX() + direction.getX() * entry,
        eye.getZ() + direction.getZ() * entry)) {
      return false;
    }
    if (entry <= 1.0E-6D) {
      // 眼睛就在格内：不存在「隔墙看」，是否纠正交给空气判定
      return true;
    }
    RayTraceResult blocked = world.rayTraceBlocks(eye, direction, Math.max(0.0D, entry - 1.0E-4D),
        FluidCollisionMode.NEVER, true);
    return blocked == null;
  }

  /**
   * 视线在 XZ 平面上扫过的<b>全部列</b>是否都「已加载 + 归当前线程」。
   *
   * <p>按包围盒遍历而不是抽样起点/中点/终点：斜穿区块角点时，中点只覆盖对角列，另外两列（minX,maxZ）/
   * （maxX,minZ）会被漏掉，而射线可能擦过它们。6.5 格内每轴至多 2 列，遍历代价可忽略。
   */
  private static boolean rayColumnsReady(World world, Location eye, double endX, double endZ) {
    int[] bounds = AirCorrectionPolicy.segmentChunkBounds(eye.getX(), eye.getZ(), endX, endZ);
    return AirCorrectionPolicy.allColumnsReady(bounds,
        (chunkX, chunkZ) -> ownsChunk(world, chunkX, chunkZ) && world.isChunkLoaded(chunkX, chunkZ));
  }

  /**
   * 玩家当前<b>实际</b>方块交互距离（{@code minecraft:player.block_interaction_range}）。
   *
   * <p>读不到（属性实例缺失 / 取值异常）返回 {@code NaN}，由
   * {@link AirCorrectionPolicy#interactionReach(double)} 退回原版默认值——本类不宣称固定的 6.5 格可达。
   */
  private static double blockInteractionRange(Player player) {
    try {
      AttributeInstance attribute = player.getAttribute(Attribute.BLOCK_INTERACTION_RANGE);
      return attribute == null ? Double.NaN : attribute.getValue();
    } catch (Throwable throwable) {
      return Double.NaN;
    }
  }

  /** 当前线程是否拥有该区块（Folia 用；Paper 恒真；判定异常按「不拥有」）。 */
  private static boolean ownsChunk(World world, int chunkX, int chunkZ) {
    if (!PlatformSupport.isFolia()) {
      return true;
    }
    try {
      return Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ);
    } catch (Throwable throwable) {
      return false;
    }
  }

  /** 该玩家是否已收到该区块（判定不可用时按「没收到」：宁可不发）。 */
  private static boolean chunkSent(Player player, int chunkX, int chunkZ) {
    try {
      return player.isChunkSent(Chunk.getChunkKey(chunkX, chunkZ));
    } catch (Throwable throwable) {
      return false;
    }
  }

  /** 读服务端方块状态；异常按「读不到」处理（不发）。 */
  private static BlockData readBlock(World world, int x, int y, int z) {
    try {
      return world.getBlockData(x, y, z);
    } catch (Throwable throwable) {
      return null;
    }
  }

  /**
   * 单播一个方块状态给发起玩家（不改世界、不广播）；任何异常只返回 false。
   *
   * <p><b>随包身份标记</b>：用 {@link ReplayPackets#marker(PacketType)} 打标后交给
   * {@code sendServerPacket(..., marker, true)}。出站观察者（{@code BlockChangeRevealListener} /
   * {@code BlockChangeMerger} / {@code ProtocolLibAsyncListener}）在入口按 {@code ReplayPackets#isReplay}
   * 直接跳过——因此本包不会被记成世界变更、不会摘共享伪装索引、不会触发事件显形。
   * 标记跟着这一个 NMS 包对象走（弱键，包写出即回收），<b>没有坐标表、没有时间窗</b>，
   * 同一格随后的真实放置永远不会被当成回显吞掉。
   */
  private boolean sendAir(Player player, int x, int y, int z, BlockData data) {
    try {
      WrappedBlockData wrapped = WrappedBlockData.createData(data);
      if (wrapped == null) {
        invalidPackets.increment();
        return false;
      }
      BlockPosition position = new BlockPosition(x, y, z);
      PacketContainer packet = protocolManager.createPacket(PacketType.Play.Server.BLOCK_CHANGE);
      packet.getBlockPositionModifier().writeSafely(0, position);
      packet.getBlockData().writeSafely(0, wrapped);
      // 发包前自检写入有效：坐标/方块态没真正写进去就绝不发（发出去只会把该格刷成未定义状态）
      BlockPosition readBack = packet.getBlockPositionModifier().readSafely(0);
      if (readBack == null || !readBack.equals(position) || packet.getBlockData().readSafely(0) == null) {
        invalidPackets.increment();
        return false;
      }
      protocolManager.sendServerPacket(player, packet, ReplayPackets.marker(packet.getType()), true);
      return true;
    } catch (Throwable throwable) {
      sendFailed.increment();
      getPlugin().getLogger().fine("挖掘空气格纠正发包失败（已忽略）：" + throwable);
      return false;
    }
  }

  /**
   * 结构自检：确认本机 ProtocolLib 的 {@code BLOCK_DIG} / {@code USE_ITEM_ON} 结构与实现一致。
   *
   * <p>不一致就整体停用并 WARNING——「注册上但永远解析不到坐标」的静默 handler 是最坏的形态。
   */
  private boolean selfCheck() {
    // 每次自检都从「可用」开始判断：同一个实例在修好环境后重新 start() 不能被上一次的失败永久钉死
    disabled = false;
    List<String> problems = new ArrayList<>();
    try {
      PacketContainer dig = new PacketContainer(PacketType.Play.Client.BLOCK_DIG);
      if (dig.getPlayerDigTypes().getFields().isEmpty()) {
        problems.add("BLOCK_DIG 缺少 PlayerDigType 字段");
      }
      if (dig.getBlockPositionModifier().getFields().isEmpty()) {
        problems.add("BLOCK_DIG 缺少 BlockPosition 字段");
      }
    } catch (Throwable throwable) {
      problems.add("BLOCK_DIG 结构探测失败：" + throwable);
    }
    try {
      PacketContainer use = new PacketContainer(PacketType.Play.Client.USE_ITEM_ON);
      if (use.getMovingBlockPositions().getFields().isEmpty()) {
        problems.add("USE_ITEM_ON 缺少 MovingObjectPositionBlock 字段");
      }
    } catch (Throwable throwable) {
      problems.add("USE_ITEM_ON 结构探测失败：" + throwable);
    }
    if (!problems.isEmpty()) {
      disabled = true;
      getPlugin().getLogger().warning("挖掘空气格纠正未启用：本机 ProtocolLib 包结构与本实现不符（"
          + problems + "）");
      return false;
    }
    return true;
  }

  /** 纯值：一次入站包解析出的目标格。 */
  private record ParsedTarget(int x, int y, int z) {
  }
}