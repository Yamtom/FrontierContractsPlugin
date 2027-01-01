package ua.grigo.charters.orders;

import java.util.ArrayList;
import java.util.Set;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.TileState;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.Item;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Projectile;
import org.bukkit.util.BoundingBox;

/**
 * Оглядає світ за правилами {@link ProjectSiteGuard}: шукає вільну природну ділянку {@code 3×3} і ставить на ній
 * споруду завершеного проєкту. Єдиний клас плагіна, що міняє блоки світу.
 */
final class ProjectSitePlacer {

    /** Як далеко від дзвона шукати ділянку. */
    static final int SEARCH = 18;
    /** Центр споруди, один блок до її краю й ще один до чужого. */
    static final int REACH = 2;
    /** Як далеко від центра видно загорожу навколо ділянки. */
    static final int SIGHT = 7;

    /** Бережемо село від споруди на скелі над ним. */
    private static final int CLIMB = 8;

    /** Або місце для споруди, або причина, чому тут будувати не можна. later — місце, з якого хтось скоро піде. */
    record Plot(Location at, String problem, Location later) {
        Plot(Location at, String problem) { this(at, problem, null); }
    }

    private ProjectSitePlacer() {}

    /** Незавантажене село не оглядаємо: решта його могла б бути придатною. */
    static boolean loaded(World world, int x, int z, int radius) {
        for (int chX = (x - radius) >> 4; chX <= (x + radius) >> 4; chX++) {
            for (int chZ = (z - radius) >> 4; chZ <= (z + radius) >> 4; chZ++) {
                if (!world.isChunkLoaded(chX, chZ)) return false;
            }
        }
        return true;
    }

    /** Найближче до дзвона місце. Без місця — зайнята кимось ділянка, яку варто перевірити згодом, або null. */
    static Plot findSafePlotNear(Location bell, Set<BlockHistory.Spot> edited) {
        return findSafePlotNear(bell, edited, null);
    }

