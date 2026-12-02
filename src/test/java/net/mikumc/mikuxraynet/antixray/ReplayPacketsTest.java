package net.mikumc.mikuxraynet.antixray;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.comphenix.protocol.events.ConnectionSide;
import com.comphenix.protocol.events.NetworkMarker;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * 补发身份标记的行为（离线，无服务端、无 NMS）。
 *
 * <p>身份不是一个全局表，而是<b>随包走的 {@link NetworkMarker} 子类</b>：发送时交给
 * {@code sendServerPacket(player, packet, marker, true)}，ProtocolLib 把它存进以包对象为弱键的
 * {@code savedMarkers}，并在出站事件上挂回同一个实例。因此本测试钉的是四条性质：
 * <ol>
 *   <li><b>只认标记类型</b>：普通 marker 一律不是补发（真实变更绝不被吞）；</li>
 *   <li><b>判定不消费</b>：多个观察分支（HIGHEST / 合并器 / MONITOR）以任意顺序重复查都得到同一答案；</li>
 *   <li><b>没有容量/时限</b>：在途包再多、停留再久也不会被「淘汰后误认」；</li>
 *   <li><b>无共享状态</b>：并发创建/查询互不干扰，也不存在低流量后仍要进全局锁的问题。</li>
 * </ol>
 */
class ReplayPacketsTest {

  @Test
  void onlyReplayMarkersAreRecognized() {
    NetworkMarker replay = ReplayPackets.marker(null);
    NetworkMarker plain = new NetworkMarker(ConnectionSide.SERVER_SIDE, null);

    assertTrue(ReplayPackets.isReplayMarker(replay));
    assertFalse(ReplayPackets.isReplayMarker(plain),
        "普通标记（真实世界变更）绝不能被认成补发回声");
    assertFalse(ReplayPackets.isReplayMarker(null));
    assertFalse(ReplayPackets.isReplay(null), "null 事件安全返回 false");
  }

  @Test
  void judgementIsNonConsumingForOutOfOrderObservers() {
    NetworkMarker replay = ReplayPackets.marker(null);

    // 同一事件会被 HIGHEST 观察者、合并器、MONITOR 依次（顺序不保证）看到：
    // 判定必须每次都返回 true，不能像「按坐标消费一次」的回显记号那样被先到者吃掉。
    for (int i = 0; i < 5; i++) {
      assertTrue(ReplayPackets.isReplayMarker(replay), "第 " + (i + 1) + " 次判定必须仍为补发");
    }
  }

  @Test
  void realChangeOnSameCoordinateKeepsItsOwnIdentity() {
    // 同一坐标在补发前后各可能有一次真实变更：它们各带各的（或没有）标记，互不影响。
    NetworkMarker replay = ReplayPackets.marker(null);
    NetworkMarker realBefore = new NetworkMarker(ConnectionSide.SERVER_SIDE, null);
    NetworkMarker realAfter = new NetworkMarker(ConnectionSide.SERVER_SIDE, null);

    assertFalse(ReplayPackets.isReplayMarker(realBefore), "补发之前的真实 sand→air 必须照常记账");
    assertTrue(ReplayPackets.isReplayMarker(replay));
    assertFalse(ReplayPackets.isReplayMarker(realAfter), "补发之后的真实变更同样不得被当成回声");
  }

  @Test
  void largeInFlightQueueNeverEvictsIdentity() {
    // 旧实现用「容量 256 + 5s」的全局表：在途包多或调度偏慢时会被提前移除，之后同包迟到写出就被误认成
    // 真实变更。标记随包存活后，这个失败模式在结构上不存在——这里用远超旧上限的数量直接钉住。
    int total = 10_000;
    List<NetworkMarker> markers = new ArrayList<>(total);
    for (int i = 0; i < total; i++) {
      markers.add(ReplayPackets.marker(null));
    }
    for (int i = 0; i < total; i++) {
      assertTrue(ReplayPackets.isReplayMarker(markers.get(i)), "第 " + i + " 个在途补发标记必须仍在");
    }
    assertFalse(ReplayPackets.isReplayMarker(new NetworkMarker(ConnectionSide.SERVER_SIDE, null)));
  }

  @Test
  void markersAreIndependentAcrossThreads() throws Exception {
    int threads = 8;
    int perThread = 512;
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    for (int t = 0; t < threads; t++) {
      Thread thread = new Thread(() -> {
        try {
          start.await();
          for (int i = 0; i < perThread; i++) {
            NetworkMarker replay = ReplayPackets.marker(null);
            NetworkMarker plain = new NetworkMarker(ConnectionSide.SERVER_SIDE, null);
            if (!ReplayPackets.isReplayMarker(replay)) {
              throw new IllegalStateException("补发标记在并发下丢失身份");
            }
            if (ReplayPackets.isReplayMarker(plain)) {
              throw new IllegalStateException("普通标记被误认成补发（真实变更会被吞）");
            }
          }
        } catch (Throwable throwable) {
          failure.compareAndSet(null, throwable);
        } finally {
          done.countDown();
        }
      }, "replay-marker-" + t);
      thread.setDaemon(true);
      thread.start();
    }
    start.countDown();
    done.await();
    if (failure.get() != null) {
      throw new AssertionError("并发标记/判定失败", failure.get());
    }
  }
}
