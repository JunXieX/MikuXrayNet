package net.mikumc.mikuxraynet.config;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import org.bukkit.configuration.ConfigurationSection;

/**
 * 世界黑名单（独立配置文件 {@code blacklist.yml}）：名单内的世界<b>同时豁免反矿透与带宽优化</b>。
 *
 * <p><b>为什么从 {@code antixray.yml} 独立出来</b>：该名单原本只作用于反矿透，但「主城 / 副本 / 小游戏
 * 这类地图既不想伪装、也不想省带宽」是同一件事，因此抽出为一份对两个模块都生效的共享配置。
 *
 * <p><b>匹配语义</b>：世界名支持精确匹配（{@code spawn}）与通配（{@code dungeon_*}，{@code *} 匹配任意
 * 字符序列、可为空），大小写敏感。{@link WorldGlobs} 和逐世界覆盖使用相同规则，任一命中即生效。
 *
 * <p>封包线程通过 {@link #isBlacklistedNow} 无锁读取活动实例。每次重载由 {@link #publish}
 * 替换完整名单和匹配索引，旧名单的通配缓存随旧实例失效。读侧不触碰 Bukkit API。
 *
 * <p>未加载（或停用）时静态实例为空名单：{@link #isBlacklistedNow(String)} 恒返回 false，即「所有世界
 * 照常生效」，与既有默认行为一致（fail-open）。
 */
public final class WorldBlacklistConfig {

  /** 当前活动实例；首次加载前为空名单（所有世界都不豁免）。由 {@link #publish} 整体替换。 */
  private static volatile WorldBlacklistConfig active = new WorldBlacklistConfig(List.of());

  /** 原始模式（声明序）；空列表 = 未配置。供启动日志与诊断回显。 */
  private final List<String> patterns;
  private final WorldGlobs index;

  private WorldBlacklistConfig(Collection<String> patterns) {
    this.patterns = List.copyOf(patterns);
    this.index = WorldGlobs.index(this.patterns, pattern -> pattern, WorldGlobs::compile);
  }

  /** 解析 {@code world-blacklist} 段（缺段 = 空名单）。 */
  public static WorldBlacklistConfig from(ConfigurationSection root) {
    if (root == null) {
      return new WorldBlacklistConfig(List.of());
    }
    return fromPatterns(root.getStringList("world-blacklist"));
  }

  /** 由原始模式列表构造（去空白、跳过空条目并按声明序去重）；供单测直接构造。 */
  public static WorldBlacklistConfig fromPatterns(List<String> raw) {
    if (raw == null || raw.isEmpty()) {
      return new WorldBlacklistConfig(List.of());
    }
    LinkedHashSet<String> normalized = new LinkedHashSet<>();
    for (String entry : raw) {
      if (entry == null) {
        continue;
      }
      String pattern = entry.trim();
      if (!pattern.isEmpty()) {
        normalized.add(pattern);
      }
    }
    return new WorldBlacklistConfig(normalized);
  }

  /**
   * 发布新的活动实例（插件加载 / 热重载时调用）。
   *
   * <p>一次 volatile 写替换整个不可变实例：读者要么看到旧名单、要么看到新名单，绝不会看到半更新状态。
   * 传 {@code null} 视为清空（回落「所有世界都不豁免」）。
   */
  public static void publish(WorldBlacklistConfig config) {
    active = config == null ? new WorldBlacklistConfig(List.of()) : config;
  }

  /** 当前活动实例（诊断回显用）。 */
  public static WorldBlacklistConfig current() {
    return active;
  }

  /**
   * 该世界当前是否在黑名单内（封包线程可用的无锁入口，等价于 {@code current().isBlacklisted(name)}）。
   *
   * <p>命名与 {@code BypassRegistry.isBypassedNow} 对齐：静态无锁查询「此刻生效的名单」。
   *
   * @return true 表示该世界同时豁免反矿透与带宽优化
   */
  public static boolean isBlacklistedNow(String worldName) {
    return active.isBlacklisted(worldName);
  }

  /** 该世界是否同时豁免反矿透和带宽优化。 */
  public boolean isBlacklisted(String worldName) {
    return index.match(worldName) >= 0;
  }

  /** 是否为「无任何世界被豁免」（诊断与日志用）。 */
  public boolean isEmpty() {
    return patterns.isEmpty();
  }

  /** 原始模式列表（声明序）；供启动日志与诊断回显。 */
  public List<String> patterns() {
    return patterns;
  }
}
