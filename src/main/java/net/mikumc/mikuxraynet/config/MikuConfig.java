package net.mikumc.mikuxraynet.config;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

/**
 * 统一配置加载入口：负责把三份默认配置从插件资源复制到数据目录，再解析为 {@link AntiXrayConfig}、
 * {@link BandwidthConfig} 与 {@link WorldBlacklistConfig}。
 *
 * <p>关键约束：默认配置以「资源文件」形式提供，首次运行只做复制（{@code saveResource}），
 * 绝不用 {@link YamlConfiguration} 回写，以免中文注释被覆盖丢失。
 */
public final class MikuConfig {

  public static final String ANTI_XRAY_FILE = "antixray.yml";
  public static final String BANDWIDTH_FILE = "bandwidth.yml";
  public static final String BLACKLIST_FILE = "blacklist.yml";

  private final Plugin plugin;
  private final Logger logger;
  /** 「缺 dimensions 段」WARN 的进程级一次性闸门（重复 reload 不重复刷屏）。 */
  private final AtomicBoolean dimensionsWarned = new AtomicBoolean();
  /** 「配置项被安全下限抬升 / 安全上限回落」WARN 的进程级一次性闸门。 */
  private final AtomicBoolean floorWarned = new AtomicBoolean();
  /** 「反矿透配置解析失败已保留上一份/改用默认」WARN 的进程级一次性闸门。 */
  private final AtomicBoolean antiXrayFallbackWarned = new AtomicBoolean();
  /** 「带宽配置解析失败已保留上一份/改用默认」WARN 的进程级一次性闸门。 */
  private final AtomicBoolean bandwidthFallbackWarned = new AtomicBoolean();
  /** 「世界黑名单配置解析失败已保留上一份/改用默认」WARN 的进程级一次性闸门。 */
  private final AtomicBoolean blacklistFallbackWarned = new AtomicBoolean();
  /** 「带宽配置项超过安全上限被钳制」WARN 的进程级一次性闸门。 */
  private final AtomicBoolean bandwidthClampWarned = new AtomicBoolean();

  /** 配置和对应的回退说明一次发布，解析过程中仍可读取上一轮的完整结果。 */
  private record Loaded(AntiXrayConfig antiXray, BandwidthConfig bandwidth,
      WorldBlacklistConfig blacklist, String fallbackNote) {
  }

  /** 首次加载前黑名单为空，另两份配置在首次加载失败时才创建内置默认值。 */
  private volatile Loaded loaded = new Loaded(null, null, WorldBlacklistConfig.fromPatterns(List.of()), null);

  public MikuConfig(Plugin plugin) {
    this.plugin = plugin;
    this.logger = plugin.getLogger();
  }

