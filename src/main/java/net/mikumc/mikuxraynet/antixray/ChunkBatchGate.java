package net.mikumc.mikuxraynet.antixray;

import java.util.Objects;

/** 批次结束包等最后一个区块放行。超时可以先于结束包登记。 */
public final class ChunkBatchGate {

  private int pending;
  private boolean finished;
  private boolean forced;
  private Runnable release;

  public synchronized void chunkStarted() {
    if (!finished) {
      pending++;
    }
  }

  public void chunkDone() {
    Runnable action;
    synchronized (this) {
      if (pending == 0 || --pending > 0) {
        return;
      }
      action = takeRelease();
    }
    run(action);
  }

  public void finish(Runnable releaseAction) {
    Objects.requireNonNull(releaseAction);
    synchronized (this) {
      if (finished) {
        return;
      }
      finished = true;
      if (!forced && pending > 0) {
        release = releaseAction;
        return;
      }
    }
    releaseAction.run();
  }

  public void forceRelease() {
    Runnable action;
    synchronized (this) {
      forced = true;
      action = takeRelease();
    }
    run(action);
  }

  // 锁内移交并断开封包引用。ProtocolLib 回调可能重入，必须在锁外执行。
  private Runnable takeRelease() {
    Runnable action = release;
    release = null;
    return action;
  }

  private static void run(Runnable action) {
    if (action != null) {
      action.run();
    }
  }
}
