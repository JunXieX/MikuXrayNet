package net.mikumc.mikuxraynet.antixray;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** 每个接收者的在途区块变更。只保留坐标；状态在区块写出后由拥有区块的线程读取。 */
public final class ChunkChangeJournal {

  private static final int MAX_COLUMNS = 256;
  private static final int MAX_SECTIONS = 256;
  private static final int MAX_DIRTY_SECTIONS_PER_RECEIVER = 1024;
  private static final long EXPIRY_NANOS = TimeUnit.SECONDS.toNanos(35);

  record Column(String world, int x, int z, long generation) {
    Column(String world, int x, int z) {
      this(world, x, z, 0L);
    }
  }

  private record ColumnKey(String world, int x, int z) {
  }

  private static ColumnKey key(Column column) {
    return new ColumnKey(column.world(), column.x(), column.z());
  }

  static final class Receiver {
    private final LinkedHashMap<ColumnKey, Ticket> columns = new LinkedHashMap<>();
    private final LinkedHashSet<Ticket> ready = new LinkedHashSet<>();
    private boolean draining;
    private int dirtySections;
    private long generation;
  }

  /** 位图与修订号同寿命。只有一个脏格时复用 latestRevision，第二格起按需分配 64 格一页。 */
  private static final class DirtySection {
    private final BitSet cells = new BitSet(4096);
    private long[][] revisions;
    private long latestRevision;

    void set(int bit, long revision) {
      if (revisions == null && !cells.isEmpty() && !cells.get(bit)) {
        revisions = new long[64][];
        store(cells.nextSetBit(0), latestRevision);
      }
      if (revisions != null) {
        store(bit, revision);
      }
      cells.set(bit);
      latestRevision = revision;
    }

    private void store(int bit, long revision) {
      int page = bit >>> 6;
      if (revisions[page] == null) {
        revisions[page] = new long[64];
      }
      revisions[page][bit & 63] = revision;
    }

    long revision(int bit) {
      return revisions == null ? latestRevision : revisions[bit >>> 6][bit & 63];
    }

    boolean matches(int bit, long expected) {
      return cells.get(bit) && revision(bit) == expected;
    }

    /** 屏障前整段都没有再写过时，直接丢弃整段，避免逐格复制或清位。 */
    boolean discardThrough(long barrier) {
      if (latestRevision <= barrier) {
        return true;
      }
      for (int bit = cells.nextSetBit(0); bit >= 0; bit = cells.nextSetBit(bit + 1)) {
        if (revision(bit) <= barrier) {
          cells.clear(bit);
        }
      }
      return cells.isEmpty();
    }
  }

  static final class Ticket {
    final Receiver receiver;
    final Column column;
    private final long started = System.nanoTime();
    private TreeMap<Integer, DirtySection> dirty;
    private boolean written;
    private boolean truncated;
    private long revision;
    private long captureRevision;
    private boolean evicted;
    private boolean wholeColumnRefresh;
    private long refreshRevision;
    private long truncatedRevision;
    int retries;
    int regionFailures;

    private Ticket(Receiver receiver, Column column) {
      this.receiver = receiver;
      this.column = column;
    }
  }

  record Written(boolean current, boolean dirty, boolean schedule, boolean truncated) {
    private static final Written STALE = new Written(false, false, false, false);
  }

  private final ConcurrentHashMap<UUID, Receiver> recipients = new ConcurrentHashMap<>();
  private final int maxDirtySections;
  private final CoverageLoss onEvicted;

  @FunctionalInterface
  interface CoverageLoss {
    void onCoverageLost(UUID player, Column column);
  }

  public ChunkChangeJournal() {
    this(MAX_DIRTY_SECTIONS_PER_RECEIVER, () -> { });
  }

  ChunkChangeJournal(Runnable onEvicted) {
    this(MAX_DIRTY_SECTIONS_PER_RECEIVER, onEvicted);
  }

  ChunkChangeJournal(CoverageLoss onEvicted) {
    this(MAX_DIRTY_SECTIONS_PER_RECEIVER, onEvicted);
  }

