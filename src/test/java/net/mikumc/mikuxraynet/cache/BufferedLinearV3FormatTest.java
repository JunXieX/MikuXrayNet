package net.mikumc.mikuxraynet.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.Deflater;
import org.junit.jupiter.api.Test;

/**
 * BufferedLinearV3 格式测试：文件头/偏移表/压缩/条目/bucket 的往返一致性，
 * 以及损坏数据的健壮性（校验失败、截断、单槽损坏、条目缺失）——损坏必须被识别而不是当作命中返回。
 *
 * <p>压缩相关：新写入走 zstd（方案字节 0x02），并覆盖空负载 / 大负载 / 不可压缩负载的往返；
 * 同时回归「旧 Deflate（方案字节 0x01）文件仍能被正确读取」，保证用户既有缓存不被误判为损坏。
 */
class BufferedLinearV3FormatTest {

  private static final int SEED = BufferedLinearV3Format.DEFAULT_HASH_SEED;

  private static byte[] payload(int length) {
    byte[] data = new byte[length];
    new Random(length).nextBytes(data);
    return data;
  }

  /** 测试专用的旧格式压缩器：复刻历史实现（JDK Deflater.BEST_SPEED），用于构造 0x01 旧字节。 */
  private static byte[] deflate(byte[] raw) {
    Deflater deflater = new Deflater(Deflater.BEST_SPEED);
    try {
      deflater.setInput(raw);
      deflater.finish();
      ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 2 + 64));
      byte[] chunk = new byte[8192];
      while (!deflater.finished()) {
        int produced = deflater.deflate(chunk);
        if (produced <= 0) {
          break;
        }
        out.write(chunk, 0, produced);
      }
      return out.toByteArray();
    } finally {
      deflater.end();
    }
  }

  @Test
  void headerRoundTrip() throws IOException {
    byte[] header = BufferedLinearV3Format.encodeHeader(SEED);

    assertEquals(BufferedLinearV3Format.HEADER_SIZE, header.length);
    assertEquals(SEED, BufferedLinearV3Format.decodeHeader(header));
  }

  @Test
  void headerRejectsForeignOrCorruptFiles() {
    byte[] header = BufferedLinearV3Format.encodeHeader(SEED);
    header[0] = (byte) ~header[0];
    assertThrows(IOException.class, () -> BufferedLinearV3Format.decodeHeader(header),
        "魔数不符必须拒绝");

    byte[] badVersion = BufferedLinearV3Format.encodeHeader(SEED);
    badVersion[8] = 0x7f;
    assertThrows(IOException.class, () -> BufferedLinearV3Format.decodeHeader(badVersion),
        "版本不符必须拒绝");

    assertThrows(IOException.class,
        () -> BufferedLinearV3Format.decodeHeader(new byte[] {1, 2, 3}), "长度不足必须拒绝");
  }

  /**
   * 版本字节：新写入必须是 0x06；更旧的版本（0x03/0x04/0x05）必须被明确拒绝（交由调用方删除重建）。
   *
   * <p>0x06 起负载信封追加了「整列遮挡数据」，因此 0x05 的旧条目也必须整体作废重建。
   */
  @Test
  void headerCarriesCurrentVersionAndRejectsLegacy() {
    byte[] header = BufferedLinearV3Format.encodeHeader(SEED);
    assertEquals(BufferedLinearV3Format.VERSION, header[8], "新文件版本字节必须是当前版本");
    assertEquals(0x06, BufferedLinearV3Format.VERSION,
        "版本常量必须是 0x06（槽位粒度记录 + 负载信封含遮挡数据）");

    for (byte legacyVersion : new byte[] {0x03, 0x04, 0x05}) {
      byte[] legacy = BufferedLinearV3Format.encodeHeader(SEED);
      legacy[8] = legacyVersion;
      assertThrows(IOException.class, () -> BufferedLinearV3Format.decodeHeaderInfo(legacy),
          "旧版（0x" + Integer.toHexString(legacyVersion) + "）区域文件必须被拒绝（负载信封约定已升级）");
    }
  }

  @Test
  void positionTableRoundTrip() throws IOException {
    long[] offsets = new long[BufferedLinearV3Format.BUCKET_COUNT];
    for (int index = 0; index < offsets.length; index++) {
      offsets[index] = index == 3 ? 4096L : 0L;
    }

    long[] decoded = BufferedLinearV3Format.decodePosTable(
        BufferedLinearV3Format.encodePosTable(offsets));

    assertArrayEquals(offsets, decoded);
    assertThrows(IOException.class,
        () -> BufferedLinearV3Format.decodePosTable(new byte[4]), "截断的偏移表必须拒绝");
  }

  @Test
  void compressionRoundTripIsByteIdentical() throws IOException {
    byte[] data = payload(20_000);
    byte[] compressed = BufferedLinearV3Format.compress(data);

    assertArrayEquals(data, BufferedLinearV3Format.decompress(compressed, data.length));
  }

  @Test
  void truncatedCompressedDataIsRejected() throws IOException {
    byte[] compressed = BufferedLinearV3Format.compress(payload(20_000));
    byte[] truncated = Arrays.copyOf(compressed, compressed.length / 2);

    assertThrows(IOException.class,
        () -> BufferedLinearV3Format.decompress(truncated, 20_000), "截断的压缩数据必须拒绝");
  }

  /**
   * 超大 rawLength 必须在分配之前被拒：损坏头声明一个超过 {@link BufferedLinearV3Format#MAX_RAW_SIZE}
   * 的原始长度时，{@code inflate} 会先 {@code new byte[rawLength]} 才失败（旧上限 512 MiB 可让小堆 OOM）。
   */
  @Test
  void oversizedDeclaredRawLengthIsRejectedBeforeAllocation() throws IOException {
    byte[] compressed = BufferedLinearV3Format.compress(payload(64));

    assertThrows(IOException.class, () -> BufferedLinearV3Format.decompress(compressed,
        BufferedLinearV3Format.MAX_RAW_SIZE + 1, BufferedLinearV3Format.COMPRESSION_ZSTD),
        "声明长度超过上限必须拒绝");
    assertThrows(IOException.class, () -> BufferedLinearV3Format.decompress(compressed,
        Integer.MAX_VALUE, BufferedLinearV3Format.COMPRESSION_ZSTD), "声明长度极端巨大必须拒绝");
    assertThrows(IOException.class, () -> BufferedLinearV3Format.decompress(compressed, -1,
        BufferedLinearV3Format.COMPRESSION_ZSTD), "负长度必须拒绝");
  }

  /**
   * 「大 rawLength + 极小 compressedLength」的压缩比异常头必须被拒（在任何分配之前），
   * 这是「收紧上限」之外的第二道闸——否则仍会先分配上百 MiB。
   */
  @Test
  void implausibleCompressionRatioIsRejectedBeforeAllocation() {
    byte[] tiny = {1, 2, 3, 4, 5, 6, 7, 8};
    int declaredRaw = 32 * 1024 * 1024;

    assertThrows(IOException.class, () -> BufferedLinearV3Format.decompress(tiny, declaredRaw,
        BufferedLinearV3Format.COMPRESSION_DEFLATE), "压缩比超出合理范围必须按损坏处理");
  }

  /** 正常数据（含 &gt; 4 MiB 的大桶）不得被压缩比校验误判，仍能正确往返。 */
  @Test
  void normalLargePayloadStillPassesRatioSanity() throws IOException {
    // 半随机（近似不可压缩）的 5 MiB：压缩比接近 1，绝不会触及 sanity 上限
    byte[] large = payload(5 * 1024 * 1024);
    byte[] compressed = BufferedLinearV3Format.compress(large);

    assertArrayEquals(large, BufferedLinearV3Format.decompress(compressed, large.length,
        BufferedLinearV3Format.COMPRESSION_ZSTD), "正常大负载必须照常解出");
  }

  @Test
  void entryRoundTripIsByteIdentical() throws IOException {
    byte[] data = payload(1_024);
    BufferedLinearV3Format.Entry entry = new BufferedLinearV3Format.Entry(7L, 1_700_000_000_000L, 42,
        data);

    BufferedLinearV3Format.Entry decoded =
        BufferedLinearV3Format.decodeEntry(BufferedLinearV3Format.encodeEntry(entry, SEED), SEED);

    assertEquals(7L, decoded.generation());
    assertEquals(1_700_000_000_000L, decoded.writtenAtMillis());
    assertEquals(42, decoded.configHash());
    assertArrayEquals(data, decoded.payload());
  }

  @Test
  void entryChecksumFailureIsDetected() {
    BufferedLinearV3Format.Entry entry =
        new BufferedLinearV3Format.Entry(1L, 2L, 3, payload(256));
    byte[] encoded = BufferedLinearV3Format.encodeEntry(entry, SEED);
    // 篡改负载最后一个字节：校验和必须能识别
    encoded[encoded.length - 1] ^= 0x5A;

    assertThrows(IOException.class, () -> BufferedLinearV3Format.decodeEntry(encoded, SEED),
        "负载被篡改必须拒绝");
    assertThrows(IOException.class, () -> BufferedLinearV3Format.decodeEntry(encoded, SEED + 1),
        "种子不符导致校验失败也必须拒绝");
  }

  @Test
  void truncatedEntryIsRejected() {
    byte[] encoded = BufferedLinearV3Format.encodeEntry(
        new BufferedLinearV3Format.Entry(1L, 2L, 3, payload(64)), SEED);

    assertThrows(IOException.class,
        () -> BufferedLinearV3Format.decodeEntry(Arrays.copyOf(encoded, encoded.length - 10), SEED));
    assertThrows(IOException.class,
        () -> BufferedLinearV3Format.decodeEntry(new byte[] {1, 2}, SEED));
  }

  @Test
  void countBucketEntriesSeesTheSameSlotsAsDecode() {
    BufferedLinearV3Format.Entry[] slots =
        new BufferedLinearV3Format.Entry[BufferedLinearV3Format.BUCKET_SIZE];
    slots[0] = new BufferedLinearV3Format.Entry(1L, 100L, 5, payload(300));
    byte[] record = BufferedLinearV3Format.encodeBucket(slots, SEED);

    assertEquals(1, BufferedLinearV3Format.countBucketEntries(record),
        "一条非空记录必须计 1 条（与解码出的非空槽位数一致）");
    assertEquals(0, BufferedLinearV3Format.countBucketEntries(
            BufferedLinearV3Format.encodeBucket(new BufferedLinearV3Format.Entry[
                BufferedLinearV3Format.BUCKET_SIZE], SEED)),
        "全空记录计 0 条");
    assertEquals(0, BufferedLinearV3Format.countBucketEntries(null), "空输入计 0 条");
    assertEquals(0, BufferedLinearV3Format.countBucketEntries(new byte[] {1, 2, 3}),
        "连一个长度前缀都读不全时计 0 条");
    assertEquals(0, BufferedLinearV3Format.countBucketEntries(
            Arrays.copyOf(record, record.length - 5)),
        "尾部截断：截断的那一条不计，且绝不抛异常");
  }

  @Test
  void bucketRoundTripKeepsSlotLayout() throws IOException {
    int first = 0;
    int last = BufferedLinearV3Format.BUCKET_SIZE - 1;
    BufferedLinearV3Format.Entry[] slots =
        new BufferedLinearV3Format.Entry[BufferedLinearV3Format.BUCKET_SIZE];
    slots[first] = new BufferedLinearV3Format.Entry(1L, 100L, 5, payload(300));
    if (last != first) {
      slots[last] = new BufferedLinearV3Format.Entry(2L, 200L, 6, payload(700));
    }

    BufferedLinearV3Format.Entry[] decoded = BufferedLinearV3Format.decodeBucket(
        BufferedLinearV3Format.encodeBucket(slots, SEED), SEED);

    assertEquals(BufferedLinearV3Format.BUCKET_SIZE, decoded.length);
    for (int slot = 0; slot < decoded.length; slot++) {
      if (slot != first && slot != last) {
        assertNull(decoded[slot], "空槽位必须保持为空（条目缺失即未命中）");
      }
    }
    assertNotNull(decoded[first]);
    assertEquals(1L, decoded[first].generation());
    assertArrayEquals(payload(300), decoded[first].payload());
    if (last != first) {
      assertNotNull(decoded[last]);
      assertEquals(6, decoded[last].configHash());
      assertArrayEquals(payload(700), decoded[last].payload());
    }
  }

  /**
   * 一条记录内损坏的<b>那个槽位</b>必须作废（宁可未命中），其余槽位照常可用。
   *
   * <p>当前布局每条记录只有 1 个槽位（{@code BUCKET_SHIFT = 0}），因此本用例在「槽位粒度」上退化为
   * 「损坏即整条记录作废」——这正是期望的 fail-open 方向：绝不把一个校验失败的数据当成命中返回。
   * 断言写成对 {@code BUCKET_SIZE} 通用，将来若调整粒度（须同时升格式版本）本用例无需改写。
   */
  @Test
  void corruptedSlotOnlyLosesThatSlot() throws IOException {
    int victim = 0;
    int control = BufferedLinearV3Format.BUCKET_SIZE > 1 ? 1 : -1;
    BufferedLinearV3Format.Entry[] slots =
        new BufferedLinearV3Format.Entry[BufferedLinearV3Format.BUCKET_SIZE];
    slots[victim] = new BufferedLinearV3Format.Entry(1L, 1L, 1, payload(200));
    if (control >= 0) {
      slots[control] = new BufferedLinearV3Format.Entry(2L, 2L, 2, payload(200));
    }

    byte[] encoded = BufferedLinearV3Format.encodeBucket(slots, SEED);
    // 篡改第一个槽位的负载（槽位 = 4 字节长度 + 28 字节条目头 + 负载）
    encoded[4 + 28 + 10] ^= 0x7F;

    BufferedLinearV3Format.Entry[] decoded = BufferedLinearV3Format.decodeBucket(encoded, SEED);

    assertNull(decoded[victim], "损坏的槽位必须作废（宁可未命中）");
    if (control >= 0) {
      assertNotNull(decoded[control], "其它槽位不受影响：" + decoded[control]);
      assertArrayEquals(payload(200), decoded[control].payload());
    }
  }

  @Test
  void emptyBucketDecodesToAllEmptySlots() throws IOException {
    BufferedLinearV3Format.Entry[] decoded =
        BufferedLinearV3Format.decodeBucket(BufferedLinearV3Format.encodeBucket(null, SEED), SEED);

    for (BufferedLinearV3Format.Entry entry : decoded) {
      assertNull(entry);
    }
    assertEquals(BufferedLinearV3Format.BUCKET_SIZE, decoded.length);
  }

  /**
   * {@code encodeBucket} 按内容精确定容，产出的字节长度必须等于
   * {@code BUCKET_SIZE × 4（每槽位 i32 长度前缀） + Σ(28 条目头 + 负载长度)}：这既是预分配公式的依据，
   * 也保证没有「空负载按空槽」的口径偏差。
   */
  @Test
  void encodeBucketPreallocatesExactSize() {
    BufferedLinearV3Format.Entry[] slots =
        new BufferedLinearV3Format.Entry[BufferedLinearV3Format.BUCKET_SIZE];
    slots[0] = new BufferedLinearV3Format.Entry(1L, 100L, 5, payload(300));
    int second = BufferedLinearV3Format.BUCKET_SIZE - 1;
    if (second != 0) {
      slots[second] = new BufferedLinearV3Format.Entry(2L, 200L, 6, payload(700));
    }

    byte[] bucket = BufferedLinearV3Format.encodeBucket(slots, SEED);

    int entryHeaderSize = 4 + 8 + 8 + 4 + 4; // 负载长度 + 代次 + 写入时间 + 配置指纹 + 校验和
    int expected = BufferedLinearV3Format.BUCKET_SIZE * Integer.BYTES + entryHeaderSize + 300;
    if (second != 0) {
      expected += entryHeaderSize + 700;
    }
    assertEquals(expected, bucket.length, "桶字节长度必须等于预分配公式算出的长度");

    // 空负载按空槽计（不写入条目头与负载）
    BufferedLinearV3Format.Entry[] withEmptyPayload =
        new BufferedLinearV3Format.Entry[BufferedLinearV3Format.BUCKET_SIZE];
    withEmptyPayload[0] = new BufferedLinearV3Format.Entry(3L, 300L, 7, new byte[0]);
    assertEquals(BufferedLinearV3Format.BUCKET_SIZE * Integer.BYTES,
        BufferedLinearV3Format.encodeBucket(withEmptyPayload, SEED).length,
        "空负载必须按空槽计（只占一个 i32 长度前缀）");
  }

  @Test
  void largestAcceptedSlotFitsTheV6Decoder() {
    assertEquals(1, BufferedLinearV3Format.BUCKET_SIZE,
        "0x06 的文件预算按每条追加记录一个槽位计算");
    assertTrue(BufferedLinearV3Format.entryEncodedLength(BufferedLinearV3Format.MAX_PAYLOAD_SIZE)
        <= BufferedLinearV3Format.MAX_RAW_SIZE,
        "最大合法负载连同槽位前缀和条目头必须能读回");
  }

  @Test
  void chunkIndexMappingMatchesRegionLayout() {
    assertEquals(0, BufferedLinearV3Format.chunkIndex(0, 0));
    assertEquals(31, BufferedLinearV3Format.chunkIndex(31, 0));
    assertEquals(32, BufferedLinearV3Format.chunkIndex(0, 1));
    assertEquals(1023, BufferedLinearV3Format.chunkIndex(31, 31));
    // 负数坐标同样落在 0..1023（region 内部相对坐标）
    assertEquals(BufferedLinearV3Format.chunkIndex(0, 0) + 32,
        BufferedLinearV3Format.chunkIndex(-32, -31));
    // 槽位序号 → 记录序号：与 BUCKET_SIZE 相除（当前 BUCKET_SIZE = 1，即一槽一条记录）
    assertEquals(0, BufferedLinearV3Format.bucketIndex(0));
    assertEquals(1023 / BufferedLinearV3Format.BUCKET_SIZE,
        BufferedLinearV3Format.bucketIndex(1023));
    assertEquals(64 / BufferedLinearV3Format.BUCKET_SIZE,
        BufferedLinearV3Format.bucketIndex(64));
    assertEquals(1024, BufferedLinearV3Format.BUCKET_COUNT * BufferedLinearV3Format.BUCKET_SIZE,
        "BUCKET_COUNT × BUCKET_SIZE 必须恰好覆盖 1024 个区块");

    assertEquals(0, BufferedLinearV3Format.regionCoordinate(0));
    assertEquals(0, BufferedLinearV3Format.regionCoordinate(31));
    assertEquals(1, BufferedLinearV3Format.regionCoordinate(32));
    assertEquals(-1, BufferedLinearV3Format.regionCoordinate(-1));
    assertEquals(BufferedLinearV3Format.POS_TABLE_OFFSET + BufferedLinearV3Format.POS_TABLE_SIZE,
        BufferedLinearV3Format.DATA_AREA_OFFSET, "数据区必须紧随偏移表");
  }

  // ------------------------------------------------------------------ 压缩方案（zstd / 旧 Deflate）

  @Test
  void headerAdvertisesZstdAndAcceptsLegacyDeflate() throws IOException {
    // 新写入：方案字节必须是 zstd 0x02，且与实际压缩算法一致
    byte[] header = BufferedLinearV3Format.encodeHeader(SEED);
    assertEquals(BufferedLinearV3Format.COMPRESSION_ZSTD, header[9], "新文件方案字节必须是 0x02(zstd)");
    assertEquals(BufferedLinearV3Format.COMPRESSION_ZSTD, BufferedLinearV3Format.currentCompression());
    assertEquals(BufferedLinearV3Format.COMPRESSION_ZSTD,
        BufferedLinearV3Format.decodeHeaderInfo(header).compression());

    // 旧文件：方案字节 0x01(deflate) 仍必须被接受（否则既有缓存会被误判损坏而删除）
    byte[] legacy = BufferedLinearV3Format.encodeHeader(SEED);
    legacy[9] = BufferedLinearV3Format.COMPRESSION_DEFLATE;
    BufferedLinearV3Format.Header info = BufferedLinearV3Format.decodeHeaderInfo(legacy);
    assertEquals(BufferedLinearV3Format.COMPRESSION_DEFLATE, info.compression());
    assertEquals(SEED, info.hashSeed());

    // 未知方案必须拒绝
    byte[] unknown = BufferedLinearV3Format.encodeHeader(SEED);
    unknown[9] = 0x03;
    assertThrows(IOException.class, () -> BufferedLinearV3Format.decodeHeaderInfo(unknown),
        "未知压缩方案必须拒绝");
  }

  @Test
  void zstdRoundTripForEmptyLargeAndIncompressiblePayloads() throws IOException {
    // 空负载
    assertArrayEquals(new byte[0],
        BufferedLinearV3Format.decompress(BufferedLinearV3Format.compress(new byte[0]), 0,
            BufferedLinearV3Format.COMPRESSION_ZSTD));

    // 大且可压缩的负载
    byte[] large = new byte[1 << 20];
    for (int i = 0; i < large.length; i++) {
      large[i] = (byte) (i % 7);
    }
    assertArrayEquals(large, BufferedLinearV3Format.decompress(
        BufferedLinearV3Format.compress(large), large.length,
        BufferedLinearV3Format.COMPRESSION_ZSTD));

    // 不可压缩的随机负载
    byte[] random = payload(64 * 1024);
    assertArrayEquals(random, BufferedLinearV3Format.decompress(
        BufferedLinearV3Format.compress(random), random.length,
        BufferedLinearV3Format.COMPRESSION_ZSTD));
  }

  @Test
  void legacyDeflateBytesRemainReadable() throws IOException {
    byte[] raw = BufferedLinearV3Format.encodeBucket(
        new BufferedLinearV3Format.Entry[] {
            new BufferedLinearV3Format.Entry(1L, 100L, 5, payload(300))}, SEED);
    byte[] legacyCompressed = deflate(raw);

    // 按旧方案 0x01 必须能解出原始 bucket 字节
    assertArrayEquals(raw, BufferedLinearV3Format.decompress(legacyCompressed, raw.length,
        BufferedLinearV3Format.COMPRESSION_DEFLATE));

    // 用错误的方案（zstd）去解 Deflate 字节必须失败，而不是返回脏数据
    assertThrows(IOException.class, () -> BufferedLinearV3Format.decompress(legacyCompressed,
        raw.length, BufferedLinearV3Format.COMPRESSION_ZSTD), "方案不符必须报错");
  }

  @Test
  void compressionSchemeMismatchIsRejected() throws IOException {
    byte[] raw = payload(8_000);
    byte[] zstd = BufferedLinearV3Format.compress(raw);
    assertThrows(IOException.class, () -> BufferedLinearV3Format.decompress(zstd, raw.length,
        BufferedLinearV3Format.COMPRESSION_DEFLATE), "把 zstd 当 Deflate 解必须报错");
  }

  /**
   * 体积对比（报告数据，允许在 CI 输出）：同一负载下 zstd 与旧 Deflate 的压缩后长度。
   * 不可压缩随机数据做参照，确认 zstd 在「可压缩」样本上不劣于 Deflate。
   */
  @Test
  void compressionSizeComparisonReport() throws IOException {
    byte[] compressible = new byte[256 * 1024];
    for (int i = 0; i < compressible.length; i++) {
      compressible[i] = (byte) ((i * 31) % 23);
    }
    byte[] incompressible = payload(256 * 1024);

    byte[] zstdCompressible = BufferedLinearV3Format.compress(compressible);
    byte[] deflateCompressible = deflate(compressible);
    byte[] zstdRandom = BufferedLinearV3Format.compress(incompressible);
    byte[] deflateRandom = deflate(incompressible);

    System.out.println("[体积对比] 可压缩 256KiB：原始=" + compressible.length
        + " zstd=" + zstdCompressible.length + " deflate=" + deflateCompressible.length);
    System.out.println("[体积对比] 随机 256KiB：原始=" + incompressible.length
        + " zstd=" + zstdRandom.length + " deflate=" + deflateRandom.length);

    assertTrue(zstdCompressible.length < compressible.length, "可压缩样本 zstd 必须能压小");
  }
}