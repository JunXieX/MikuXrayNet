package net.mikumc.mikuxraynet.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.mikumc.mikuxraynet.config.AntiXrayConfig.Dimension;
import net.mikumc.mikuxraynet.config.AntiXrayConfig.EffectiveObfuscation;
import net.mikumc.mikuxraynet.config.AntiXrayConfig.ObfuscationMode;
import net.mikumc.mikuxraynet.config.AntiXrayConfig.ReplacementBand;
import net.mikumc.mikuxraynet.config.AntiXrayConfig.WorldOverride;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class ConfigSnapshotTest {

  @Test
  void parsedWeightsAndOcclusionStayConsistentWithFingerprint() throws Exception {
    YamlConfiguration yaml = new YamlConfiguration();
    yaml.loadFromString("""
        dimensions:
          normal:
            replacement-weights: {tuff: 3, stone: 7}
        world-overrides:
          hub:
            hide-blocks: []
          mine:
            replacement-weights: {basalt: 9, stone: 1}
            replacement-bands:
              - weights: {tuff: 1}
        occlusion:
          extra-occluding: [stone, basalt]
          extra-non-occluding: [dirt]
        """);
    AntiXrayConfig config = AntiXrayConfig.from(yaml);
    int hash = config.configHash();
    EffectiveObfuscation normal = config.dimensionEffective(Dimension.NORMAL);
    WorldOverride hub = config.worldOverrides().get(config.matchOverride("hub"));
    WorldOverride mine = config.worldOverrides().get(config.matchOverride("mine"));
    assertNull(hub.replacementWeights());
    assertTrue(hub.hideBlocks().isEmpty());
    assertNull(mine.hideBlocks());
    assertEquals(List.of("tuff", "stone"), List.copyOf(normal.replacementWeights().keySet()));
    assertEquals(List.of("basalt", "stone"), List.copyOf(mine.replacementWeights().keySet()));
    assertEquals(List.of("stone", "basalt"), List.copyOf(config.occlusion().extraOccluding()));
    assertThrows(UnsupportedOperationException.class, () -> normal.replacementWeights().clear());
    assertThrows(UnsupportedOperationException.class,
        () -> mine.replacementWeights().entrySet().iterator().next().setValue(0));
    assertThrows(UnsupportedOperationException.class,
        () -> mine.replacementBands().getFirst().weights().put("stone", 1));
    assertThrows(UnsupportedOperationException.class, () -> config.occlusion().extraOccluding().clear());
    assertThrows(UnsupportedOperationException.class,
        () -> config.occlusion().extraNonOccluding().add("stone"));
    assertEquals(normal.replacementWeights(),
        config.overrideEffective(config.matchOverride("hub"), Dimension.NORMAL).replacementWeights());
    assertEquals(hash, AntiXrayConfig.from(yaml).configHash());
  }

  @Test
  void recordsDetachFromMutableConstructorArguments() {
    var names = new ArrayList<>(List.of("diamond_ore"));
    var weights = new LinkedHashMap<>(Map.of("stone", 5));
    var band = new ReplacementBand(0, 10, weights);
    var bands = new ArrayList<>(List.of(band));
    var override = new WorldOverride("mine", null, null, names, weights, bands, null, null, null, null);
    var effective = new EffectiveObfuscation(names, weights, bands, 0, 10, ObfuscationMode.ALL, false);
    var occluding = new LinkedHashSet<>(List.of("stone"));
    var occlusion = new AntiXrayConfig.Occlusion(occluding, Set.of());
    var whitelist = new LinkedHashSet<>(List.of("armor_stand"));
    var packets = new BandwidthConfig.EntityPackets(true, true, whitelist);

    names.clear();
    weights.clear();
    bands.clear();
    occluding.clear();
    whitelist.clear();
    assertEquals(List.of("diamond_ore"), override.hideBlocks());
    assertEquals(List.of("diamond_ore"), effective.hideBlocks());
    assertEquals(Map.of("stone", 5), band.weights());
    assertEquals(band.weights(), override.replacementWeights());
    assertEquals(band.weights(), effective.replacementWeights());
    assertEquals(List.of(band), override.replacementBands());
    assertEquals(List.of(band), effective.replacementBands());
    assertEquals(Set.of("stone"), occlusion.extraOccluding());
    assertEquals(Set.of("armor_stand"), packets.whitelist());
    assertThrows(UnsupportedOperationException.class, () -> packets.whitelist().clear());
  }
}