  /**
   * 加载（或重新加载）三份配置。加载失败时保留上一份有效值，不抛异常。
   *
   * <p><b>为什么解析必须包 try/catch(Throwable)</b>：本方法由 {@code MikuXrayNet.onLoad()} 调用，
   * 一旦解析抛异常冒泡上去，服务端会把插件整体禁用（连带宽/反矿透都一起停）。因此三份配置各自
   * 兜底：解析成功则替换，失败则保留上一份有效值（首次加载即失败则回落到内置默认），
   * 保证 {@link #antiXray()} / {@link #bandwidth()} 永远非 {@code null}。
   */
  public synchronized void load() {
    Loaded previous = loaded;
    StringJoiner notes = new StringJoiner("；");
    AntiXrayConfig loadedAntiXray = loadFile(ANTI_XRAY_FILE, AntiXrayConfig::from,
        previous.antiXray(), antiXrayFallbackWarned, notes);
    BandwidthConfig loadedBandwidth = loadFile(BANDWIDTH_FILE, BandwidthConfig::from,
        previous.bandwidth(), bandwidthFallbackWarned, notes);
    WorldBlacklistConfig loadedBlacklist = loadFile(BLACKLIST_FILE, WorldBlacklistConfig::from,
        previous.blacklist(), blacklistFallbackWarned, notes);
    Loaded next = new Loaded(loadedAntiXray, loadedBandwidth, loadedBlacklist,
        notes.length() == 0 ? null : notes.toString());

    // 封包线程还会独立读取静态名单。先更新名单，保证读到新配置后再查名单时不会读到旧名单。
    WorldBlacklistConfig.publish(next.blacklist());
    loaded = next;

    // 常规加载结果一律 FINE（默认不可见）：开服日志只保留插件的「已启用」一行。
    // 需要核对各项生效值时看 /mikuxraynet status 或 dump；解析失败仍会打 WARNING（下方 warnFallbackOnce）。
    if (loadedAntiXray.enabled()) {
      logger.fine("反矿透配置已加载（按维度分段）：" + dimensionSummary(loadedAntiXray));
    } else {
      logger.fine("反矿透配置已加载：功能处于关闭状态");
    }
    // 世界黑名单（优先级最高）：只在配置了名单时打一行 FINE（空名单是默认状态，无需刷屏）
    if (!loadedBlacklist.isEmpty()) {
      logger.fine("世界黑名单：" + loadedBlacklist.patterns().size() + " 项 "
          + loadedBlacklist.patterns() + "（名单内世界同时不使用反矿透与带宽优化）");
    }
    // 缺 dimensions 段（旧版 worlds / 顶层 obfuscation 结构）时用内置默认运行并一次性提示
    loadedAntiXray.warnIfDimensionsMissing(logger, dimensionsWarned);
    // 配置项低于安全下限（视锥两键、磁盘缓存过期时间）或高于安全上限（邻近距离、邻块/改写缓存容量）时
    // 按下限/上限生效并一次性提示
    loadedAntiXray.warnIfConfigAdjusted(logger, floorWarned);
    // tag(...) 展开失败的条目已按「忽略」处理（不猜成员），这里提示管理员改正
    if (!loadedAntiXray.unresolvedTags().isEmpty()) {
      logger.warning("配置里的 tag(...) 无法识别（不在内置 tag 映射表中），对应条目已忽略："
          + loadedAntiXray.unresolvedTags());
    }
    // 配置项超过安全上限（失控值）时按上限生效并一次性提示，绝不静默改用户配置
    loadedBandwidth.warnIfClampApplied(logger, bandwidthClampWarned);
    logger.fine("带宽配置已加载：总开关 " + (loadedBandwidth.enabled() ? "开启" : "关闭"));
  }

  /** 各维度一句话摘要（主/地狱/末地的启用状态、隐藏项数与伪装方块数）。 */
  private static String dimensionSummary(AntiXrayConfig config) {
    StringBuilder sb = new StringBuilder();
    for (AntiXrayConfig.Dimension dimension : AntiXrayConfig.Dimension.values()) {
      if (!sb.isEmpty()) {
        sb.append("｜");
      }
      AntiXrayConfig.EffectiveObfuscation effective = config.dimensionEffective(dimension);
      sb.append(dimension.label());
      if (!config.dimensionEnabled(dimension)) {
        sb.append(" 未启用");
        continue;
      }
      sb.append(" 目标 ").append(effective.hideBlocks().size()).append(" 种 / 伪装 ")
          .append(effective.replacementWeights().size()).append(" 种 / 模式 ").append(effective.mode());
    }
    return sb.toString();
  }

  public AntiXrayConfig antiXray() {
    return loaded.antiXray();
  }

  public BandwidthConfig bandwidth() {
    return loaded.bandwidth();
  }

  /** 世界黑名单（独立配置 {@code blacklist.yml}）：对反矿透与带宽优化同时生效。 */
  public WorldBlacklistConfig blacklist() {
    return loaded.blacklist();
  }

  /**
   * 最近一次 {@link #load()} 中发生的「解析失败后回退」说明（{@code null} = 所有文件都正常解析）。
   *
   * <p>供重载回显使用。解析失败且沿用旧值时若仍只打
   * 「指纹未变化 + 已热生效」，管理员会误以为刚修改的文件已生效，实际改动被整份忽略。
   */
  public String fallbackNote() {
    return loaded.fallbackNote();
  }