  ChunkChangeJournal(int maxDirtySections, Runnable onEvicted) {
    this(maxDirtySections, (player, column) -> onEvicted.run());
  }

  ChunkChangeJournal(int maxDirtySections, CoverageLoss onEvicted) {
    this.maxDirtySections = maxDirtySections;
    this.onEvicted = onEvicted;
  }

  Ticket open(UUID player, String world, int x, int z) {
    return open(player, world, x, z, 0L);
  }

  Ticket open(UUID player, String world, int x, int z, long generation) {
    Receiver receiver = recipients.computeIfAbsent(player, ignored -> new Receiver());
    Column column = new Column(world, x, z, generation);
    Ticket next = new Ticket(receiver, column);
    List<Column> evicted = null;
    synchronized (receiver) {
      // PlayerWorldIndex 的正代次单调递增。旧快照迟到时返回未挂入的票，保留新会话的当前列。
      if (generation > 0L) {
        if (generation < receiver.generation) {
          return next;
        }
        receiver.generation = generation;
      }
      Ticket previous = receiver.columns.remove(key(column));
      if (previous != null) {
        receiver.ready.remove(previous);
        if (previous.column.generation() != column.generation()) {
          // 同名换世界/重登只按坐标找到旧票，但绝不继承上一会话的脏格。
          releaseDirty(previous);
          previous.truncated = false;
          receiver.draining = false;
        } else {
          // 刷新产生的快照只覆盖屏障前的变化，普通快照继承全部未确认格。直接移交段，不复制。
          if (previous.wholeColumnRefresh) {
            discardCovered(previous);
          }
          next.dirty = previous.dirty;
          next.revision = previous.revision;
          next.truncated = previous.truncated;
          next.truncatedRevision = previous.truncatedRevision;
          previous.dirty = null;
          previous.truncated = false;
        }
      }
      while (!receiver.columns.isEmpty()) {
        Ticket head = receiver.columns.firstEntry().getValue();
        if (receiver.columns.size() < MAX_COLUMNS && next.started - head.started < EXPIRY_NANOS) {
          break;
        }
        if (hasDirty(head) || head.truncated) {
          if (evicted == null) {
            evicted = new ArrayList<>();
          }
          evicted.add(head.column);
          head.evicted = true;
        }
        remove(head);
      }
      receiver.columns.put(key(column), next);
    }
    if (evicted != null) {
      // 调度与整列刷新一律在 journal 锁外，Paper 上区域回调可能立即执行。
      for (Column lost : evicted) {
        onEvicted.onCoverageLost(player, lost);
      }
    }
    return next;
  }

  boolean isWatching(UUID player, String world, int x, int z) {
    Receiver receiver = recipients.get(player);
    if (receiver == null) {
      return false;
    }
    synchronized (receiver) {
      if (receiver.columns.isEmpty()) {
        return false;
      }
      Ticket ticket = receiver.columns.get(new ColumnKey(world, x, z));
      return ticket != null;
    }
  }

  void record(UUID player, String world, int x, int y, int z) {
    Receiver receiver = recipients.get(player);
    if (receiver != null) {
      synchronized (receiver) {
        if (!receiver.columns.isEmpty()) {
          set(receiver.columns.get(new ColumnKey(world, x >> 4, z >> 4)), x, y, z);
        }
      }
    }
  }

  /** 多格更新总在同一个区块段内，只取一次锁。 */
  void recordSection(UUID player, String world, int[] coordinates, int count) {
    Receiver receiver = recipients.get(player);
    if (receiver != null && count > 0) {
      synchronized (receiver) {
        if (receiver.columns.isEmpty()) {
          return;
        }
        Ticket ticket = receiver.columns.get(new ColumnKey(world, coordinates[0] >> 4, coordinates[2] >> 4));
        if (ticket == null) {
          return;
        }
        for (int i = 0; i < count; i++) {
          set(ticket, coordinates[i * 3], coordinates[i * 3 + 1], coordinates[i * 3 + 2]);
        }
      }
    }
  }

