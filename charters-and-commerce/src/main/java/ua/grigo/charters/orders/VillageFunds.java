package ua.grigo.charters.orders;

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.generator.structure.Structure;
import org.bukkit.util.BoundingBox;

final class VillageFunds {
    private static final Set<Structure> VANILLA_VILLAGES = Set.of(
        Structure.VILLAGE_PLAINS, Structure.VILLAGE_DESERT, Structure.VILLAGE_SAVANNA,
        Structure.VILLAGE_SNOWY, Structure.VILLAGE_TAIGA);

    private static final int OUTSKIRTS = 32;

    private VillageFunds() {}

    /** legacyPool is the chunk-based ID that earlier builds gave this bell. */
    record Village(String pool, String legacyPool, Structure type, int x, int z, BoundingBox bounds) {}

    static VillageTrade trade(Village village) {
        var type=village.type();
        if (type==Structure.VILLAGE_DESERT) return VillageTrade.DESERT;
        if (type==Structure.VILLAGE_SAVANNA) return VillageTrade.SAVANNA;
        if (type==Structure.VILLAGE_SNOWY) return VillageTrade.SNOWY;
        if (type==Structure.VILLAGE_TAIGA) return VillageTrade.TAIGA;
        return VillageTrade.PLAINS;
    }

    static Village find(Block bell) {
        var world = bell.getWorld();
        int chunkX = bell.getX() >> 4;
        int chunkZ = bell.getZ() >> 4;
        var position = bell.getLocation().add(0.5,0.5,0.5).toVector();
        Village fallback=null;
        for (int radius=0; radius<=8; radius++) {
            for (int dx=-radius; dx<=radius; dx++) for (int dz=-radius; dz<=radius; dz++) {
                if (Math.max(Math.abs(dx),Math.abs(dz))!=radius) continue;
                int x=chunkX+dx, z=chunkZ+dz;
                if (!world.isChunkLoaded(x,z)) continue;
                for (var structure : world.getChunkAt(x,z).getStructures()) {
                    if (!VANILLA_VILLAGES.contains(structure.getStructure())) continue;
                    if (structure.getBoundingBox().contains(position) && !structure.getPieces().isEmpty()) {
                        var center = structure.getPieces().iterator().next().getBoundingBox().getCenter();
                        int centerX=center.getBlockX(), centerZ=center.getBlockZ();
                        if (!world.isChunkLoaded(centerX>>4,centerZ>>4)) {
                            centerX=bell.getX();
                            centerZ=bell.getZ();
                        }
                        // The structure's own corner is the same for every bell in it, wherever the bell stands.
                        var whole = structure.getBoundingBox();
                        String pool = id(world.getUID(),(int)Math.floor(whole.getMinX())>>4,(int)Math.floor(whole.getMinZ())>>4);
                        var village=new Village(pool,id(world.getUID(),x,z),structure.getStructure(),centerX,centerZ,whole);
                        if (structure.getPieces().stream().anyMatch(piece -> piece.getBoundingBox().contains(position))) return village;
                        // Some generated bells lie outside the piece boxes but inside the village.
                        if (fallback==null) fallback=village;
                    }
                }
            }
        }
        return fallback;
    }

    /**
     * Whether this place is in the village or next to it. Height does not matter, since people build towers and cellars.
     * The structure counts, not a bell or a board: a board can be put up anywhere.
     */
    static boolean inside(Location at, String pool) {
        var world=at.getWorld();
        int chunkX=at.getBlockX()>>4, chunkZ=at.getBlockZ()>>4;
        for (int x=chunkX-8; x<=chunkX+8; x++) for (int z=chunkZ-8; z<=chunkZ+8; z++) {
            if (!world.isChunkLoaded(x,z)) continue;
            for (var structure : world.getChunkAt(x,z).getStructures()) {
                if (!VANILLA_VILLAGES.contains(structure.getStructure()) || structure.getPieces().isEmpty()) continue;
                var box=structure.getBoundingBox();
                if (at.getX()<box.getMinX()-OUTSKIRTS || at.getX()>box.getMaxX()+OUTSKIRTS
                    || at.getZ()<box.getMinZ()-OUTSKIRTS || at.getZ()>box.getMaxZ()+OUTSKIRTS) continue;
                if (pool.equals(id(world.getUID(),(int)Math.floor(box.getMinX())>>4,(int)Math.floor(box.getMinZ())>>4))
                    || pool.equals(id(world.getUID(),x,z))) return true;
            }
        }
        return false;
    }

    /** Whether the fund is this village's, under its current key or the one older versions used. */
    static boolean owns(String pool, Village village) {
        return village!=null && (village.pool().equals(pool) || village.legacyPool().equals(pool));
    }

