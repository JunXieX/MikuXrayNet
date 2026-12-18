package net.mikumc.mikuxraynet.antixray;

import java.util.LinkedHashMap;

/**
 * 一个玩家在一个世界的区块交付队列。封包线程只入队，玩家线程每 tick 至多取一轮。
 * 扫描中的列仍占用队列名额，读世界与发送均在锁外完成。
 */
final class ProximityChunkQueue {

  static final int CAPACITY = 256;

  /** 每次重新下发都替换游标实例，即使新旧游标的值相同。 */
  record Cursor(ChunkKey key, int nextLocal) {
  }

  private final String worldName;
  private final LinkedHashMap<ChunkKey, Cursor> columns = new LinkedHashMap<>();
  private boolean scheduled;

  ProximityChunkQueue(String worldName) {
    this.worldName = worldName;
  }

  String worldName() {
    return worldName;
  }

  /** 返回 true 的调用方负责调度。满队时仍须重置已在队中的列，新列交给周期巡检。 */
  synchronized boolean offer(int chunkX, int chunkZ) {
    ChunkKey key = new ChunkKey(worldName, chunkX, chunkZ);
    if (columns.size() < CAPACITY || columns.containsKey(key)) {
      columns.putLast(key, new Cursor(key, 0));
    }
    if (scheduled) {
      return false;
    }
    scheduled = true;
    return true;
  }

  synchronized int size() {
    return columns.size();
  }

  /** 仅单个消费者调用。每轮最多处理开始时的列数，未完成的列排到队尾。 */
  synchronized Cursor first() {
    return columns.firstEntry().getValue();
  }

  /** 只提交本次取出的游标。扫描时若区块已重发，旧进度与旧完成通知都失效。 */
  synchronized void advance(Cursor cursor, int nextLocal, int length) {
    ChunkKey key = cursor.key();
    if (columns.get(key) != cursor) {
      return;
    }
    if (nextLocal >= length) {
      columns.remove(key);
    } else {
      columns.putLast(key, new Cursor(key, nextLocal));
    }
  }

  /** 扫描期间保持调度权，避免并发入队重复投递。判空与归还调度权须原子完成。 */
  synchronized boolean finishPass() {
    scheduled = !columns.isEmpty();
    return scheduled;
  }

  synchronized void schedulingRejected() {
    scheduled = false;
  }
}