  private static int bit(int x, int y, int z) {
    return ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
  }

  private void set(Ticket ticket, int x, int y, int z) {
    if (ticket == null) {
      return;
    }
    int section = y >> 4;
    DirtySection dirty = ticket.dirty == null ? null : ticket.dirty.get(section);
    if (dirty == null) {
      if (ticket.receiver.dirtySections >= maxDirtySections
          || (ticket.dirty != null && ticket.dirty.size() >= MAX_SECTIONS)) {
        ticket.truncated = true;
        ticket.truncatedRevision = ++ticket.revision;
        return;
      }
      if (ticket.dirty == null) {
        ticket.dirty = new TreeMap<>();
      }
      dirty = new DirtySection();
      ticket.dirty.put(section, dirty);
      ticket.receiver.dirtySections++;
    }
    dirty.set(bit(x, y, z), ++ticket.revision);
  }

  /** 只有出站写回调才能封存快照；改写任务声明 ready 并不是这个时点。 */
  Written written(UUID player, Ticket ticket) {
    Receiver receiver = ticket.receiver;
    synchronized (receiver) {
      if (recipients.get(player) != receiver || !current(ticket) || ticket.written) {
        return Written.STALE;
      }
      ticket.written = true;
      if (!hasDirty(ticket) && !ticket.truncated) {
        remove(ticket);
        return new Written(true, false, false, false);
      }
      // 截断即使没有任何可枚举脏格也必须保持 ready，直到整列刷新已提交。
      receiver.ready.add(ticket);
      if (receiver.draining) {
        return new Written(true, true, false, ticket.truncated);
      }
      receiver.draining = true;
      return new Written(true, true, true, ticket.truncated);
    }
  }

  /**
   * 该 ticket 是否还有未补发的格子（只用于「覆盖丢失」归因，不参与任何放行判定）。
   *
   * <p>调用点都在「确认已到、但这一列已经补不出去」的少数路径上，锁内只有一次布尔读，不进逐格循环。
   */
  boolean hasPending(Ticket ticket) {
    synchronized (ticket.receiver) {
      return hasDirty(ticket) || ticket.truncated;
    }
  }

  boolean isTruncated(Ticket ticket) {
    synchronized (ticket.receiver) {
      return ticket.truncated;
    }
  }

  boolean wasEvicted(Ticket ticket) {
    synchronized (ticket.receiver) {
      return ticket.evicted;
    }
  }

  void prepareWholeColumnRefresh(Ticket ticket) {
    synchronized (ticket.receiver) {
      if (current(ticket)) {
        ticket.wholeColumnRefresh = true;
        ticket.refreshRevision = ticket.revision;
      }
    }
  }

  Ticket prepareWholeColumnRefresh(UUID player, Column column) {
    Receiver receiver = recipients.get(player);
    if (receiver == null) {
      return null;
    }
    synchronized (receiver) {
      Ticket ticket = receiver.columns.get(key(column));
      if (ticket == null || ticket.column.generation() != column.generation()) {
        return null;
      }
      ticket.wholeColumnRefresh = true;
      ticket.refreshRevision = ticket.revision;
      return ticket;
    }
  }

  void completeEvictedRefresh(Ticket ticket) {
    if (ticket == null) {
      return;
    }
    synchronized (ticket.receiver) {
      if (current(ticket)) {
        // 没有自-trigger 新包时保留原票的正常 written/replay 权利；旧包迟到仍能收敛。
        ticket.wholeColumnRefresh = false;
      }
    }
  }

  void cancelWholeColumnRefresh(Ticket ticket) {
    if (ticket == null) {
      return;
    }
    synchronized (ticket.receiver) {
      ticket.wholeColumnRefresh = false;
    }
  }

  boolean owns(UUID player, Receiver receiver) {
    return recipients.get(player) == receiver;
  }

  boolean isCurrent(UUID player, Ticket ticket) {
    Receiver receiver = ticket.receiver;
    synchronized (receiver) {
      return recipients.get(player) == receiver && current(ticket);
    }
  }

