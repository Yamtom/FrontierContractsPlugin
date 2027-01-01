package ua.grigo.charters.orders;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.TileState;
import org.bukkit.block.data.Directional;

/**
 * Безпечний Bukkit-адаптер для {@link ProjectSiteGuard}: шукає вільну природну ділянку {@code 3×3}
 * лише у вже завантажених чанках і ставить компактну пам'ятну споруду завершеного проєкту.
 */
final class ProjectSitePlacer {

    private final ProjectSiteHistory history;

    ProjectSitePlacer(ProjectSiteHistory history) { this.history = history; }

    private record Plot(Location center, List<ProjectSiteGuard.Cell> cells, ProjectSiteGuard.CheckResult result) {}

    List<Location> findSafePlotsNear(World world, int anchorX, int anchorZ, int limit) {
        var plots = new ArrayList<Location>();
        for (int r = 3; r <= 18; r++) {
            for (int dx = -r; dx <= r; dx += 2) {
                for (int dz = -r; dz <= r; dz += 2) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    var plot = inspect(world, anchorX + dx, anchorZ + dz);
                    if (!plot.result().safe()) continue;
                    plots.add(plot.center());
                    if (plots.size() == limit) return plots;
                }
            }
        }
        return plots;
    }

    Location safePlot(World world, int x, int z) {
        var plot = inspect(world, x, z);
        if (!plot.result().safe()) throw new IllegalArgumentException("Ділянка відхилена: " + plot.result().reasonUk() + ".");
        return plot.center();
    }

    private Plot inspect(World world, int x, int z) {
        if (!allChunksLoaded(world, x - 1, z - 1, x + 1, z + 1)) {
            return new Plot(null, List.of(), new ProjectSiteGuard.CheckResult(false, "чанки розвантажені"));
        }
        var cells = samplePlot(world, x, z);
        int maxY = cells.stream().mapToInt(ProjectSiteGuard.Cell::groundY).max().orElseThrow();
        var result = maxY + 3 >= world.getMaxHeight()
            ? new ProjectSiteGuard.CheckResult(false, "ділянка біля верхньої межі світу")
            : ProjectSiteGuard.evaluatePlot(cells);
        return new Plot(new Location(world, x, maxY + 1, z), cells, result);
    }

    private static boolean allChunksLoaded(World world, int minX, int minZ, int maxX, int maxZ) {
        for (int chX = minX >> 4; chX <= maxX >> 4; chX++) {
            for (int chZ = minZ >> 4; chZ <= maxZ >> 4; chZ++) {
                if (!world.isChunkLoaded(chX, chZ)) return false;
            }
        }
        return true;
    }

    private List<ProjectSiteGuard.Cell> samplePlot(World world, int centerX, int centerZ) {
        var cells = new ArrayList<ProjectSiteGuard.Cell>(9);
        var grounds = new ArrayList<Block>(9);
        int minWorldY = world.getMinHeight();
        int maxWorldY = world.getMaxHeight() - 1;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int x = centerX + dx;
                int z = centerZ + dz;
                int topY = Math.min(maxWorldY, Math.max(minWorldY, world.getHighestBlockYAt(x, z)));
                Block top = world.getBlockAt(x, topY, z);
                Block ground = ProjectSiteGuard.isClearAirOrFlora(top.getType().name()) && topY > minWorldY
                    ? world.getBlockAt(x, topY - 1, z)
                    : top;
                grounds.add(ground);
            }
        }
        int top = grounds.stream().mapToInt(Block::getY).max().orElseThrow();
        for (Block ground : grounds) {
            int gy = ground.getY();
            boolean hasTile = ground.getState() instanceof TileState;
            var above = new ArrayList<String>();
            int ceiling = Math.min(maxWorldY, Math.min(top, gy + ProjectSiteGuard.MAX_RELIEF) + 3);
            for (int y = gy + 1; y <= ceiling; y++) {
                Block block = world.getBlockAt(ground.getX(), y, ground.getZ());
                if (block.getState() instanceof TileState) hasTile = true;
                above.add(block.getType().name());
            }
            cells.add(new ProjectSiteGuard.Cell(gy, ground.getType().name(), above, hasTile, history.edited(ground)));
        }
        return cells;
    }

    /** Re-read terrain and local edits immediately before the first world write. */
    boolean placeLandmark(Location center, String kind) {
        World world = center.getWorld();
        int cx = center.getBlockX();
        int y = center.getBlockY();
        int cz = center.getBlockZ();
        var plot = inspect(world,cx,cz);
        if (!plot.result().safe() || plot.center().getBlockY()!=y) return false;

        int index = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int groundY = plot.cells().get(index++).groundY();
                for (int foundation = groundY + 1; foundation < y; foundation++) {
                    world.getBlockAt(cx + dx, foundation, cz + dz).setType(Material.COBBLESTONE, false);
                }
                for (int dy = 0; dy <= 2; dy++) {
                    world.getBlockAt(cx + dx, y + dy, cz + dz).setType(Material.AIR, false);
                }
            }
        }

        if (Project.BAKERY.equals(kind)) {
            world.getBlockAt(cx, y - 1, cz).setType(Material.BRICKS, false);
            world.getBlockAt(cx - 1, y - 1, cz - 1).setType(Material.BRICKS, false);
            world.getBlockAt(cx + 1, y - 1, cz - 1).setType(Material.BRICKS, false);
            world.getBlockAt(cx, y, cz - 1).setType(Material.BRICKS, false);
            world.getBlockAt(cx, y + 1, cz - 1).setType(Material.BRICKS, false);
            Block smoker = world.getBlockAt(cx, y, cz);
            smoker.setType(Material.SMOKER, false);
            if (smoker.getBlockData() instanceof Directional dir) {
                dir.setFacing(BlockFace.SOUTH);
                smoker.setBlockData(dir, false);
            }
            world.getBlockAt(cx - 1, y, cz).setType(Material.OAK_PLANKS, false);
            world.getBlockAt(cx + 1, y, cz).setType(Material.OAK_PLANKS, false);
            world.getBlockAt(cx - 1, y + 1, cz).setType(Material.LANTERN, false);
            world.getBlockAt(cx + 1, y, cz - 1).setType(Material.HAY_BLOCK, false);
        } else {
            world.getBlockAt(cx, y - 1, cz).setType(Material.STONE_BRICKS, false);
            world.getBlockAt(cx - 1, y, cz - 1).setType(Material.OAK_LOG, false);
            world.getBlockAt(cx + 1, y, cz - 1).setType(Material.OAK_LOG, false);
            world.getBlockAt(cx - 1, y, cz + 1).setType(Material.OAK_LOG, false);
            world.getBlockAt(cx + 1, y, cz + 1).setType(Material.OAK_LOG, false);
            world.getBlockAt(cx, y, cz).setType(Material.BARREL, false);
            world.getBlockAt(cx, y, cz - 1).setType(Material.BARREL, false);
            world.getBlockAt(cx - 1, y, cz).setType(Material.HAY_BLOCK, false);
            world.getBlockAt(cx + 1, y, cz).setType(Material.HAY_BLOCK, false);
            world.getBlockAt(cx, y + 1, cz).setType(Material.LANTERN, false);
        }
        return true;
    }
}
