package ua.grigo.charters.orders;

import java.util.BitSet;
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

/** Local player edits survive chunk unloads without requiring CoreProtect. */
final class ProjectSiteHistory implements Listener {
    private final NamespacedKey edits;

    ProjectSiteHistory(JavaPlugin plugin) {
        this.edits = new NamespacedKey(plugin, "project_edited_columns");
    }

    private static int column(Block block) {
        return (block.getX() & 15) * 16 + (block.getZ() & 15);
    }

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
        } else if (event.canBuild()) {
            mark(event.getBlockPlaced());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        mark(event.getBlock());
    }
}