  Ticket poll(Receiver receiver) {
    synchronized (receiver) {
      java.util.Iterator<Ticket> iterator = receiver.ready.iterator();
      if (!iterator.hasNext()) {
        return null;
      }
      Ticket next = iterator.next();
      iterator.remove();
      return next;
    }
  }

  /** 调度失败时只读快照；票仍留在 ready，由整列刷新逐项收账。 */
  List<Ticket> ready(Receiver receiver) {
    synchronized (receiver) {
      return receiver.ready.isEmpty() ? List.of() : new ArrayList<>(receiver.ready);
    }
  }

  /** 读出下一批坐标，保留余下的位，避免大批变化在同一个 tick 集中读世界。 */
  int take(Ticket ticket, int max, int[] out) {
    return take(ticket, max, out, null);
  }

  int take(Ticket ticket, int max, int[] out, long[] expectedRevisions) {
    synchronized (ticket.receiver) {
      if (!current(ticket) || !ticket.written || !hasDirty(ticket)) {
        return 0;
      }
      ticket.captureRevision = ticket.revision;
      int count = 0;
      for (var section : ticket.dirty.entrySet()) {
        if (count >= max) {
          break;
        }
        DirtySection dirty = section.getValue();
        BitSet cells = dirty.cells;
        for (int bit = cells.nextSetBit(0); bit >= 0 && count < max; bit = cells.nextSetBit(bit + 1)) {
          out[count * 3] = (ticket.column.x() << 4) | (bit & 15);
          out[count * 3 + 1] = (section.getKey() << 4) | ((bit >>> 8) & 15);
          out[count * 3 + 2] = (ticket.column.z() << 4) | ((bit >>> 4) & 15);
          if (expectedRevisions != null) {
            expectedRevisions[count] = dirty.revision(bit);
          }
          count++;
        }
      }
      return count;
    }
  }

  long captureRevision(Ticket ticket) {
    synchronized (ticket.receiver) {
      return ticket.captureRevision;
    }
  }

  /**
   * 玩家任务发包前丢弃取样后已变化的旧值，坐标、状态和修订号按原顺序一起前移。
   * 只改本批私有缓冲，日志中的变化格留到下一轮。锁外发送期间仍可能有新变更，成功后还需逐格确认。
   */
  <B> int retainCurrent(Ticket ticket, int[] cells, int count, long[] revisions, ArrayList<B> states) {
    synchronized (ticket.receiver) {
      if (!current(ticket) || !hasDirty(ticket)) {
        return 0;
      }
      int kept = 0;
      for (int i = 0; i < count; i++) {
        int offset = i * 3;
        DirtySection dirty = ticket.dirty.get(cells[offset + 1] >> 4);
        if (dirty == null || !dirty.matches(bit(cells[offset], cells[offset + 1], cells[offset + 2]),
            revisions[i])) {
          continue;
        }
        if (i != kept) {
          System.arraycopy(cells, offset, cells, kept * 3, 3);
          revisions[kept] = revisions[i];
          states.set(kept, states.get(i));
        }
        kept++;
      }
      if (kept < count) {
        states.subList(kept, count).clear();
      }
      return kept;
    }
  }

  /** 逐格确认：无关格的新变更不会阻塞本批，变更格保留到下一轮。 */
  void acknowledge(Ticket ticket, int[] cells, int count, long[] expectedRevisions) {
    synchronized (ticket.receiver) {
      if (current(ticket) && hasDirty(ticket)) {
        clearAcknowledged(ticket, cells, count, expectedRevisions);
      }
    }
  }

  /** 兼容旧调用：使用最近一次 take 固定的全局代次。 */
  void acknowledge(Ticket ticket, int[] cells, int count) {
    acknowledge(ticket, cells, count, captureRevision(ticket));
  }

  /** 只有发送成功且取样后没有新修改才清位；代次不符时整批保留到下一轮。 */
  void acknowledge(Ticket ticket, int[] cells, int count, long expectedRevision) {
    synchronized (ticket.receiver) {
      if (current(ticket) && hasDirty(ticket) && ticket.revision == expectedRevision) {
        clearAcknowledged(ticket, cells, count, null);
      }
    }
  }

