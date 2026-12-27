package ua.grigo.charters.orders;

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.generator.structure.Structure;

final class VillageFunds {
    private static final Set<Structure> VANILLA_VILLAGES = Set.of(
        Structure.VILLAGE_PLAINS, Structure.VILLAGE_DESERT, Structure.VILLAGE_SAVANNA,
        Structure.VILLAGE_SNOWY, Structure.VILLAGE_TAIGA);

    private VillageFunds() {}

    /** legacyPool is the chunk-based ID that earlier builds gave this bell. */
    record Village(String pool, String legacyPool, Structure type, int x, int z) {}

    static Village find(Block bell) { return find(bell,false); }

    /** Anywhere within the village's outline, streets and yards included, such as a raid's centre. */
    static Village around(Block block) { return find(block,true); }

    private static Village find(Block bell,boolean outline) {
        var world = bell.getWorld();
        int chunkX = bell.getX() >> 4;
        int chunkZ = bell.getZ() >> 4;
        var position = bell.getLocation().add(0.5,0.5,0.5).toVector();
        for (int radius=0; radius<=8; radius++) {
            for (int dx=-radius; dx<=radius; dx++) for (int dz=-radius; dz<=radius; dz++) {
                if (Math.max(Math.abs(dx),Math.abs(dz))!=radius) continue;
                int x=chunkX+dx, z=chunkZ+dz;
                if (!world.isChunkLoaded(x,z)) continue;
                for (var structure : world.getChunkAt(x,z).getStructures()) {
                    if (!VANILLA_VILLAGES.contains(structure.getStructure())) continue;
                    if (outline ? structure.getBoundingBox().contains(position)
                            : structure.getPieces().stream().anyMatch(piece -> piece.getBoundingBox().contains(position))) {
                        var center = structure.getPieces().iterator().next().getBoundingBox().getCenter();
                        int centerX=center.getBlockX(), centerZ=center.getBlockZ();
                        if (!world.isChunkLoaded(centerX>>4,centerZ>>4)) {
                            centerX=bell.getX();
                            centerZ=bell.getZ();
                        }
                        // The structure's own corner is the same for every bell in it, wherever the bell stands.
                        var whole = structure.getBoundingBox();
                        String pool = id(world.getUID(),(int)Math.floor(whole.getMinX())>>4,(int)Math.floor(whole.getMinZ())>>4);
                        return new Village(pool,id(world.getUID(),x,z),structure.getStructure(),centerX,centerZ);
                    }
                }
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

    private static String id(java.util.UUID world, int x, int z) {
        return "v-"+world.toString().replace("-","")+"_"+Integer.toString(x,36)+"_"+Integer.toString(z,36);
    }
}
