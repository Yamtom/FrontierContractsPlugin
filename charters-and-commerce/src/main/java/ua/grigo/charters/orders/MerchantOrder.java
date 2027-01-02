package ua.grigo.charters.orders;

import java.util.Map;
import java.util.UUID;

/** Immutable terms of one delayed, plain-item offer and shared board/villager stock rules. */
record MerchantOrder(String offer,Map<String,Integer> price,String output,int amount) {
    static final int STOCK=2;
    static final long WINDOW=86400;
    static final long WAIT=1800;

    static final Rules DEFAULT=new Rules(true,STOCK,WINDOW,WAIT);
    static final Rules OFF=new Rules(false,STOCK,WINDOW,WAIT);

    record Rules(boolean deferred,int stock,long windowSeconds,long waitSeconds) {
        int windowHours() { return (int)Math.max(1,windowSeconds/3600L); }
        int waitMinutes() { return (int)Math.max(1,waitSeconds/60L); }
    }

    MerchantOrder {
        price=Map.copyOf(price);
    }

    static int available(int villagerUses,int villagerMaxUses,int boardUsed,int boardStock) {
        int villagerLeft=Math.max(0,villagerMaxUses-Math.max(0,villagerUses));
        int boardLeft=Math.max(0,boardStock-Math.max(0,boardUsed));
        return Math.min(villagerLeft,boardLeft);
    }

    static String offerKey(UUID villagerId,int index) {
        return villagerPrefix(villagerId)+index;
    }

    static String villagerPrefix(UUID villagerId) {
        return "merchant/"+villagerId+"/";
    }
}
