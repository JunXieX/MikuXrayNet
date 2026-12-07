package qa.airsand;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/** Isolated QA-only client block display fixture. No world or third-party plugin state is modified. */
public final class AirSandFixture extends JavaPlugin implements BasicCommand {
  private final AtomicLong sequence = new AtomicLong();

  @Override
  public void onEnable() {
    getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
        event.registrar().register("airsand", "Single-player client block display QA fixture", List.of("qasand"), this));
    getLogger().info("QA fixture enabled; commands: send/read/clear; no world writes");
  }

  @Override
  public void execute(CommandSourceStack source, String[] args) {
    if (!source.getSender().isOp()) {
      source.getSender().sendMessage("operator required");
      return;
    }
    if (args.length != 6 || !(args[0].equals("send") || args[0].equals("read") || args[0].equals("clear"))) {
      source.getSender().sendMessage("usage: /airsand <send|read|clear> <world> <player> <x> <y> <z>");
      return;
    }
    final String operation = args[0];
    final World world = Bukkit.getWorld(args[1]);
    final Player player = Bukkit.getPlayerExact(args[2]);
    if (world == null || player == null || !player.isOnline()) {
      source.getSender().sendMessage("world or online player not found");
      return;
    }
    final int x;
    final int y;
    final int z;
    try {
      x = Integer.parseInt(args[3]);
      y = Integer.parseInt(args[4]);
      z = Integer.parseInt(args[5]);
    } catch (NumberFormatException ex) {
      source.getSender().sendMessage("coordinates must be integers");
      return;
    }
    final long id = sequence.incrementAndGet();
    source.getSender().sendMessage("QA fixture queued id=" + id + " operation=" + operation);
    Bukkit.getRegionScheduler().run(this, world, x >> 4, z >> 4, ignored ->
        readThenAct(operation, id, world, player, x, y, z));
  }

  private void readThenAct(String operation, long id, World world, Player player, int x, int y, int z) {
    if (!world.isChunkLoaded(x >> 4, z >> 4)) {
      getLogger().info("QA_FIXTURE_SKIPPED id=" + id + " reason=UNLOADED " + position(world, x, y, z));
      return;
    }
    BlockData before = world.getBlockData(x, y, z);
    getLogger().info("QA_FIXTURE_BEFORE id=" + id + " operation=" + operation + " "
        + position(world, x, y, z) + " blockData=" + before.getAsString());
    if (operation.equals("read")) {
      getLogger().info("QA_FIXTURE_READ_ONLY id=" + id + " blockData=" + before.getAsString());
      return;
    }
    if (operation.equals("send") && !before.getMaterial().isAir()) {
      getLogger().info("QA_FIXTURE_SKIPPED id=" + id + " reason=NON_AIR blockData=" + before.getAsString());
      return;
    }
    BlockData displayed = operation.equals("send") ? Material.SAND.createBlockData() : before;
    player.getScheduler().run(this, ignored ->
        deliver(operation, id, world, player, x, y, z, displayed), null);
  }

  private void deliver(String operation, long id, World world, Player player, int x, int y, int z,
      BlockData displayed) {
    if (!player.isOnline() || player.getWorld() != world) {
      getLogger().info("QA_FIXTURE_SKIPPED id=" + id + " reason=RETIRED_OR_WORLD_IDENTITY_CHANGED");
      return;
    }
    player.sendBlockChange(new Location(world, x, y, z), displayed);
    getLogger().info("QA_FIXTURE_SENT_ONCE id=" + id + " player=" + player.getName() + " "
        + position(world, x, y, z) + " displayed=" + displayed.getAsString());
    Bukkit.getRegionScheduler().run(this, world, x >> 4, z >> 4, ignored -> {
      if (!world.isChunkLoaded(x >> 4, z >> 4)) {
        getLogger().info("QA_FIXTURE_AFTER_UNLOADED id=" + id);
        return;
      }
      BlockData after = world.getBlockData(x, y, z);
      getLogger().info("QA_FIXTURE_AFTER id=" + id + " operation=" + operation + " "
          + position(world, x, y, z) + " blockData=" + after.getAsString());
    });
  }

  private static String position(World world, int x, int y, int z) {
    return "world=" + world.getName() + " worldIdentity=" + System.identityHashCode(world)
        + " xyz=" + x + "," + y + "," + z;
  }
}