    static Plot findSafePlotNear(Location bell, Set<BlockHistory.Spot> edited, ProjectSiteHistory localHistory) {
        Plot later = null;
        for (int r = 3; r <= SEARCH; r += 2) {
            for (int dx = -r; dx <= r; dx += 2) {
                for (int dz = -r; dz <= r; dz += 2) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) < r - 1) continue;
                    var plot = inspect(bell.getWorld(), bell.getBlockX() + dx, bell.getBlockZ() + dz, edited, localHistory);
                    var place = plot.at() != null ? plot.at() : plot.later();
                    if (place == null || Math.abs(place.getBlockY() - bell.getBlockY()) > CLIMB) continue;
                    if (plot.at() != null) return plot;
                    if (later == null) later = plot;
                }
            }
        }
        return later;
    }

    /** Чи стоїть тут споруда, яку плагін колись узявся ставити. */
    static boolean stands(World world, int x, int y, int z, String kind) {
        return world.getBlockAt(x, y, z).getType() == (Project.BAKERY.equals(kind) ? Material.SMOKER : Material.BARREL);
    }

    static Plot inspect(World world, int centerX, int centerZ, Set<BlockHistory.Spot> edited) {
        return inspect(world, centerX, centerZ, edited, null);
    }

    static Plot inspect(World world, int centerX, int centerZ, Set<BlockHistory.Spot> edited, ProjectSiteHistory localHistory) {
        var cells = new ArrayList<ProjectSiteGuard.Cell>(9);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int x = centerX + dx;
                int z = centerZ + dz;
                Block ground = world.getHighestBlockAt(x, z);
                // Висока трава займає два блоки.
                while (ground.getY() > world.getMinHeight() && ProjectSiteGuard.isClearAirOrFlora(ground.getType().name())) {
                    ground = ground.getRelative(BlockFace.DOWN);
                }
                cells.add(sample(ground, ground.getY(), ground.getY() - 3, ground.getY() - 1, edited, localHistory));
            }
        }
        var check = ProjectSiteGuard.evaluatePlot(cells);
        if (!check.safe()) return new Plot(null, check.reasonUk());
        int floor = cells.stream().mapToInt(ProjectSiteGuard.Cell::groundY).max().orElseThrow();
        var around = new ArrayList<ProjectSiteGuard.Cell>(16);
        for (int dx = -REACH; dx <= REACH; dx++) {
            for (int dz = -REACH; dz <= REACH; dz++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) < REACH) continue;
                // Дах чи крона нагорі не мають сховати те, що стоїть поруч унизу.
                around.add(sample(world.getHighestBlockAt(centerX + dx, centerZ + dz), floor, floor - 1, floor, edited, localHistory));
            }
        }
        check = ProjectSiteGuard.evaluateSurroundings(around);
        if (!check.safe()) return new Plot(null, check.reasonUk());
        if (fenced(world, centerX, floor, centerZ)) return new Plot(null, "це загорода");
        var volume = new BoundingBox(centerX - 1, floor, centerZ - 1, centerX + 2, floor + 4, centerZ + 2);
        var place = new Location(world, centerX, floor + 1, centerZ);
        var entities = world.getNearbyEntities(volume,
            entity -> !(entity instanceof Item || entity instanceof ExperienceOrb || entity instanceof Projectile));
        if (entities.isEmpty()) return new Plot(place, null);
        return new Plot(null, "тут хтось або щось стоїть", entities.stream().anyMatch(ProjectSitePlacer::stays) ? null : place);
    }

    /** Чи поставив це хтось надовго: стійка, рамка, напис або порожній човен чи вагонетка. */
    private static boolean stays(Entity entity) {
        return entity instanceof ArmorStand || entity instanceof Hanging || entity instanceof Display || entity instanceof Interaction
            || (entity instanceof Boat || entity instanceof Minecart) && entity.isEmpty();
    }

    /** Загін для худоби: паркан видно з ділянки на всі чотири боки. */
    private static boolean fenced(World world, int x, int floor, int z) {
        for (var side : new BlockFace[] {BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST}) {
            boolean fence = false;
            for (int far = REACH; far <= SIGHT && !fence; far++) {
                for (int y = floor; y <= floor + 2 && !fence; y++) {
                    fence = ProjectSiteGuard.isFence(world.getType(x + side.getModX() * far, y, z + side.getModZ() * far).name());
                }
            }
            if (!fence) return false;
        }
        return true;
    }

    /** Поверхня стовпця, чотири блоки над from, яких торкнеться споруда, і блоки від low до high під ними. */
    private static ProjectSiteGuard.Cell sample(Block surface, int from, int low, int high,
                                                Set<BlockHistory.Spot> edited, ProjectSiteHistory localHistory) {
        var world = surface.getWorld();
        int x = surface.getX();
        int z = surface.getZ();
        boolean tile = surface.getState() instanceof TileState;
        boolean changed = edited.contains(new BlockHistory.Spot(x, from, z))
            || (localHistory != null && localHistory.edited(surface));
        var above = new ArrayList<String>(4);
        for (int y = from + 1; y <= from + 4 && y < world.getMaxHeight(); y++) {
            Block block = world.getBlockAt(x, y, z);
            tile |= block.getState() instanceof TileState;
            changed |= edited.contains(new BlockHistory.Spot(x, y, z));
            above.add(block.getType().name());
        }
        var below = new ArrayList<String>(3);
        for (int y = Math.max(low, world.getMinHeight()); y <= high; y++) {
            Block block = world.getBlockAt(x, y, z);
            tile |= block.getState() instanceof TileState;
            changed |= edited.contains(new BlockHistory.Spot(x, y, z));
            below.add(block.getType().name());
        }
        return new ProjectSiteGuard.Cell(surface.getY(), surface.getType().name(), above, below, tile, changed);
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
