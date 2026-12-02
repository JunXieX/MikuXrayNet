package net.mikumc.mikuxraynet.antixray;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 补发包的分段与协议编码（纯逻辑，离线可跑）。
 *
 * <p>分段决定「一个 MULTI_BLOCK_CHANGE 只承载一个 section」这条协议约束能否成立：旧实现把整列塞进一次
 * Paper 调用，跨段时整包被拒，只能退化成昂贵的整列刷新。编码必须与 {@link SectionCoords} 同源，
 * 否则补发会把方块画到错误位置（负坐标最容易写错：段原点用算术右移，段内偏移用掩码）。
 */
class ReplayPacketSenderTest {

  @Test
  void groupSplitsBySectionKeepingInputOrder() {
    int[] cells = {
        0, 64, 0,        // section (0,4,0)
        0, 80, 0,        // section (0,5,0)
        1, 64, 1,        // section (0,4,0)
    };
    List<ReplayPacketSender.SectionBatch> batches = ReplayPacketSender.group(cells, 3);

    assertEquals(2, batches.size(), "两个 section 必须切成两个包");
    ReplayPacketSender.SectionBatch first = batches.get(0);
    assertEquals(0, first.sectionX);
    assertEquals(4, first.sectionY);
    assertEquals(0, first.sectionZ);
    assertArrayEquals(new int[] {0, 2}, first.sourceIndices, "段内保持输入顺序");

    ReplayPacketSender.SectionBatch second = batches.get(1);
    assertEquals(5, second.sectionY);
    assertArrayEquals(new int[] {1}, second.sourceIndices, "段间按首次出现顺序");
  }

  @Test
  void groupHonoursCountAndBounds() {
    assertTrue(ReplayPacketSender.group(null, 3).isEmpty());
    assertTrue(ReplayPacketSender.group(new int[] {0, 0, 0}, 0).isEmpty());
    assertTrue(ReplayPacketSender.group(new int[] {0, 0, 0}, 2).isEmpty(),
        "cells 长度不足 count*3 时必须拒绝（宁可整列刷新，也不能越界读）");

    int[] cells = {0, 64, 0, 16, 64, 0, 32, 64, 0};
    List<ReplayPacketSender.SectionBatch> batches = ReplayPacketSender.group(cells, 2);
    int total = 0;
    for (ReplayPacketSender.SectionBatch batch : batches) {
      total += batch.size();
    }
    assertEquals(2, total, "只处理前 count 格");
  }

  @Test
  void negativeCoordinatesUseFloorSectionAndMaskedOffset() {
    int[] cells = {-1, -1, -1, -16, 70, 15};
    List<ReplayPacketSender.SectionBatch> batches = ReplayPacketSender.group(cells, 2);
    assertEquals(2, batches.size());

    ReplayPacketSender.SectionBatch negative = batches.get(0);
    assertEquals(-1, negative.sectionX);
    assertEquals(-1, negative.sectionY);
    assertEquals(-1, negative.sectionZ);

    assertEncodesToSameCell(negative, cells);
    assertEncodesToSameCell(batches.get(1), cells);
  }

  @Test
  void positionsUseTheSingleProtocolEncoding() {
    int[] cells = {0, 64, 0, 15, 79, 15, -1, -64, -1, 123, 70, -45};
    List<ReplayPacketSender.SectionBatch> batches = ReplayPacketSender.group(cells, 4);
    for (ReplayPacketSender.SectionBatch batch : batches) {
      short[] positions = ReplayPacketSender.positions(batch, cells);
      assertEquals(batch.size(), positions.length);
      for (int i = 0; i < positions.length; i++) {
        int index = batch.sourceIndices[i];
        int x = cells[index * 3];
        int y = cells[index * 3 + 1];
        int z = cells[index * 3 + 2];
        assertEquals(SectionCoords.pack(x, y, z), SectionCoords.unsigned(positions[i]),
            "段内编码必须与协议唯一实现同源");
      }
    }
  }

  private static void assertEncodesToSameCell(ReplayPacketSender.SectionBatch batch, int[] cells) {
    short[] positions = ReplayPacketSender.positions(batch, cells);
    for (int i = 0; i < positions.length; i++) {
      int index = batch.sourceIndices[i];
      int packed = SectionCoords.unsigned(positions[i]);
      assertEquals(cells[index * 3], batch.sectionX * 16 + SectionCoords.x(packed),
          "段原点 + 段内偏移必须还原绝对 X（负坐标最容易错）");
      assertEquals(cells[index * 3 + 1], batch.sectionY * 16 + SectionCoords.y(packed));
      assertEquals(cells[index * 3 + 2], batch.sectionZ * 16 + SectionCoords.z(packed));
    }
  }
}
