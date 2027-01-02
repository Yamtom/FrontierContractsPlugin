package ua.grigo.charters.orders;

import java.util.ArrayList;
import java.util.Map;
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
        Material expected = switch (kind == null ? "" : kind) {
            case Project.BAKERY -> Material.SMOKER;
            case Project.TOWNHALL -> Material.BELL;
            case Project.WALLS -> Material.COBBLESTONE_WALL;
            case Project.WATCHTOWER -> Material.CAMPFIRE;
            case Project.GATEHOUSE -> Material.OAK_FENCE_GATE;
            case Project.SMITHY -> Material.ANVIL;
            case Project.MILL -> Material.GRINDSTONE;
            case Project.WAREHOUSE_QUAY -> Material.CHEST;
            case Project.GRAND_ARCHIVE -> Material.LECTERN;
            default -> Material.BARREL;
        };
        return world.getBlockAt(x, y, z).getType() == expected;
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
        placeLandmark(center, kind, Map.of());
    }

    /**
     * Builds a compact {@code 3×3} landmark representing the completed project. When players submitted
     * mixed materials through material groups ({@code #LOGS}, {@code #WOOL}, {@code #STONE}, etc.),
     * {@code materialMix} substitutes matching structural/canopy blocks proportionally.
     */
    static void placeLandmark(Location center, String kind, Map<String, Map<String, Long>> materialMix) {
        World world = center.getWorld();
        if (world == null) return;
        int cx = center.getBlockX();
        int y = center.getBlockY();
        int cz = center.getBlockZ();

        Material stoneFloor = pickMat(materialMix, "#STONE", 0, 4, Material.STONE_BRICKS);
        Material logPillar = pickMat(materialMix, "#LOGS", 0, 4, Material.OAK_LOG);
        Material plankBlock = pickMat(materialMix, "#PLANKS", 0, 4, Material.OAK_PLANKS);
        Material woolAccent = pickMat(materialMix, "#WOOL", 0, 2, Material.WHITE_WOOL);
        Material copperTrim = pickMat(materialMix, "#COPPER_BLOCKS", 0, 2, Material.COPPER_BLOCK);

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

        String k = kind == null ? Project.STOREHOUSE : kind;
        switch (k) {
            case Project.BAKERY -> {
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
                world.getBlockAt(cx - 1, y, cz).setType(pickMat(materialMix, "#PLANKS", 0, 2, plankBlock), false);
                world.getBlockAt(cx + 1, y, cz).setType(pickMat(materialMix, "#PLANKS", 1, 2, plankBlock), false);
                world.getBlockAt(cx - 1, y + 1, cz).setType(Material.LANTERN, false);
                world.getBlockAt(cx + 1, y, cz - 1).setType(Material.HAY_BLOCK, false);
            }
            case Project.TOWNHALL -> {
                world.getBlockAt(cx, y - 1, cz).setType(stoneFloor, false);
                world.getBlockAt(cx - 1, y, cz - 1).setType(pickMat(materialMix, "#STONE", 0, 4, Material.DEEPSLATE_BRICKS), false);
                world.getBlockAt(cx + 1, y, cz - 1).setType(pickMat(materialMix, "#STONE", 1, 4, Material.DEEPSLATE_BRICKS), false);
                world.getBlockAt(cx - 1, y, cz + 1).setType(pickMat(materialMix, "#STONE", 2, 4, Material.DEEPSLATE_BRICKS), false);
                world.getBlockAt(cx + 1, y, cz + 1).setType(pickMat(materialMix, "#STONE", 3, 4, Material.DEEPSLATE_BRICKS), false);
                world.getBlockAt(cx, y + 1, cz - 1).setType(copperTrim, false);
                world.getBlockAt(cx, y, cz).setType(Material.BELL, false);
                world.getBlockAt(cx - 1, y + 1, cz - 1).setType(woolAccent, false);
                world.getBlockAt(cx + 1, y + 1, cz - 1).setType(pickMat(materialMix, "#WOOL", 1, 2, woolAccent), false);
                world.getBlockAt(cx, y + 1, cz).setType(Material.LANTERN, false);
            }
            case Project.WALLS -> {
                world.getBlockAt(cx - 1, y, cz).setType(pickMat(materialMix, "#STONE", 0, 3, Material.COBBLESTONE_WALL), false);
                world.getBlockAt(cx, y, cz).setType(Material.COBBLESTONE_WALL, false);
                world.getBlockAt(cx + 1, y, cz).setType(pickMat(materialMix, "#STONE", 2, 3, Material.COBBLESTONE_WALL), false);
                world.getBlockAt(cx - 1, y + 1, cz).setType(Material.LANTERN, false);
                world.getBlockAt(cx + 1, y + 1, cz).setType(Material.LANTERN, false);
                world.getBlockAt(cx, y - 1, cz).setType(stoneFloor, false);
            }
            case Project.WATCHTOWER -> {
                world.getBlockAt(cx - 1, y - 1, cz - 1).setType(stoneFloor, false);
                world.getBlockAt(cx + 1, y - 1, cz - 1).setType(stoneFloor, false);
                world.getBlockAt(cx - 1, y - 1, cz + 1).setType(stoneFloor, false);
                world.getBlockAt(cx + 1, y - 1, cz + 1).setType(stoneFloor, false);
                world.getBlockAt(cx - 1, y, cz - 1).setType(logPillar, false);
                world.getBlockAt(cx + 1, y, cz + 1).setType(logPillar, false);
                world.getBlockAt(cx, y, cz).setType(Material.CAMPFIRE, false);
                world.getBlockAt(cx, y + 1, cz - 1).setType(Material.LANTERN, false);
            }
            case Project.GATEHOUSE -> {
                world.getBlockAt(cx - 1, y, cz).setType(stoneFloor, false);
                world.getBlockAt(cx + 1, y, cz).setType(stoneFloor, false);
                world.getBlockAt(cx - 1, y + 1, cz).setType(Material.COBBLESTONE_WALL, false);
                world.getBlockAt(cx + 1, y + 1, cz).setType(Material.COBBLESTONE_WALL, false);
                world.getBlockAt(cx, y, cz).setType(Material.OAK_FENCE_GATE, false);
                world.getBlockAt(cx, y + 1, cz).setType(Material.LANTERN, false);
            }
            case Project.SMITHY -> {
                world.getBlockAt(cx, y - 1, cz).setType(stoneFloor, false);
                world.getBlockAt(cx, y, cz).setType(Material.ANVIL, false);
                world.getBlockAt(cx - 1, y, cz - 1).setType(Material.BLAST_FURNACE, false);
                world.getBlockAt(cx + 1, y, cz - 1).setType(Material.SMITHING_TABLE, false);
                world.getBlockAt(cx, y + 1, cz - 1).setType(copperTrim, false);
                world.getBlockAt(cx - 1, y + 1, cz).setType(Material.LANTERN, false);
            }
            case Project.MILL -> {
                world.getBlockAt(cx, y - 1, cz).setType(stoneFloor, false);
                world.getBlockAt(cx, y, cz).setType(Material.GRINDSTONE, false);
                world.getBlockAt(cx - 1, y, cz).setType(Material.HAY_BLOCK, false);
                world.getBlockAt(cx + 1, y, cz).setType(Material.HAY_BLOCK, false);
                world.getBlockAt(cx, y, cz - 1).setType(logPillar, false);
                world.getBlockAt(cx, y + 1, cz - 1).setType(woolAccent, false);
            }
            case Project.WAREHOUSE_QUAY -> {
                world.getBlockAt(cx - 1, y - 1, cz).setType(plankBlock, false);
                world.getBlockAt(cx, y - 1, cz).setType(plankBlock, false);
                world.getBlockAt(cx + 1, y - 1, cz).setType(plankBlock, false);
                world.getBlockAt(cx, y, cz).setType(Material.CHEST, false);
                world.getBlockAt(cx - 1, y, cz - 1).setType(Material.BARREL, false);
                world.getBlockAt(cx + 1, y, cz - 1).setType(woolAccent, false);
                world.getBlockAt(cx + 1, y + 1, cz - 1).setType(Material.LANTERN, false);
            }
            case Project.GRAND_ARCHIVE -> {
                world.getBlockAt(cx, y - 1, cz).setType(stoneFloor, false);
                world.getBlockAt(cx, y, cz).setType(Material.LECTERN, false);
                world.getBlockAt(cx - 1, y, cz - 1).setType(Material.BOOKSHELF, false);
                world.getBlockAt(cx, y, cz - 1).setType(Material.BOOKSHELF, false);
                world.getBlockAt(cx + 1, y, cz - 1).setType(Material.BOOKSHELF, false);
                world.getBlockAt(cx, y + 1, cz - 1).setType(copperTrim, false);
                world.getBlockAt(cx - 1, y + 1, cz).setType(Material.LANTERN, false);
            }
            default -> {
                world.getBlockAt(cx, y - 1, cz).setType(stoneFloor, false);
                world.getBlockAt(cx - 1, y, cz - 1).setType(pickMat(materialMix, "#LOGS", 0, 4, logPillar), false);
                world.getBlockAt(cx + 1, y, cz - 1).setType(pickMat(materialMix, "#LOGS", 1, 4, logPillar), false);
                world.getBlockAt(cx - 1, y, cz + 1).setType(pickMat(materialMix, "#LOGS", 2, 4, logPillar), false);
                world.getBlockAt(cx + 1, y, cz + 1).setType(pickMat(materialMix, "#LOGS", 3, 4, logPillar), false);
                world.getBlockAt(cx, y, cz).setType(Material.BARREL, false);
                world.getBlockAt(cx, y, cz - 1).setType(Material.BARREL, false);
                world.getBlockAt(cx - 1, y, cz).setType(Material.HAY_BLOCK, false);
                world.getBlockAt(cx + 1, y, cz).setType(Material.HAY_BLOCK, false);
                world.getBlockAt(cx, y + 1, cz).setType(Material.LANTERN, false);
            }
        }
    }

    private static Material pickMat(Map<String, Map<String, Long>> materialMix, String groupKey,
                                    int slot, int total, Material fallback) {
        if (materialMix == null || materialMix.isEmpty()) return fallback;
        var delivered = materialMix.get(groupKey);
        if (delivered == null || delivered.isEmpty()) return fallback;
        String chosen = MaterialGroups.pickByRatio(delivered, slot, total, null);
        if (chosen == null) return fallback;
        Material mat = Material.matchMaterial(chosen);
        return (mat != null && mat.isBlock()) ? mat : fallback;
    }
}
