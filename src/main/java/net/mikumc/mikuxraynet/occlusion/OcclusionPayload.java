package net.mikumc.mikuxraynet.occlusion;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * 区块整列遮挡数据的紧凑编码：把各 section 的遮挡数据（三态）编成一段字节，随改写结果一起进入
 * 内存缓存与磁盘缓存。
 *
 * <p><b>为什么需要它（方案 b）</b>：遮挡位图原本只在反矿透<b>解码时</b>旁路生成；而内存/磁盘缓存
 * 命中时不会解码，于是那些区块查不到遮挡数据、射线按「不遮挡」处理（实体不再被隐藏）。把位图随
 * 缓存负载一起持久化后，缓存命中路径也能把整列遮挡数据恢复进 {@link OcclusionStore}，
 * 从而让「缓存命中率越高、遮挡数据反而越缺」这一覆盖缺口消失。
 *
 * <p><b>布局</b>（大端）：
 * <pre>
 *   i32  sectionCount
 *   u8 × sectionCount   各段标签：0=已知全不遮挡  1=整段全遮挡  2=逐格位图
 *   i64 × 64 × （标签为 2 的段数）   逐格位图（每段 64 个 long）
 * </pre>
 * 三态标签让「实心段/空气段」零字节开销——地下区块大量 section 是实心的，实际膨胀远小于按 512 字节/段计。
 *
 * <p>解码不会产出 {@code null}：标签 0 解回 {@link EmptyOcclusion#INSTANCE}（「已知全不遮挡」），
 * 与「表里没有该段」（未知）区分开，使覆盖率指标不被全空气段稀释。
 *
 * <p>编码是无状态的纯函数；解码对任何畸形输入都返回 {@code null}（fail-open：拿不到位图按不遮挡处理）。
 */
public final class OcclusionPayload {

  private static final byte TAG_EMPTY = 0;
  private static final byte TAG_SOLID = 1;
  private static final byte TAG_BITMAP = 2;

  // 下标均为字节偏移，普通 get/set 支持标签区之后未对齐的 long。
  private static final VarHandle HEADER =
      MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
  private static final VarHandle WORD =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

  private static final int HEADER_BYTES = Integer.BYTES;
  private static final int BITMAP_BYTES = BitmapOcclusion.WORD_COUNT * Long.BYTES;

  /** 可编码的 section 数上限（= 8 位 sectionY 的全部取值）；超出的负载一律判为畸形。 */
  private static final int MAX_SECTIONS = SectionKey.SECTION_Y_COUNT;

  private OcclusionPayload() {
  }

  /**
   * 编码整列遮挡数据。
   *
   * @param column 编码期间由当前线程独占，下标为段偏移。未知段不能写入三态格式。
   * @return 编码后的字节（长度 = {@link #encodedLength}）
   * @throws IllegalArgumentException 段数超出 {@link #MAX_SECTIONS}（解码侧同样拒绝，编出的负载不可解）
   */
  public static byte[] encode(SectionOcclusion[] column) {
    byte[] out = new byte[encodedLength(column)];
    HEADER.set(out, 0, column.length);
    int offset = HEADER_BYTES + column.length;
    for (int i = 0; i < column.length; i++) {
      SectionOcclusion section = column[i];
      byte tag = tagOf(section);
      out[HEADER_BYTES + i] = tag;
      if (tag != TAG_BITMAP) {
        continue;
      }
      for (long word : ((BitmapOcclusion) section).rawWords()) {
        WORD.set(out, offset, word);
        offset += Long.BYTES;
      }
    }
    return out;
  }

  /**
   * {@link #encode} 的输出长度（纯计算，不分配输出数组）。
   */
  public static int encodedLength(SectionOcclusion[] column) {
    checkColumnLength(column);
    int bitmapCount = 0;
    for (SectionOcclusion section : column) {
      if (tagOf(section) == TAG_BITMAP) {
        bitmapCount++;
      }
    }
    return HEADER_BYTES + column.length + bitmapCount * BITMAP_BYTES;
  }

  /**
   * 段数上限校验（编码侧与解码侧同口径）。
   *
   * <p><b>为什么必须校验</b>：负载的段数写在 4 字节头部里，而解码侧只接受 {@code 0..MAX_SECTIONS}；
   * 若编码侧放行更多段，编出的负载在下次读盘/读缓存时必然被判为畸形而丢弃——遮挡数据静默丢失
   * （实体侧少藏、显形侧的「已知全不遮挡」信息也一并丢失）。正常世界最多 24 段，触界只可能来自
   * 异常输入，故直接拒绝（调用方本就按 fail-open 处理编码失败）。
   */
  private static void checkColumnLength(SectionOcclusion[] column) {
    if (column == null) {
      throw new IllegalArgumentException("column 不得为 null");
    }
    if (column.length > MAX_SECTIONS) {
      throw new IllegalArgumentException(
          "遮挡负载段数 " + column.length + " 超过上限 " + MAX_SECTIONS + "，拒绝编码");
    }
  }

  /**
   * 段 → 标签。
   *
   * <p><b>{@code null} 段必须拒绝，不能编码成「已知全不遮挡」</b>：{@code null} 的语义是「该段没有数据」
   * （区块未 loaded / 版本布局缺段），而负载只有三态，没有「未知」。若把 null 写成 {@code TAG_EMPTY}，
   * 读回后显形侧会把整段判成「已知全不遮挡」，该段里的伪装矿会被全部还原——等于隔墙透视。
   * 抛出让调用方（{@code captureOcclusion}）按建表失败处理：该区块不进缓存，改写本身照常。
   */
  private static byte tagOf(SectionOcclusion section) {
    if (section == null) {
      throw new IllegalArgumentException(
          "遮挡负载含 null 段（缺数据）：不能把「未知」编码成「已知全不遮挡」（读回会造成整段透视）");
    }
    if (section.isEmpty()) {
      return TAG_EMPTY;
    }
    return section.isSolid() ? TAG_SOLID : TAG_BITMAP;
  }

  /**
   * 只读负载头部的段数（<b>不解码位图、不分配</b>）；长度不足或段数越界返回 {@code -1}。
   *
   * <p>供「命中缓存但活表已完整」的路径先做廉价探测：这时整列解码出来的位图会被全部丢弃，
   * 白付每命中的数 KB 分配。
   */
  public static int sectionCount(byte[] blob) {
    if (blob == null || blob.length < HEADER_BYTES) {
      return -1;
    }
    int count = (int) HEADER.get(blob, 0);
    return count < 0 || count > MAX_SECTIONS ? -1 : count;
  }

  /**
   * 解码整列遮挡数据。
   *
   * @return 下标即 section 偏移的数组；输入为 {@code null}、长度不足、标签非法或长度不匹配时返回 {@code null}
   */
  public static SectionOcclusion[] decode(byte[] blob) {
    try {
      int count = sectionCount(blob);
      if (count < 0 || blob.length < HEADER_BYTES + count) {
        return null;
      }
      int offset = HEADER_BYTES + count;
      int bitmapCount = 0;
      for (int i = 0; i < count; i++) {
        byte tag = blob[HEADER_BYTES + i];
        if (tag == TAG_BITMAP) {
          bitmapCount++;
        } else if (tag != TAG_EMPTY && tag != TAG_SOLID) {
          return null;
        }
      }
      // 长度必须精确匹配：多出的字节说明负载损坏或版本不符，一律拒绝（宁可拿不到，不可拿错）
      if (blob.length - offset != bitmapCount * BITMAP_BYTES) {
        return null;
      }

      SectionOcclusion[] column = new SectionOcclusion[count];
      for (int i = 0; i < count; i++) {
        byte tag = blob[HEADER_BYTES + i];
        if (tag == TAG_EMPTY) {
          column[i] = EmptyOcclusion.INSTANCE;
        } else if (tag == TAG_SOLID) {
          column[i] = SolidOcclusion.INSTANCE;
        } else {
          // 直接填充本段最终持有的数组，空段和实心段均不分配位数组。
          long[] words = new long[BitmapOcclusion.WORD_COUNT];
          for (int w = 0; w < words.length; w++) {
            words[w] = (long) WORD.get(blob, offset);
            offset += Long.BYTES;
          }
          column[i] = new BitmapOcclusion(words);
        }
      }
      return column;
    } catch (RuntimeException | LinkageError throwable) {
      // 只吞畸形负载会抛的这两类；Error 里只剩 OOM/StackOverflow，那属于真正的内存告警，不能在这里降级成「没有遮挡数据」
      return null;
    }
  }
}