  private static void clearAcknowledged(Ticket ticket, int[] cells, int count, long[] revisions) {
    for (int i = 0; i < count; i++) {
      int offset = i * 3;
      int section = cells[offset + 1] >> 4;
      DirtySection dirty = ticket.dirty.get(section);
      int bit = bit(cells[offset], cells[offset + 1], cells[offset + 2]);
      if (dirty != null && (revisions == null || dirty.matches(bit, revisions[i]))) {
        dirty.cells.clear(bit);
        if (dirty.cells.isEmpty()) {
          ticket.dirty.remove(section);
          ticket.receiver.dirtySections--;
        }
      }
    }
  }

  /** refresh 成功但新快照尚未开票时，只收掉屏障前的账。同步开票则由 open 移交，旧票失效。 */
  void completeWholeColumnRefresh(Ticket ticket) {
    synchronized (ticket.receiver) {
      if (current(ticket) && ticket.wholeColumnRefresh) {
        discardCovered(ticket);
        finish(ticket, true);
      }
    }
  }

  /** 把有余量的区块放回队尾；完成或明确失效时收账。 */
  boolean finish(Ticket ticket, boolean retry) {
    synchronized (ticket.receiver) {
      if (!current(ticket)) {
        return false;
      }
      if (retry && (hasDirty(ticket) || ticket.truncated)) {
        ticket.receiver.ready.add(ticket);
        return false;
      }
      remove(ticket);
      return true;
    }
  }

  boolean continueDrain(Receiver receiver) {
    synchronized (receiver) {
      if (!receiver.ready.isEmpty()) {
        return true;
      }
      receiver.draining = false;
      return false;
    }
  }

  void clearOtherWorlds(UUID player, String world) {
    Receiver receiver = recipients.get(player);
    if (receiver != null) {
      synchronized (receiver) {
        receiver.columns.values().removeIf(ticket -> {
          if (ticket.column.world().equals(world)) {
            return false;
          }
          releaseDirty(ticket);
          return true;
        });
        receiver.ready.removeIf(ticket -> !ticket.column.world().equals(world));
      }
    }
  }

  void clear(UUID player) {
    Receiver receiver = recipients.remove(player);
    if (receiver != null) {
      synchronized (receiver) {
        receiver.columns.values().forEach(ChunkChangeJournal::releaseDirty);
        receiver.columns.clear();
        receiver.ready.clear();
      }
    }
  }

  void clear() {
    for (UUID player : recipients.keySet()) {
      clear(player);
    }
  }

  private static boolean current(Ticket ticket) {
    return ticket.receiver.columns.get(key(ticket.column)) == ticket;
  }

  private static boolean hasDirty(Ticket ticket) {
    return ticket.dirty != null && !ticket.dirty.isEmpty();
  }

  private static void remove(Ticket ticket) {
    ticket.receiver.columns.remove(key(ticket.column), ticket);
    ticket.receiver.ready.remove(ticket);
    releaseDirty(ticket);
  }

  /** 整列快照只覆盖屏障前状态。原票继续或下一票接手时都按同一修订号边界收账。 */
  private static void discardCovered(Ticket ticket) {
    long barrier = ticket.refreshRevision;
    ticket.wholeColumnRefresh = false;
    if (ticket.truncatedRevision <= barrier) {
      ticket.truncated = false;
      ticket.truncatedRevision = 0L;
    }
    if (ticket.revision == barrier) {
      releaseDirty(ticket);
    } else if (ticket.dirty != null) {
      int before = ticket.dirty.size();
      ticket.dirty.values().removeIf(section -> section.discardThrough(barrier));
      ticket.receiver.dirtySections -= before - ticket.dirty.size();
    }
  }

  private static void releaseDirty(Ticket ticket) {
    if (ticket.dirty != null) {
      ticket.receiver.dirtySections -= ticket.dirty.size();
      ticket.dirty = null;
    }
  }
}
