package net.mikumc.mikuxraynet.occlusion;

/**
 * 纯内存体素遍历射线（3D DDA / Amanatides–Woo）：沿一条线段逐格穿过它真正经过的方块，
 * 统计途中「遮挡」的方块数，据此判定是否被完全挡住。
 *
 * <p><b>为什么必须是 DDA 而不是定长步进</b>:定长步进（每步固定 1 格）会斜穿角落时<b>跳过</b>方块，
 * 漏掉的那一格若正好是墙，射线就会被判成「通畅」——调用方据此把墙后的伪装矿还原，等于隔墙透视。
 * DDA 按「下一个轴向格边界」推进，路径经过的每一格都会恰好访问一次，不漏也不重。
 *
 * <p><b>判定语义</b>：{@code maxOccluding} 是「允许穿过的最大遮挡方块数」。途中遮挡数超过它即判
 * 「不通畅」（{@code false}）；否则判「通畅」（{@code true}）。取 {@code maxOccluding = 0} 即
 * 「路径上不能有任何遮挡方块」——最严格，是本项目接线时的默认取值。起点所在格与终点所在格都不参与
 * 判定（起点是观察者、终点是目标方块本体）。
 *
 * <p><b>数据来源</b>：{@link Lookup}（生产由 {@link OcclusionStore} 实现）。查不到 section
 * （返回 {@code null}）按「该处不遮挡」处理，与「整段全不遮挡」等价；显形侧由调用方包成
 * 「缺数据 = 遮挡」的严格视图（见 {@code BitmapVisibility#strictSection}）。
 *
 * <p>游标和段缓存均为方法局部变量。可复用同一实例，不保留上轮查询的仓库或视图。
 */
public final class OcclusionRay {

  /** 遮挡数据来源：由「section 坐标」取得该段的遮挡视图；查不到返回 {@code null}。 */
  @FunctionalInterface
  public interface Lookup {
    SectionOcclusion section(int chunkX, int sectionY, int chunkZ);
  }

  /**
   * 判定从起点到终点是否通畅（能看到）。
   *
   * @param lookup                   遮挡数据来源
   * @param startX/Y/Z               起点（观察者眼睛）
   * @param endX/Y/Z                 终点（目标点）
   * @param maxOccluding             允许穿过的最大遮挡方块数（0 = 最严格）
   * @param alwaysVisibleRadiusSquared 「恒可见」半径的平方：起点到终点距离不超过它时直接判通畅
   * @param maxRadiusSquared         最远射线距离的平方：超过它直接判不通畅（不遍历）
   * @return true = 通畅（未被完全遮挡）
   */
  public boolean hasLineOfSight(Lookup lookup, double startX, double startY, double startZ,
      double endX, double endY, double endZ, int maxOccluding,
      double alwaysVisibleRadiusSquared, double maxRadiusSquared) {
    double dx = endX - startX;
    double dy = endY - startY;
    double dz = endZ - startZ;
    double lengthSquared = dx * dx + dy * dy + dz * dz;
    if (lengthSquared <= alwaysVisibleRadiusSquared) {
      return true;
    }
    if (lengthSquared > maxRadiusSquared) {
      return false;
    }
    double length = Math.sqrt(lengthSquared);
    if (length <= 1.0E-12D) {
      return true;
    }

    double dirX = dx / length;
    double dirY = dy / length;
    double dirZ = dz / length;

    int x = (int) Math.floor(startX);
    int y = (int) Math.floor(startY);
    int z = (int) Math.floor(startZ);
    int endBlockX = (int) Math.floor(endX);
    int endBlockY = (int) Math.floor(endY);
    int endBlockZ = (int) Math.floor(endZ);
    if (x == endBlockX && y == endBlockY && z == endBlockZ) {
      return true;
    }

    // 终点恰好在负向格界时，该轴可能不需要跨格。只沿未抵达终点格的轴推进。
    int stepX = Integer.compare(endBlockX, x);
    int stepY = Integer.compare(endBlockY, y);
    int stepZ = Integer.compare(endBlockZ, z);
    double tDeltaX = stepX == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0D / dirX);
    double tDeltaY = stepY == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0D / dirY);
    double tDeltaZ = stepZ == 0 ? Double.POSITIVE_INFINITY : Math.abs(1.0D / dirZ);
    double tMaxX = stepX == 0 ? Double.POSITIVE_INFINITY
        : boundaryDistance(startX, x, stepX) / Math.abs(dirX);
    double tMaxY = stepY == 0 ? Double.POSITIVE_INFINITY
        : boundaryDistance(startY, y, stepY) / Math.abs(dirY);
    double tMaxZ = stepZ == 0 ? Double.POSITIVE_INFINITY
        : boundaryDistance(startZ, z, stepZ) / Math.abs(dirZ);

    // 每次仅跨一个格界。最后一步进入目标格，无须查询。并列时保持原有 X、Y、Z 顺序。
    long remaining = Math.abs((long) endBlockX - x) + Math.abs((long) endBlockY - y)
        + Math.abs((long) endBlockZ - z);
    int viewChunkX = Integer.MIN_VALUE; // 方块坐标右移 4 位后不可能等于该值
    int viewSectionY = 0;
    int viewChunkZ = 0;
    SectionOcclusion section = null;
    int occluded = 0;
    while (--remaining > 0) {
      if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
        x += stepX;
        tMaxX = x == endBlockX ? Double.POSITIVE_INFINITY : tMaxX + tDeltaX;
      } else if (tMaxY <= tMaxZ) {
        y += stepY;
        tMaxY = y == endBlockY ? Double.POSITIVE_INFINITY : tMaxY + tDeltaY;
      } else {
        z += stepZ;
        tMaxZ = z == endBlockZ ? Double.POSITIVE_INFINITY : tMaxZ + tDeltaZ;
      }
      int chunkX = x >> 4;
      int sectionY = y >> 4;
      int chunkZ = z >> 4;
      if (chunkX != viewChunkX || sectionY != viewSectionY || chunkZ != viewChunkZ) {
        viewChunkX = chunkX;
        viewSectionY = sectionY;
        viewChunkZ = chunkZ;
        section = lookup == null ? null : lookup.section(chunkX, sectionY, chunkZ);
      }
      if (section != null && section.isOccluding(x, y, z)) {
        occluded++;
        if (occluded > maxOccluding) {
          return false;
        }
      }
    }
    return occluded <= maxOccluding;
  }

  /** 便捷入口（每次新建实例）：适合测试与低频调用；热路径请复用实例。 */
  public static boolean lineOfSight(Lookup lookup, double startX, double startY, double startZ,
      double endX, double endY, double endZ, int maxOccluding,
      double alwaysVisibleRadiusSquared, double maxRadiusSquared) {
    return new OcclusionRay().hasLineOfSight(lookup, startX, startY, startZ, endX, endY, endZ,
        maxOccluding, alwaysVisibleRadiusSquared, maxRadiusSquared);
  }

  /** 从起点沿步进方向到所在格边界的距离，负向从整数格界起步时可能为 0。 */
  private static double boundaryDistance(double start, int cell, int step) {
    return step > 0 ? (cell + 1.0D - start) : (start - cell);
  }
}
