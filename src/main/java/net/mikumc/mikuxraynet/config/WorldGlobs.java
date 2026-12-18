package net.mikumc.mikuxraynet.config;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;

/** 世界黑名单和逐世界覆盖共用的匹配索引。下标始终指向配置的声明序。 */
final class WorldGlobs {

  private static final int RESULT_CACHE_MAX = 4096;
  private static final WorldGlobs EMPTY = new WorldGlobs(Map.of(), List.of());

  private record Glob(int index, int length, Pattern regex) {
  }

  private final Map<String, Integer> exact;
  private final List<Glob> globs;
  // 只缓存与维度无关的下标（含未命中 -1）。新配置持有新索引，重载时无需清理旧实例。
  private final ConcurrentHashMap<String, Integer> results = new ConcurrentHashMap<>();

  private WorldGlobs(Map<String, Integer> exact, List<Glob> globs) {
    this.exact = Map.copyOf(exact);
    this.globs = List.copyOf(globs);
  }

  /** 复用覆盖段已编译的正则。仅对通配索引做稳定排序，等长时保留声明顺序。 */
  static <T> WorldGlobs index(List<T> rules, Function<T, String> patternOf,
      Function<T, Pattern> globOf) {
    if (rules.isEmpty()) {
      return EMPTY;
    }
    Map<String, Integer> exact = new HashMap<>();
    List<Glob> globs = new ArrayList<>();
    for (int i = 0; i < rules.size(); i++) {
      T rule = rules.get(i);
      String pattern = patternOf.apply(rule);
      // 与 WorldOverride.exactMatches 一致，世界名与模式原文相等时总是优先。
      exact.putIfAbsent(pattern, i);
      Pattern glob = globOf.apply(rule);
      if (glob != null) {
        globs.add(new Glob(i, pattern.length(), glob));
      }
    }
    globs.sort(Comparator.comparingInt(Glob::length).reversed());
    return new WorldGlobs(exact, globs);
  }

  /** 精确名优先，其次取最长通配。纯精确名配置不缓存动态世界名。 */
  int match(String worldName) {
    if (worldName == null || exact.isEmpty()) {
      return -1;
    }
    if (globs.isEmpty()) {
      return exact.getOrDefault(worldName, -1);
    }
    Integer cached = results.get(worldName);
    if (cached != null) {
      return cached;
    }
    Integer index = exact.get(worldName);
    int result = index == null ? matchGlob(worldName) : index;
    // 同名并发首查可重复计算。动态建图导致世界名过多时清空，随后按需重新匹配。
    if (results.size() >= RESULT_CACHE_MAX) {
      results.clear();
    }
    results.put(worldName, result);
    return result;
  }

  private int matchGlob(String worldName) {
    for (Glob glob : globs) {
      if (glob.regex().matcher(worldName).matches()) {
        return glob.index();
      }
    }
    return -1;
  }

  /**
   * 仅星号是通配符。逐段用 Pattern.quote 转义，连字面量 {@code \E} 也能安全匹配。
   * 中间片段后面还有星号，取最早命中即可给后续片段留下最大空间。原子组阻止失败时
   * 反复回溯到前面的星号。末段仍需对齐串尾，连续星号只编译一次。
   */
  static Pattern compile(String pattern) {
    int star = pattern.indexOf('*');
    if (star < 0) {
      return null;
    }
    StringBuilder regex = new StringBuilder(Pattern.quote(pattern.substring(0, star)));
    while (true) {
      int start = star + 1;
      star = pattern.indexOf('*', start);
      if (star < 0) {
        regex.append(".*").append(Pattern.quote(pattern.substring(start)));
        return Pattern.compile(regex.toString());
      }
      if (star > start) {
        regex.append("(?>.*?").append(Pattern.quote(pattern.substring(start, star))).append(')');
      }
    }
  }
}
