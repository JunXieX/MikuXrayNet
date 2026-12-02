package net.mikumc.mikuxraynet.antixray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 纠正器注册/注销序列的<b>行为</b>回归：用假注册器跑真实的分支，不需要服务端也不需要 ProtocolLib。
 *
 * <p>覆盖独审点名的两条：①「注册一半失败必须逆序清理，不留 PacketAdapter」；②「注销时任何一步失败都不得
 * 中断下一步」。这两条写在 {@code try/catch} 里只能靠人眼保证，所以把顺序抽成了可注入的 {@code Registrar}。
 */
class AirCorrectionLifecycleTest {

  @Test
  void successfulRegistrationAddsPacketListenerThenQuitListener() {
    Recording registrar = new Recording();
    assertTrue(DigAirCorrector.register(registrar));
    assertEquals(List.of("add", "registerQuit"), registrar.events);
    assertTrue(registrar.warnings.isEmpty());
  }

  @Test
  void quitListenerFailureRollsBackThePacketListener() {
    Recording registrar = new Recording();
    registrar.failOnRegisterQuit = new IllegalStateException("event bus down");
    assertFalse(DigAirCorrector.register(registrar), "退出监听失败必须整体失败");
    assertEquals(List.of("add", "registerQuit", "remove"), registrar.events,
        "必须逆序撤掉已注册的包监听，否则留下一个永远不生效的 PacketAdapter");
    assertEquals(1, registrar.warnings.size(), "失败本身一条 WARNING");
  }

  @Test
  void rollbackFailureIsReported() {
    Recording registrar = new Recording();
    registrar.failOnRegisterQuit = new IllegalStateException("bus down");
    registrar.failOnRemove = new IllegalStateException("still down");
    assertFalse(DigAirCorrector.register(registrar));
    assertEquals(List.of("add", "registerQuit", "remove"), registrar.events);
    assertEquals(2, registrar.warnings.size(), "回滚也失败时必须额外报一条（需重启才能彻底清除）");
  }

  @Test
  void packetListenerFailureSkipsQuitListener() {
    Recording registrar = new Recording();
    registrar.failOnAdd = new IllegalStateException("protocol manager closed");
    assertFalse(DigAirCorrector.register(registrar));
    assertEquals(List.of("add"), registrar.events, "包监听都没挂上，不能再去挂退出监听");
    assertEquals(1, registrar.warnings.size());
  }

  @Test
  void unregisterStopsBothEvenIfTheFirstThrows() {
    Recording registrar = new Recording();
    registrar.failOnRemove = new IllegalStateException("already gone");
    DigAirCorrector.unregister(registrar);
    assertEquals(List.of("remove", "unregisterQuit"), registrar.events,
        "第一步失败不得中断第二步（停用路径不能半途而废）");
    assertEquals(1, registrar.warnings.size());
  }

  /** 假注册器：只记录顺序与注入的失败，不碰 ProtocolLib / Bukkit。 */
  private static final class Recording implements DigAirCorrector.Registrar {

    final List<String> events = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();
    RuntimeException failOnAdd;
    RuntimeException failOnRemove;
    RuntimeException failOnRegisterQuit;

    @Override
    public void addPacketListener() {
      events.add("add");
      if (failOnAdd != null) {
        throw failOnAdd;
      }
    }

    @Override
    public void removePacketListener() {
      events.add("remove");
      if (failOnRemove != null) {
        throw failOnRemove;
      }
    }

    @Override
    public void registerQuitListener() {
      events.add("registerQuit");
      if (failOnRegisterQuit != null) {
        throw failOnRegisterQuit;
      }
    }

    @Override
    public void unregisterQuitListener() {
      events.add("unregisterQuit");
    }

    @Override
    public void warn(String message) {
      warnings.add(message);
    }
  }
}