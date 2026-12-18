package net.mikumc.mikuxraynet.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link MikuConfig#load()} 的异常安全回归：解析失败绝不能让异常冒泡到 {@code onLoad}
 * （否则服务端会把插件整体禁用），且必须保留上一份有效配置。
 *
 * <p><b>为什么用「递归别名」构造畸形 yml</b>：{@code MikuConfig#read} 走 {@code loadFromString}，普通语法
 * 错误会抛 {@code InvalidConfigurationException}（属 {@code Exception}）并到达 {@code catch (Throwable)}；
 * 而本用例要覆盖更强的「{@code Error}（如 {@code StackOverflowError}，非 {@code Exception}）也会被兜住」
 * 这条分支——自引用别名 {@code a: &x / b: *x} 会让 {@code YamlConfiguration.fromNodeTree} 无限递归、
 * 抛 {@code StackOverflowError}，正合此意。
 *
 * <p><b>控制台/CI 日志里出现的那条「解析失败」WARN 是本用例的预期产物，并非配置文件坏了</b>：
 * {@link MikuConfig#warnFallbackOnce} 对 {@code StackOverflowError} 只打一行结论（不再倾倒数千层堆栈，
 * 否则会淹没日志/CI）；真实资源文件 {@code src/main/resources/antixray.yml} 与 {@code bandwidth.yml}
 * 不含任何锚点/别名，可被正常解析（由 {@code ConfigDefaultsTest} 用真实解析器逐键守门）。
 *
 * <p>用动态代理桩 {@link Plugin}（不引入新依赖），数据目录指向 {@link TempDir}，
 * 三份配置文件均预先写好，因此不会触发 {@code saveResource}。
 */
class MikuConfigTest {

  private static final Logger LOGGER = Logger.getLogger("MikuConfigTest");

  /** 畸形结构：自引用别名让 SnakeYAML 解析时递归到溢出（抛 Error，不被 loadConfiguration 吞掉）。 */
  private static final String MALFORMED = "a: &x\n  b: *x\n";

  /** 解析失败（重载）必须保留上一份有效配置，且 load() 不抛。 */
  @Test
  void malformedConfigKeepsPreviousValidValues(@TempDir Path dir) throws Exception {
    write(dir, MikuConfig.ANTI_XRAY_FILE, "enabled: false\n");
    write(dir, MikuConfig.BANDWIDTH_FILE, "enabled: false\n");
    write(dir, MikuConfig.BLACKLIST_FILE, "world-blacklist: []\n");

    MikuConfig config = new MikuConfig(plugin(dir));
    assertDoesNotThrow(config::load);
    AntiXrayConfig firstAntiXray = config.antiXray();
    BandwidthConfig firstBandwidth = config.bandwidth();
    WorldBlacklistConfig firstBlacklist = config.blacklist();
    assertNotNull(firstAntiXray);
    assertNotNull(firstBandwidth);
    assertNotNull(firstBlacklist);

    write(dir, MikuConfig.ANTI_XRAY_FILE, MALFORMED);
    write(dir, MikuConfig.BANDWIDTH_FILE, MALFORMED);
    write(dir, MikuConfig.BLACKLIST_FILE, MALFORMED);

    assertDoesNotThrow(config::load,
        "配置解析抛异常时 load() 不得冒泡：onLoad 抛出会让插件被整体禁用");
    assertSame(firstAntiXray, config.antiXray(), "反矿透解析失败必须保留上一份有效配置");
    assertSame(firstBandwidth, config.bandwidth(), "带宽解析失败必须保留上一份有效配置");
    assertSame(firstBlacklist, config.blacklist(), "黑名单解析失败必须保留上一份有效配置");
    assertEquals("antixray.yml 解析失败，已保留上一份配置；bandwidth.yml 解析失败，已保留上一份配置；"
        + "blacklist.yml 解析失败，已保留上一份配置", config.fallbackNote());
  }

  /** 首次加载即失败：回落到内置默认，绝不为 null（否则后续按 loadedAntiXray 打摘要会 NPE）。 */
  @Test
  void firstLoadFailureFallsBackToBuiltinDefaults(@TempDir Path dir) throws Exception {
    write(dir, MikuConfig.ANTI_XRAY_FILE, MALFORMED);
    write(dir, MikuConfig.BANDWIDTH_FILE, MALFORMED);
    write(dir, MikuConfig.BLACKLIST_FILE, MALFORMED);

    MikuConfig config = new MikuConfig(plugin(dir));
    assertDoesNotThrow(config::load);
    assertNotNull(config.antiXray(), "首次加载失败必须回落到内置默认（不能为 null）");
    assertNotNull(config.bandwidth(), "首次加载失败必须回落到内置默认（不能为 null）");
    assertNotNull(config.blacklist(), "首次加载失败必须回落到空白名单（不能为 null）");
    assertEquals("antixray.yml 解析失败，已改用内置默认配置；bandwidth.yml 解析失败，已改用内置默认配置；"
        + "blacklist.yml 解析失败，已保留上一份配置", config.fallbackNote());
  }

  @AfterEach
  void resetBlacklist() {
    WorldBlacklistConfig.publish(null);
  }

  @Test
  void mixedReloadKeepsLastCompleteNoteUntilPublication(@TempDir Path dir) throws Exception {
    write(dir, MikuConfig.ANTI_XRAY_FILE, "world-overrides:\n  'mine_*': {enabled: true}\n");
    write(dir, MikuConfig.BANDWIDTH_FILE, "enabled: false\n");
    write(dir, MikuConfig.BLACKLIST_FILE, "world-blacklist: ['mine_*']\n");
    // 用文件读取回调观察重载窗口，断言放在 load() 外，避免被解析兜底捕获。
    List<String> observed = new ArrayList<>();
    AtomicReference<MikuConfig> loading = new AtomicReference<>();
    MikuConfig config = new MikuConfig(plugin(dir, () -> observed.add(loading.get().fallbackNote())));
    loading.set(config);
    config.load();
    assertNull(config.fallbackNote());
    AntiXrayConfig original = config.antiXray();
    assertEquals(0, original.matchOverride("mine_1"));
    assertFalse(original.antiXrayAppliesTo("mine_1"));

    write(dir, MikuConfig.ANTI_XRAY_FILE, "invalid: [\n");
    write(dir, MikuConfig.BANDWIDTH_FILE, "invalid: [\n");
    write(dir, MikuConfig.BLACKLIST_FILE, "world-blacklist: ['hub_*']\n");
    observed.clear();
    config.load();
    assertFalse(observed.isEmpty());
    assertTrue(observed.stream().allMatch(Objects::isNull), "读取期间不能提前暴露部分失败说明");
    String failures = "antixray.yml 解析失败，已保留上一份配置；bandwidth.yml 解析失败，已保留上一份配置";
    assertEquals(failures, config.fallbackNote());
    assertSame(original, config.antiXray());
    assertFalse(config.bandwidth().enabled());
    assertSame(config.blacklist(), WorldBlacklistConfig.current());
    assertTrue(original.antiXrayAppliesTo("mine_1"), "已缓存的覆盖段也必须看到新黑名单");
    assertFalse(original.antiXrayAppliesTo("hub_1"));

    write(dir, MikuConfig.ANTI_XRAY_FILE, "world-overrides:\n  'mine_*': {enabled: false}\n");
    write(dir, MikuConfig.BANDWIDTH_FILE, "enabled: true\n");
    observed.clear();
    config.load();
    assertFalse(observed.isEmpty());
    assertTrue(observed.stream().allMatch(failures::equals), "新一轮发布前应保留上一轮完整说明");
    assertNull(config.fallbackNote());
    assertTrue(config.bandwidth().enabled());
    assertFalse(config.antiXray().antiXrayAppliesTo("mine_1"));
    assertTrue(original.antiXrayAppliesTo("mine_1"), "旧实例的索引不随新配置变化");
  }

  private static void write(Path dir, String name, String content) throws Exception {
    Files.writeString(dir.resolve(name), content);
  }

  private static Plugin plugin(Path dir) {
    return plugin(dir, () -> {});
  }

  private static Plugin plugin(Path dir, Runnable onRead) {
    return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
        new Class<?>[] {Plugin.class}, new InvocationHandler() {
          @Override
          public Object invoke(Object proxy, Method method, Object[] args) {
            return switch (method.getName()) {
              case "getDataFolder" -> {
                onRead.run();
                yield dir.toFile();
              }
              case "getLogger" -> LOGGER;
              case "toString" -> "PluginStub";
              case "hashCode" -> System.identityHashCode(proxy);
              case "equals" -> proxy == args[0];
              default -> null;
            };
          }
        });
  }
}
