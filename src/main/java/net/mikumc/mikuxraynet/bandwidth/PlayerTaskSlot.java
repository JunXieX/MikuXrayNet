package net.mikumc.mikuxraynet.bandwidth;

import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.util.UUID;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.bukkit.plugin.Plugin;

/**
 * 一个玩家的一次周期任务登记。先占位，再向占位时捕获的调度器申请句柄。
 * 调度期间发生退役、换人或退出时，只能取消迟到的句柄，不能重新写表覆盖下一任。
 */
class PlayerTaskSlot {
  private final EntityScheduler owner;
  private final Consumer<ScheduledTask> cancelHandle;
  private volatile ScheduledTask handle;
  volatile boolean retired;

  PlayerTaskSlot(EntityScheduler owner, Consumer<ScheduledTask> cancelHandle) {
    this.owner = owner;
    this.cancelHandle = cancelHandle;
  }

  final boolean isLive(EntityScheduler current) {
    return owner == current && !isCancelled();
  }

  final boolean isCancelled() {
    ScheduledTask task = handle;
    // 登记中尚无句柄，同一调度器的重复事件仍应复用这一条。
    return retired || (task != null && task.isCancelled());
  }

  /** 只替换调用方已经检查过的登记。旧任务自行退役时，空位也可以接管。 */
  static <S extends PlayerTaskSlot> boolean reserve(ConcurrentMap<UUID, S> tasks, UUID playerId,
      S previous, S next) {
    S chosen = tasks.compute(playerId, (id, current) ->
        current == null || current == previous ? next : current);
    if (chosen != next) {
      return false;
    }
    if (previous != null) {
      previous.cancel();
    }
    return true;
  }

  /** 调度、注销和取消都在表锁外。登记失败与自然退役共用同一个按身份摘除的回调。 */
  final boolean start(Plugin plugin, long period, Runnable tick, Runnable onRetired,
      BooleanSupplier stillActive) {
    ScheduledTask scheduled = Schedulers.repeatOnScheduler(plugin, owner, period, period, () -> {
      if (!retired) {
        tick.run();
      }
    }, onRetired);
    if (scheduled != null && stillActive.getAsBoolean()) {
      synchronized (this) {
        if (!retired) {
          handle = scheduled;
          return true;
        }
      }
    }
    if (!retired) {
      onRetired.run();
    }
    if (scheduled != null) {
      cancelHandle.accept(scheduled);
    }
    return false;
  }

  /** 先关闭回调，再移交取消责任。尚未返回的句柄由 start 收回。 */
  final void cancel() {
    ScheduledTask task;
    synchronized (this) {
      retired = true;
      task = handle;
      handle = null;
    }
    if (task != null) {
      cancelHandle.accept(task);
    }
  }
}
