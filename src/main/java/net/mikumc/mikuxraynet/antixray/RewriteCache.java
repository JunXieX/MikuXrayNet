package net.mikumc.mikuxraynet.antixray;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;

/**
 * 区块改写缓存。命中和未命中使用线程本地探针，只有写入或回收才需要同步。
 * CLOCK 队列只保留键，读侧删除过期条目后不再引用区块数据。
 * 条目数和字节预算同时生效，冷条目在后续写入时分批回收。
 *
 * @param <V> 缓存值类型；由调用方保证值本身也不持有世界/封包引用
 */
public final class RewriteCache<V> {

  /**
   * 缓存键：只含基本类型与不可变字符串。
   *
   * <p><b>为什么是手写 final 类而不是 {@code record}</b>：{@link #get} / {@link #put} 的热路径改用
   * 线程本地可变探针（{@link Probe}）作为查询键，以消除每条区块包 1~2 次短命 {@code Key} 分配；而
   * {@code ConcurrentHashMap} 的<b>树化桶</b>会用「存储键的 equals」比较查询键
   * （{@code TreeNode.find} → {@code Key.equals(Probe)}）。{@code record} 自动生成的 equals 形如
   * {@code if (!(o instanceof Key)) return false;}，届时探针永远查不到已存在的条目——且只在桶内条目数
   * 超过树化阈值时才复现，属极难排查的隐性故障。手写 equals 双向识别 {@link Probe} 后该路径才安全
   * （与 {@code ChunkKey}/{@code ChunkKey.Probe} 同一范式）。
   *
   * <p>字段全部 final、无 setter，因此仍满足「不可变、可安全作为 Map 键」的语义。
   */
  public static final class Key {

    private final String worldName;
    private final int x;
    private final int z;
    private final int configHash;

    Key(String worldName, int x, int z, int configHash) {
      this.worldName = worldName;
      this.x = x;
      this.z = z;
      this.configHash = configHash;
    }

    public String worldName() {
      return worldName;
    }

    public int x() {
      return x;
    }

    public int z() {
      return z;
    }

    public int configHash() {
      return configHash;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      // 必须同时识别 Probe：CHM 树化后会用「存储键的 equals」比较查询键（见类注释）
      if (other instanceof Probe probe) {
        return this.x == probe.x && this.z == probe.z && this.configHash == probe.configHash
            && Objects.equals(this.worldName, probe.worldName);
      }
      if (other instanceof Key key) {
        return this.x == key.x && this.z == key.z && this.configHash == key.configHash
            && Objects.equals(this.worldName, key.worldName);
      }
      return false;
    }

    @Override
    public int hashCode() {
      // 与 Probe.hashCode 必须逐字段一致，否则 CHM 查不到（见 Probe 的说明）
      int result = Objects.hashCode(worldName);
      result = 31 * result + x;
      result = 31 * result + z;
      result = 31 * result + configHash;
      return result;
    }

    @Override
    public String toString() {
      return "Key[" + worldName + ", " + x + ", " + z + ", configHash=" + configHash + "]";
    }

    /**
     * <b>可复用的查询探针</b>：与 {@link Key} 语义完全一致（逐字段 equals/hashCode），但字段可变。
     *
     * <p><b>为什么需要它</b>：{@link #get} 每条区块包都要查一次缓存，{@link #put} 的「是否已存在」也要
     * 查一次；每次 {@code new Key(...)} 都是一个短命对象。探针按线程复用后这两处查询零分配——只有真正
     * 新建条目时才需要 new 一个不可变的 {@link Key} 存进 Map。
     *
     * <p><b>为什么安全</b>：探针只作为 {@code ConcurrentHashMap} 的<b>查询键</b>传入，绝不会被存进任何
     * Map（存进去的永远是真正不可变的 {@link Key}），因此「键内容被改」不可能污染任何持久结构。
     * hashCode 与相等判定与 {@link Key} 逐字段一致，且两边 equals 都互相识别（见 {@link Key} 的类注释）。
     * 线程封闭（{@link ThreadLocal} 持有），无需同步。
     */
    static final class Probe {

      private static final ThreadLocal<Probe> LOCAL = ThreadLocal.withInitial(Probe::new);

      private String worldName;
      private int x;
      private int z;
      private int configHash;

      private Probe() {
      }

      /** 取当前线程的复用探针（线程封闭，无需同步）。 */
      static Probe local() {
        return LOCAL.get();
      }

      /** 指向另一个缓存键；返回自身以便链式使用。 */
      Probe set(String worldName, int x, int z, int configHash) {
        this.worldName = worldName;
        this.x = x;
        this.z = z;
        this.configHash = configHash;
        return this;
      }

      @Override
      public boolean equals(Object other) {
        if (this == other) {
          return true;
        }
        if (other instanceof Key key) {
          return this.x == key.x && this.z == key.z && this.configHash == key.configHash
              && Objects.equals(this.worldName, key.worldName);
        }
        if (other instanceof Probe probe) {
          return this.x == probe.x && this.z == probe.z && this.configHash == probe.configHash
              && Objects.equals(this.worldName, probe.worldName);
        }
        return false;
      }