  /**
   * 每个文件独立回退。首次加载时反矿透和带宽用空配置解析内置默认值，黑名单已有空名单兜底。
   * 日志每个文件只告警一次，重载回显则每次按读取顺序收集本轮所有失败。
   */
  private <T> T loadFile(String fileName, Function<YamlConfiguration, T> parser, T previous,
      AtomicBoolean warned, StringJoiner notes) {
    try {
      return parser.apply(read(fileName));
    } catch (Throwable throwable) {
      String detail = previous == null ? "已改用内置默认配置" : "已保留上一份配置";
      warnFallbackOnce(warned, fileName, detail, throwable);
      notes.add(fileName + " 解析失败，" + detail);
      return previous == null ? parser.apply(new YamlConfiguration()) : previous;
    }
  }

  /**
   * 配置解析失败的一次性中文提示（每个文件只打印一次，说明保留策略与后果）。
   *
   * <p><b>为什么对 {@code StackOverflowError} 只打一行、不倾倒堆栈</b>：YAML 锚点/别名形成自引用循环时，
   * {@code YamlConfiguration.fromNodeTree} 会递归到把栈打穿（数千层同帧），这份堆栈对定位毫无帮助，
   * 却会淹没控制台（CI 的 -Strict 日志达 4000+ 行）。这类失败给出「文件 + 递归结构」即可定位；其它异常
   * 仍带完整堆栈（可用）。注意：这**不改变**任何回退语义（仍保留上一份 / 回落内置默认），只改日志形态。
   */
  private void warnFallbackOnce(AtomicBoolean gate, String fileName, String detail, Throwable cause) {
    if (!gate.compareAndSet(false, true)) {
      return;
    }
    String message = "配置文件 " + fileName + " 解析失败，" + detail
        + "（本次按该策略继续运行，不会因此禁用插件）。请检查该文件内容后重载。";
    if (cause instanceof StackOverflowError) {
      // 自引用别名（&x / *x）造成的栈溢出：堆栈数千层且无定位价值，只给结论
      logger.warning(message + "（原因：文件里的 YAML 锚点/别名形成自引用循环，解析递归过深导致栈溢出）");
      return;
    }
    logger.log(Level.WARNING, message, cause);
  }

  /**
   * 读取并解析某份配置。
   *
   * <p><b>为什么用 {@code loadFromString} 而不是 {@code loadConfiguration(File)}</b>：
   * {@code loadConfiguration} 对<b>坏 YAML</b> 不抛异常——它把解析错误转成一条日志后返回<b>空配置</b>，
   * 于是「解析失败保留上一份」的外层 catch 永不触发，改坏文件会<b>静默回落全默认</b>。
   * 改为读文本 + {@code loadFromString} 后，坏 YAML 会抛 {@link InvalidConfigurationException}，
   * 真正走到「保留上一份 + 一次性 WARN」的兜底分支。
   *
   * @throws IOException 读取文件失败
   * @throws InvalidConfigurationException YAML 结构非法（由调用方兜底为「保留上一份」）
   */
  private YamlConfiguration read(String fileName)
      throws IOException, InvalidConfigurationException {
    File file = new File(plugin.getDataFolder(), fileName);
    if (!file.isFile()) {
      // 只在文件不存在时复制资源，注释随资源文件一并落盘
      plugin.saveResource(fileName, false);
    }

    String content = Files.readString(file.toPath(), StandardCharsets.UTF_8);
    YamlConfiguration configuration = new YamlConfiguration();
    // 坏 YAML 会在此抛出 InvalidConfigurationException（而非静默返回空配置）
    configuration.loadFromString(content);
    if (configuration.getKeys(false).isEmpty()) {
      logger.warning("配置文件 " + fileName + " 为空或无法解析，将使用内置默认值");
    }
    return configuration;
  }
}
