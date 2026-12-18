package net.mikumc.mikuxraynet.antixray;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import net.mikumc.mikuxraynet.concurrency.RewriteTask;

/** 区域调度器与工作池之间的在途任务。只有成功摘走登记的回调可以读取世界。 */
final class PendingCaptures implements AutoCloseable {

  private final ConcurrentHashMap<RewriteTask, Future<?>> timers = new ConcurrentHashMap<>();
  private volatile boolean closed;

  boolean register(RewriteTask task, Future<?> timer) {
    timers.put(task, timer);
    // 看门狗可能先于登记触发。停服也可能已经完成遍历。
    if (closed || !task.isOpen()) {
      cancel(task);
      return false;
    }
    return true;
  }

  boolean claim(RewriteTask task) {
    return timers.remove(task) != null && task.isOpen();
  }

  void timedOut(RewriteTask task) {
    timers.remove(task);
  }

  void invalidateWorld(String worldName) {
    if (worldName != null) {
      for (RewriteTask task : timers.keySet()) {
        if (worldName.equals(task.worldName())) {
          cancel(task);
        }
      }
    }
  }

  @Override
  public void close() {
    closed = true;
    for (RewriteTask task : timers.keySet()) {
      cancel(task);
    }
  }

  private void cancel(RewriteTask task) {
    Future<?> timer = timers.remove(task);
    if (timer != null) {
      try {
        task.releaseOnTimeout();
      } finally {
        timer.cancel(false);
      }
    }
  }
}