      @Override
      public int hashCode() {
        // 与 Key.hashCode 必须逐字段一致，否则 CHM 查不到（见类注释）
        int result = Objects.hashCode(worldName);
        result = 31 * result + x;
        result = 31 * result + z;
        result = 31 * result + configHash;
        return result;
      }

      @Override
      public String toString() {
        return "Key[" + worldName + ", " + x + ", " + z + ", configHash=" + configHash + "]";
      }
    }
  }

  /**
   * 每次 {@link #put}（新建条目）摊还清理的环节点数上限。
   *
   * <p>为什么要「摊还」而非一次性全扫：全扫是 O(n)、会把并发回填重新串行化并让单次 put 抖动；固定小
   * 常数则让每次 put 只付 O(1)。环上 n 个节点约需 n/该常数 次 put 被完整巡检一遍，冷条目与死节点据此
   * 被渐进回收。取 8 是在「回收及时性」与「单次 put 开销」之间取的折中：对默认 40960 上限，约 5000 次
   * 新建即可扫完一圈，远快于条目过期本身的时间尺度。
   */
  private static final int CLEANUP_NODES_PER_PUT = 8;

  private static final class CacheEntry<V> {

    private final Key key;
    /** 值可被同键覆盖（原地更新）——避免覆盖时在环形队列里留下重复节点。 */
    private volatile V value;
    /** 该条目的近似字节占用（{@code weigher} 给出；不做字节记账时恒为 0）。 */
    private long sizeBytes;
    private volatile long lastAccessNanos;
    /** second-chance 位：被访问过即置 true；淘汰扫描时给一次「第二次机会」。 */
    private volatile boolean referenced;

    private CacheEntry(Key key, V value, long sizeBytes, long nowNanos) {
      this.key = key;
      this.value = value;
      this.sizeBytes = sizeBytes;
      this.lastAccessNanos = nowNanos;
      this.referenced = false;
    }
  }

  private final int maximumSize;
  /** 字节上限；{@link Long#MAX_VALUE} 表示不限制（无 weigher 时）。 */
  private final long maximumBytes;
  /** 条目体积函数；{@code null} = 不做字节记账（离线单测/旧行为）。 */
  private final ToLongFunction<V> weigher;
  private final long expireAfterAccessNanos;
  private final LongSupplier clock;

  /** 活跃条目的读取不获取 clockLock。 */
  private final ConcurrentHashMap<Key, CacheEntry<V>> entries = new ConcurrentHashMap<>();
  /** 环只持有键；读取移除过期条目后，即使没有后续写入，环也不保留区块负载。 */
  private final ArrayDeque<Key> clockQueue = new ArrayDeque<>();
  /** 队列、容量淘汰和已驻留条目的权重变化共用这把锁。 */
  private final Object clockLock = new Object();

  /** 当前条目占用的近似字节总数（与 {@code entries} 口径一致：只统计仍驻留在主存储里的条目）。 */
  private volatile long bytes;

  private final LongAdder hits = new LongAdder();
  private final LongAdder misses = new LongAdder();

  /**
   * 生产构造：条目数 + 字节数双上限。
   *
   * @param maximumSize              条目上限
   * @param maximumBytes             字节上限（按 {@code weigher} 累计）
   * @param expireAfterAccessSeconds 最后一次访问后的过期秒数
   * @param weigher                  单条体积函数（不得返回负数；返回 0 表示不计账）
   */
  public RewriteCache(int maximumSize, long maximumBytes, long expireAfterAccessSeconds,
      ToLongFunction<V> weigher) {
    this(maximumSize, maximumBytes,
        TimeUnit.SECONDS.toNanos(Math.max(1L, expireAfterAccessSeconds)), System::nanoTime, weigher);
  }

  /** 测试用构造：可注入时钟与纳秒级过期时间，不做字节记账。 */
  RewriteCache(int maximumSize, long expireAfterAccessNanos, LongSupplier clock) {
    this(maximumSize, Long.MAX_VALUE, expireAfterAccessNanos, clock, null);
  }

  /** 测试用构造：可注入时钟与体积函数（验证字节上限的淘汰顺序）。 */
  RewriteCache(int maximumSize, long maximumBytes, long expireAfterAccessNanos,
      LongSupplier clock, ToLongFunction<V> weigher) {
    this.maximumSize = Math.max(1, maximumSize);
    this.maximumBytes = Math.max(1L, maximumBytes);
    this.expireAfterAccessNanos = Math.max(1L, expireAfterAccessNanos);
    this.clock = clock;
    this.weigher = weigher;
  }