    /** Результат перевірки одного чанка на належність до села та наявність дзвона. */
    record BellCandidate(int bellX, int bellY, int bellZ, double distSq,
                         boolean hasBell, int centerX, int centerY, int centerZ) {}

    /** Шукає основний дзвін села (найближчий до центру зустрічі) лише у вже завантажених чанках. */
    static Block findPrimaryBell(World world, String pool, int minChunkX, int minChunkZ) {
        if (world == null || pool == null) return null;
        Block best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int cx = minChunkX; cx <= minChunkX + 10; cx++) {
            for (int cz = minChunkZ; cz <= minChunkZ + 10; cz++) {
                if (!world.isChunkLoaded(cx, cz)) continue;
                for (var tile : world.getChunkAt(cx, cz).getTileEntities(block -> block.getType() == Material.BELL, false)) {
                    Block candidate = tile.getBlock();
                    Village v = find(candidate);
                    if (v == null || !pool.equals(v.pool())) continue;
                    double dx = candidate.getX() - v.x();
                    double dz = candidate.getZ() - v.z();
                    double distSq = dx * dx + dz * dz;
                    if (distSq < bestDistSq) {
                        bestDistSq = distSq;
                        best = candidate;
                    }
                }
            }
        }
        return best;
    }

    /**
     * Перевіряє один уже завантажений чанк (без доступу до сусідніх чанків) на наявність
     * структури села {@code pool} і дзвонів у межах її {@link BoundingBox}.
     */
    static BellCandidate inspectChunkForPool(Chunk chunk, String pool) {
        if (chunk == null || pool == null) return null;
        World world = chunk.getWorld();
        if (world == null) return null;
        for (var structure : chunk.getStructures()) {
            if (!VANILLA_VILLAGES.contains(structure.getStructure()) || structure.getPieces().isEmpty()) {
                continue;
            }
            var whole = structure.getBoundingBox();
            String foundPool = id(world.getUID(), (int) Math.floor(whole.getMinX()) >> 4,
                (int) Math.floor(whole.getMinZ()) >> 4);
            if (!pool.equals(foundPool)) continue;

            var center = structure.getPieces().iterator().next().getBoundingBox().getCenter();
            int centerX = center.getBlockX();
            int centerZ = center.getBlockZ();
            int centerY = center.getBlockY();

            BellCandidate bestBell = null;
            for (var tile : chunk.getTileEntities()) {
                if (tile.getType() != Material.BELL) continue;
                int bx = tile.getX(), by = tile.getY(), bz = tile.getZ();
                if (!whole.contains(bx + 0.5, by + 0.5, bz + 0.5)) continue;
                double dx = bx - centerX;
                double dz = bz - centerZ;
                double distSq = dx * dx + dz * dz;
                if (bestBell == null || distSq < bestBell.distSq()) {
                    bestBell = new BellCandidate(bx, by, bz, distSq, true, centerX, centerY, centerZ);
                }
            }
            if (bestBell != null) return bestBell;

            if ((centerX >> 4) == chunk.getX() && (centerZ >> 4) == chunk.getZ()) {
                int surfaceY = world.getHighestBlockYAt(centerX, centerZ, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                return new BellCandidate(centerX, surfaceY, centerZ, Double.MAX_VALUE, false,
                    centerX, surfaceY, centerZ);
            }
        }
        return null;
    }

    static Map<String,Integer> starterStock(World world, Village village) {
        int centerY=world.getHighestBlockYAt(village.x(),village.z(),HeightMap.MOTION_BLOCKING_NO_LEAVES);
        String biome=world.getBiome(village.x(),centerY,village.z()).getKey().getKey();
        var primary = switch (biome) {
            case "plains", "sunflower_plains", "meadow" -> Material.WHEAT;
            case "savanna", "savanna_plateau", "windswept_savanna" -> Material.OAK_LOG;
            case "desert", "snowy_plains", "snowy_taiga", "taiga" -> Material.COBBLESTONE;
            default -> village.type()==Structure.VILLAGE_PLAINS ? Material.WHEAT
                : village.type()==Structure.VILLAGE_SAVANNA ? Material.OAK_LOG : Material.COBBLESTONE;
        };
        var observed = new EnumMap<Material,Integer>(Material.class);
        for (int dx=-24; dx<=24; dx+=8) for (int dz=-24; dz<=24; dz+=8) {
            int x=village.x()+dx, z=village.z()+dz;
            if (!world.isChunkLoaded(x>>4,z>>4)) continue;
            int top=world.getHighestBlockYAt(x,z,HeightMap.MOTION_BLOCKING_NO_LEAVES);
            for (int y=Math.min(world.getMaxHeight()-1,top+1); y>=Math.max(world.getMinHeight(),top-3); y--) {
                var resource=switch (world.getBlockAt(x,y,z).getType()) {
                    case OAK_LOG -> Material.OAK_LOG;
                    case WHEAT, FARMLAND -> Material.WHEAT;
                    case STONE, COBBLESTONE -> Material.COBBLESTONE;
                    default -> null;
                };
                if (resource!=null) {
                    observed.merge(resource,1,Integer::sum);
                    break;
                }
            }
        }
        // A bounded local supplement. Every profile has one full lot for the default rotation.
        var starter = new java.util.LinkedHashMap<String,Integer>();
        starter.put(primary.name(),primary==Material.WHEAT?16:32);
        for (var entry:observed.entrySet()) {
            int cap=entry.getKey()==Material.WHEAT?8:16;
            starter.merge(entry.getKey().name(),Math.min(cap,entry.getValue()),Integer::sum);
        }
        return Map.copyOf(starter);
    }

    /** Аналізує лише завантажені чанки навколо центру села, щоб підібрати природний контекст для назви. */
    static VillageNames.Context inspectContext(World world, Village village) {
        int centerY = world.getHighestBlockYAt(village.x(), village.z(), HeightMap.MOTION_BLOCKING_NO_LEAVES);
        int minY = centerY, maxY = centerY;
        int water = 0, trees = 0, farm = 0, smithy = 0, library = 0, harbor = 0;

        for (int dx = -28; dx <= 28; dx += 4) for (int dz = -28; dz <= 28; dz += 4) {
            int x = village.x() + dx, z = village.z() + dz;
            if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
            int top = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
            if (top < minY) minY = top;
            if (top > maxY) maxY = top;
            Material surface = world.getBlockAt(x, top, z).getType();
            Material below = top > world.getMinHeight() ? world.getBlockAt(x, top - 1, z).getType() : surface;
            if (surface == Material.WATER || below == Material.WATER
                || surface == Material.ICE || surface == Material.PACKED_ICE) {
                water++;
            }
            if (surface.name().endsWith("_LEAVES") || surface.name().endsWith("_LOG")
                || below.name().endsWith("_LOG")) {
                trees++;
            }
            if (surface == Material.FARMLAND || below == Material.FARMLAND
                || surface == Material.HAY_BLOCK || surface == Material.COMPOSTER || surface == Material.WHEAT) {
                farm++;
            }
            if (surface == Material.GRINDSTONE || surface == Material.ANVIL
                || surface == Material.BLAST_FURNACE || surface == Material.SMITHING_TABLE) {
                smithy++;
            }
            if (surface == Material.LECTERN) {
                library++;
            }
        }

        // Перевіряємо tile entities у вже завантажених чанках (±32 бл.) — без завантаження нових чанків.
        int minCx = (village.x() - 32) >> 4, maxCx = (village.x() + 32) >> 4;
        int minCz = (village.z() - 32) >> 4, maxCz = (village.z() + 32) >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) for (int cz = minCz; cz <= maxCz; cz++) {
            if (!world.isChunkLoaded(cx, cz)) continue;
            for (var tile : world.getChunkAt(cx, cz).getTileEntities()) {
                int bx = tile.getX() - village.x(), bz = tile.getZ() - village.z();
                if (Math.abs(bx) > 32 || Math.abs(bz) > 32) continue;
                switch (tile.getType()) {
                    case BLAST_FURNACE -> smithy += 2;
                    case LECTERN -> library += 2;
                    case SMOKER, BARREL -> harbor++;
                    default -> {}
                }
            }
        }

        VillageNames.Terrain terrain = water >= 4 ? VillageNames.Terrain.WATER
            : (centerY >= 85 || (maxY - minY) >= 10) ? VillageNames.Terrain.HIGHLAND
            : trees >= 6 ? VillageNames.Terrain.FOREST
            : VillageNames.Terrain.OPEN;

        VillageNames.Landmark landmark;
        if (water >= 4 && harbor >= 1) landmark = VillageNames.Landmark.HARBOR;
        else if (library >= 2) landmark = VillageNames.Landmark.LIBRARY;
        else if (smithy >= 1) landmark = VillageNames.Landmark.SMITHY;
        else if (farm >= 3) landmark = VillageNames.Landmark.FARM;
        else landmark = VillageNames.Landmark.NONE;

        return new VillageNames.Context(trade(village), terrain, landmark);
    }

    private static String id(java.util.UUID world, int x, int z) {
        return "v-"+world.toString().replace("-","")+"_"+Integer.toString(x,36)+"_"+Integer.toString(z,36);
    }
}
