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

    private ProjectSitePlacer() {}

    static Location findSafePlotNear(World world, int anchorX, int anchorZ, int minRadius, int maxRadius) {
        if (world == null) return null;
        int minR = Math.max(2, minRadius);
        int maxR = Math.max(minR, maxRadius);
        for (int r = minR; r <= maxR; r += 2) {
            for (int dx = -r; dx <= r; dx += 2) {
                for (int dz = -r; dz <= r; dz += 2) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) < r - 1) continue;
                    int cx = anchorX + dx;
                    int cz = anchorZ + dz;
                    if (!allChunksLoaded(world, cx - 1, cz - 1, cx + 1, cz + 1)) continue;
                    var cells = samplePlot(world, cx, cz);
                    if (ProjectSiteGuard.evaluatePlot(cells).safe()) {
                        int maxY = cells.stream().mapToInt(ProjectSiteGuard.Cell::groundY).max()
                            .orElse(world.getHighestBlockYAt(cx, cz));
                        return new Location(world, cx, maxY + 1, cz);
                    }
                }
            }
        }
        return null;
    }

    private static boolean allChunksLoaded(World world, int minX, int minZ, int maxX, int maxZ) {
        for (int chX = minX >> 4; chX <= maxX >> 4; chX++) {
            for (int chZ = minZ >> 4; chZ <= maxZ >> 4; chZ++) {
                if (!world.isChunkLoaded(chX, chZ)) return false;
            }
        }
        return true;
    }

    private static List<ProjectSiteGuard.Cell> samplePlot(World world, int centerX, int centerZ) {
        var cells = new ArrayList<ProjectSiteGuard.Cell>(9);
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
                int gy = ground.getY();
                boolean hasTile = ground.getState() instanceof TileState;
                var above = new ArrayList<String>(3);
                for (int dy = 1; dy <= 3 && gy + dy <= maxWorldY; dy++) {
                    Block ab = world.getBlockAt(x, gy + dy, z);
                    if (ab.getState() instanceof TileState) hasTile = true;
                    above.add(ab.getType().name());
                }
                cells.add(new ProjectSiteGuard.Cell(gy, ground.getType().name(), above, hasTile));
            }
        }
        return cells;
    }

    static void placeLandmark(Location center, String kind) {
        World world = center.getWorld();
        if (world == null) return;
        int cx = center.getBlockX();
        int y = center.getBlockY();
        int cz = center.getBlockZ();

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                Block floor = world.getBlockAt(cx + dx, y - 1, cz + dz);
                if (floor.getType().isAir() || ProjectSiteGuard.isClearAirOrFlora(floor.getType().name())) {
                    floor.setType(Material.COBBLESTONE, false);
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
    }
}