  /** 读取；未命中或已过期返回 {@code null}（过期条目会被立即移除）。 */
  public V get(String worldName, int x, int z, int configHash) {
    CacheEntry<V> entry = entries.get(Key.Probe.local().set(worldName, x, z, configHash));
    if (entry == null) {
      misses.increment();
      return null;
    }
    long now = clock.getAsLong();
    if (expired(entry, now)) {
      // 只有过期慢路径需要与写入、清表串行。锁内重新确认，不能删掉同键的新版本。
      synchronized (clockLock) {
        entry = entries.get(entry.key);
        now = clock.getAsLong();
        if (entry == null || expired(entry, now)) {
          if (entry != null) {
            removeEntry(entry);
          }
          misses.increment();
          return null;
        }
      }
    }
    entry.lastAccessNanos = now;
    entry.referenced = true;
    hits.increment();
    return entry.value;
  }

  private boolean expired(CacheEntry<V> entry, long now) {
    return now - entry.lastAccessNanos > expireAfterAccessNanos;
  }

  public void put(String worldName, int x, int z, int configHash, V value) {
    long weight = weigher == null ? 0L : Math.max(0L, weigher.applyAsLong(value));
    if (weight > maximumBytes) {
      return;
    }
    // 发布条目、入环和记账必须同锁。否则世界失效时能看到尚未入账的条目并重复计费。
    synchronized (clockLock) {
      long now = clock.getAsLong();
      CacheEntry<V> existing = entries.get(Key.Probe.local().set(worldName, x, z, configHash));
      if (existing != null) {
        long delta = weight - existing.sizeBytes;
        existing.sizeBytes = weight;
        existing.lastAccessNanos = now;
        existing.referenced = true;
        existing.value = value;
        if (delta != 0L) {
          bytes += delta;
          if (bytes > maximumBytes) {
            evictOverflow(now);
          }
        }
        return;
      }

      Key key = new Key(worldName, x, z, configHash);
      entries.put(key, new CacheEntry<>(key, value, weight, now));
      clockQueue.addLast(key);
      bytes += weight;
      evictOverflow(now);
      amortizedCleanup(now);
    }
  }

  private void amortizedCleanup(long now) {
    for (int inspected = 0; inspected < CLEANUP_NODES_PER_PUT; inspected++) {
      Key key = clockQueue.pollFirst();
      if (key == null) {
        break;
      }
      CacheEntry<V> entry = entries.get(key);
      if (entry == null || entry.key != key) {
        continue;
      }
      if (expired(entry, now)) {
        removeEntry(entry);
      } else {
        clockQueue.addLast(key);
      }
    }
  }

  private void evictOverflow(long now) {
    // 持续命中的热键也只给一轮机会，避免读方在淘汰扫描期间反复置位。
    int remaining = clockQueue.size();
    while (entries.size() > maximumSize || bytes > maximumBytes) {
      Key key = clockQueue.pollFirst();
      if (key == null) {
        return;
      }
      boolean allowSecondChance = remaining-- > 0;
      CacheEntry<V> entry = entries.get(key);
      if (entry == null || entry.key != key) {
        continue;
      }
      if (allowSecondChance && entry.referenced && !expired(entry, now)) {
        entry.referenced = false;
        clockQueue.addLast(key);
      } else {
        removeEntry(entry);
      }
    }
  }

  private void removeEntry(CacheEntry<V> entry) {
    if (entries.remove(entry.key, entry)) {
      bytes -= entry.sizeBytes;
    }
  }

  public void invalidateWorld(String worldName) {
    synchronized (clockLock) {
      clockQueue.removeIf(key -> {
        if (!key.worldName().equals(worldName)) {
          return false;
        }
        CacheEntry<V> entry = entries.get(key);
        if (entry != null && entry.key == key) {
          removeEntry(entry);
        }
        return true;
      });
    }
  }

  public void invalidateAll() {
    synchronized (clockLock) {
      entries.clear();
      clockQueue.clear();
      bytes = 0L;
    }
  }

  public long bytes() {
    return bytes;
  }

  /**
   * 当前<b>有效</b>缓存条目数（诊断用）。
   *
   * <p>过期条目在未被摊还清理巡检到之前仍可能短暂驻留，本方法据此按访问时间过滤，避免「虚高」的条目数
   * 误导诊断；这与淘汰时的过期剔除口径一致（过期条目既不计入 size，也不占淘汰名额）。
   */
  public int size() {
    long now = clock.getAsLong();
    int live = 0;
    for (CacheEntry<V> entry : entries.values()) {
      if (now - entry.lastAccessNanos <= expireAfterAccessNanos) {
        live++;
      }
    }
    return live;
  }

  /**
   * 当前<b>原始</b>条目数（含尚未被摊还清理巡检到的过期条目）。本方法当前仅单测在用，保留以免破坏测试。
   *
   * <p>与 {@link #size()}（仅活跃条目）<b>口径分离</b>：两者之差即「已过期、但尚未被巡检回收」的驻留量。
   * 持久占用只会以本值为上界（受 {@code maximumSize} 与 {@code maximumBytes} 共同约束）。
   */
  public int rawSize() {
    return entries.size();
  }

  public long hitCount() {
    return hits.sum();
  }

  public long missCount() {
    return misses.sum();
  }
}
