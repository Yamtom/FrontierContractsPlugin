package ua.grigo.charters.orders;

import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.bukkit.Material;

record Lighting(int places,int spacing,int radius,int emeralds,int hours) {
    private static final List<String> FALLBACK_ORDER=List.of(
        "BREAD","WHEAT","OAK_LOG","SPRUCE_LOG","ACACIA_LOG","COBBLESTONE","CARROT","CACTUS","SNOW_BLOCK");

    Spec contract(String area) {
        return contract(area,"EMERALD",emeralds);
    }

    Spec contract(String area,String rewardItem,int rewardAmount) {
        return new Spec("Освітити село",Spec.Kind.LIGHT,"TORCH","",area,places,rewardItem,rewardAmount,hours)
            .because("Освітити підходи до будинків після сутінків");
    }

    /** Pays in emeralds when available; otherwise picks an equivalent payout from fund stock using ItemValues. */
    Spec chooseContract(String area,ItemValues values,Map<String,Long> fundStock) {
        if (fundStock.getOrDefault("EMERALD",0L)>=emeralds) return contract(area,"EMERALD",emeralds);
        long targetValue=(long)emeralds*values.emeraldUnits();
        for (String item:FALLBACK_ORDER) {
            Spec candidate=tryFundItem(area,values,fundStock,item,targetValue);
            if (candidate!=null) return candidate;
        }
        for (String item:new TreeSet<>(fundStock.keySet())) {
            if ("EMERALD".equals(item) || FALLBACK_ORDER.contains(item)) continue;
            Spec candidate=tryFundItem(area,values,fundStock,item,targetValue);
            if (candidate!=null) return candidate;
        }
        return contract(area,"EMERALD",emeralds);
    }

    private Spec tryFundItem(String area,ItemValues values,Map<String,Long> fundStock,String item,long targetValue) {
        Integer unit=values.unit(item);
        if (unit==null || unit<=0) return null;
        int need=(int)Math.max(1,(targetValue+unit-1)/unit);
        return fundStock.getOrDefault(item,0L)>=need ? contract(area,item,need) : null;
    }

    static boolean isLightBlock(Material type) {
        return switch (type) {
            case TORCH,WALL_TORCH,LANTERN,SOUL_TORCH,SOUL_WALL_TORCH,SOUL_LANTERN -> true;
            default -> false;
        };
    }

    /** In Minecraft 1.18+ / 26.3, hostile mobs only spawn at blockLight == 0. */
    static boolean blocksHostileSpawns(int blockLight) {
        return blockLight>0;
    }
}
