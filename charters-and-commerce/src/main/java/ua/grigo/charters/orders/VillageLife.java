package ua.grigo.charters.orders;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What a settlement is living through and what that does to its needs. Everything except a raid follows
 * from the clock and the settlement ID, so it survives a restart without being stored.
 */
record VillageLife(long seasonSeconds, List<Mood> seasons, long eventSeconds, List<Mood> events, Mood raid,
                   long raidSeconds, int urgentPercent, int urgentBatch, int priceFloorPercent) {
    /** need maps a material to the percentage of its usual demand; line is what the elder says. */
    record Mood(String name, String line, Map<String,Integer> need) {}
    /** How the shortage and the moods change a card. */
    record Need(boolean urgent, int goalPercent, int pricePercent, int hoursPercent, String line) {
        /** The card exactly as it is configured. */
        static final Need USUAL = new Need(false, 100, 100, 100, "");
    }

    static final VillageLife NONE = new VillageLife(0,List.of(),0,List.of(),null,0,0,100,100);

    boolean enabled() { return this != NONE; }

    Mood season(long now) {
        if (seasonSeconds <= 0 || seasons.isEmpty()) return null;
        return seasons.get((int)Math.floorMod(now / seasonSeconds, (long)seasons.size()));
    }

    /** Settlements draw different events from the same list; a mood without needs is a quiet spell. */
    Mood event(String pool, long now) {
        if (eventSeconds <= 0 || events.isEmpty()) return null;
        long mixed = (now / eventSeconds) * 0x9E3779B97F4A7C15L + pool.hashCode();
        mixed = (mixed ^ (mixed >>> 30)) * 0xBF58476D1CE4E5B9L;
        mixed ^= mixed >>> 27;
        return events.get((int)Math.floorMod(mixed, (long)events.size()));
    }

    /** The most pressing first: a raid, then the local event, then the season. */
    List<Mood> moods(String pool, long now, boolean raided) {
        var result = new ArrayList<Mood>(3);
        if (raided && raid != null) result.add(raid);
        var event = event(pool, now);
        if (event != null) result.add(event);
        var season = season(now);
        if (season != null) result.add(season);
        return result;
    }

    static int demand(List<Mood> moods, String item, int usual) {
        long value = usual;
        for (var mood : moods) value = value * mood.need().getOrDefault(item, 100) / 100;
        return (int)Math.clamp(value, 1, Integer.MAX_VALUE);
    }

    /**
     * The price never exceeds the configured rate, so a circle of exchanges cannot earn more than it
     * could without moods. It only drops while the store is well filled. shortage is the missing part of the demand.
     */
    Need need(List<Mood> moods, String item, double shortage) {
        if (!enabled()) return Need.USUAL;
        boolean urgent = urgentPercent > 0 && shortage * 100 >= urgentPercent;
        double fullAt = urgentPercent > 0 ? urgentPercent / 100.0 : 1;
        double share = Math.clamp(shortage / fullAt, 0, 1);
        int price = priceFloorPercent + (int)((100 - priceFloorPercent) * share);
        return new Need(urgent, urgent ? urgentBatch : 100, price, urgent ? 50 : 100, reason(moods, item));
    }

    /** Empty when nothing special is going on: then the reason from the template stays on the card. */
    private static String reason(List<Mood> moods, String item) {
        for (var mood : moods) if (mood.need().getOrDefault(item, 100) > 100 && !mood.line().isEmpty()) return mood.line();
        return "";
    }
}
