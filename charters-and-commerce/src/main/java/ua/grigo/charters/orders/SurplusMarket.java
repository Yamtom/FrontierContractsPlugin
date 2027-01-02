package ua.grigo.charters.orders;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Daily «Скупка надлишків / Товар дня» market: turns common mining/farming surpluses into emeralds and
 * settlement reputation within storage limits, closing the economy loop with Scriptorium & services.
 */
record SurplusMarket(boolean enabled, int slotsPerDay, int minBatch, int maxBatch, int hours,
                     int reputationBonus, int emeraldValueUnits, List<Item> items) {
    record Item(String item, String labelUk, int batch, int emeralds, String reason) {
        Item {
            if (item == null || item.isBlank()) {
                throw new IllegalArgumentException("Surplus item key cannot be blank.");
            }
            item = item.trim().toUpperCase(Locale.ROOT);
            labelUk = (labelUk == null || labelUk.isBlank()) ? item : labelUk.trim();
            batch = Math.max(1, batch);
            emeralds = Math.max(1, emeralds);
            reason = (reason == null || reason.isBlank()) ? "Село скуповує щоденні надлишки" : reason.trim();
        }
    }

    SurplusMarket {
        slotsPerDay = Math.max(0, slotsPerDay);
        minBatch = Math.max(1, minBatch);
        maxBatch = Math.max(minBatch, maxBatch);
        hours = Math.max(1, hours);
        reputationBonus = Math.max(0, reputationBonus);
        emeraldValueUnits = Math.max(1, emeraldValueUnits);
        items = items == null ? List.of() : List.copyOf(items);
    }

    static final SurplusMarket NONE = new SurplusMarket(false, 0, 64, 256, 24, 0, 16, List.of());

    static String candidatePrefix() {
        return "surplus-";
    }

    static boolean isSurplusId(String id) {
        return id != null && id.startsWith(candidatePrefix());
    }

    /** Deterministically picks {@code slotsPerDay} surplus items for the given settlement and UTC day. */
    List<Item> dailyPicks(String pool, long epochSeconds) {
        if (!enabled || slotsPerDay <= 0 || items.isEmpty()) return List.of();
        long day = Math.floorDiv(epochSeconds, 86400L);
        long seed = day * 0x9E3779B97F4A7C15L + (pool == null ? 0L : pool.hashCode());
        seed = (seed ^ (seed >>> 30)) * 0xBF58476D1CE4E5B9L;
        seed ^= seed >>> 27;
        int want = Math.min(slotsPerDay, items.size());
        var picks = new ArrayList<Item>(want);
        int start = (int) Math.floorMod(seed, items.size());
        int step = items.size() <= 1 ? 1 : (int) (1 + Math.floorMod(seed >>> 16, items.size() - 1));
        int idx = start;
        for (int i = 0; i < items.size() && picks.size() < want; i++) {
            Item candidate = items.get(idx);
            if (!picks.contains(candidate)) picks.add(candidate);
            idx = (idx + step) % items.size();
            if (picks.contains(items.get(idx))) {
                idx = (idx + 1) % items.size();
            }
        }
        return List.copyOf(picks);
    }

    /** Converts today's picks into rotation candidates bounded by {@code capForItem}. */
    List<OrderRotation.Candidate> dailyCandidates(String pool, long epochSeconds,
                                                  java.util.function.ToIntFunction<String> capForItem) {
        var picks = dailyPicks(pool, epochSeconds);
        if (picks.isEmpty()) return List.of();
        var out = new ArrayList<OrderRotation.Candidate>(picks.size());
        for (Item item : picks) {
            int qty = Math.clamp(item.batch(), minBatch, maxBatch);
            int cap = capForItem == null ? 0 : capForItem.applyAsInt(item.item());
            if (cap > 0) qty = Math.min(qty, cap);
            if (qty < 1) continue;
            int pay = Math.max(1, (int) Math.round((double) item.emeralds() * qty / item.batch()));
            String id = candidatePrefix() + item.item().replace("#", "grp_").toLowerCase(Locale.ROOT);
            int desired = cap > 0 ? cap : qty;
            out.add(new OrderRotation.Candidate(id,
                new Spec("Товар дня · " + item.labelUk(), Spec.Kind.SUPPLY, item.item(), "", "",
                    qty, "EMERALD", pay, hours, false, item.reason()),
                desired));
        }
        return List.copyOf(out);
    }
}
