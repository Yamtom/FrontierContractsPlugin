package ua.grigo.charters.orders;

import java.lang.reflect.Method;
import java.util.BitSet;
import java.util.List;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/** Local player edits survive chunk unloads. CoreProtect can also report older edits. */
final class ProjectSiteHistory implements Listener {
    private static final int LOOKBACK_SECONDS = 90 * 86400;
    private final NamespacedKey edits;
    private final JavaPlugin plugin;

    ProjectSiteHistory(JavaPlugin plugin) {
        this.plugin = plugin;
        edits = new NamespacedKey(plugin, "project_edited_columns");
    }

    private static int column(Block block) { return (block.getX() & 15) * 16 + (block.getZ() & 15); }

    private void mark(Block block) {
        var tags = block.getChunk().getPersistentDataContainer();
        var columns = BitSet.valueOf(tags.getOrDefault(edits, PersistentDataType.LONG_ARRAY, new long[0]));
        if (columns.get(column(block))) return;
        columns.set(column(block));
        tags.set(edits, PersistentDataType.LONG_ARRAY, columns.toLongArray());
    }

    boolean edited(Block block) {
        var data = block.getChunk().getPersistentDataContainer().get(edits, PersistentDataType.LONG_ARRAY);
        return data != null && BitSet.valueOf(data).get(column(block));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (event instanceof BlockMultiPlaceEvent multi) {
            multi.getReplacedBlockStates().forEach(state -> mark(state.getBlock()));
        } else if (event.canBuild()) mark(event.getBlockPlaced());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) { mark(event.getBlock()); }

    /** Resolve on the server thread. Lookups run off the server thread. */
    CoreProtect coreProtect() {
        var provider = plugin.getServer().getPluginManager().getPlugin("CoreProtect");
        if (provider == null || !provider.isEnabled()) return null;
        try {
            var api = provider.getClass().getMethod("getAPI").invoke(provider);
            if (api == null || !Boolean.TRUE.equals(api.getClass().getMethod("isEnabled").invoke(api))) {
                return new CoreProtect(null, null);
            }
            var lookup = api.getClass().getMethod("performLookup", int.class, List.class, List.class,
                List.class, List.class, List.class, int.class, Location.class);
            return new CoreProtect(api, lookup);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            return new CoreProtect(null, null);
        }
    }

    record CoreProtect(Object api, Method lookup) {
        ProjectSiteGuard.History check(Location plot) {
            if (lookup == null) return ProjectSiteGuard.History.UNAVAILABLE;
            try {
                Object result = lookup.invoke(api, LOOKBACK_SECONDS, null, null, null, null,
                    List.of(0, 1), 4, plot.clone().subtract(0, 1, 0));
                return ProjectSiteGuard.historyResult(result);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                return ProjectSiteGuard.History.UNAVAILABLE;
            }
        }
    }
}
