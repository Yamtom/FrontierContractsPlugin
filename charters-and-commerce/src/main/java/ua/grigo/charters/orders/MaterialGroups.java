package ua.grigo.charters.orders;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Named material groups (such as {@code #LOGS}, {@code #WOOL}, {@code #STONE}, {@code #PLANKS},
 * {@code #COPPER_BLOCKS}) so rotations and community projects accept local equivalents instead of only
 * one hardcoded vanilla item.
 */
record MaterialGroups(Map<String, Group> groups) {
    record Group(String key, String labelUk, List<String> members) {
        Group {
            String normalized = normalizeKey(key);
            if (!normalized.startsWith("#")) normalized = "#" + normalized;
            key = normalized;
            labelUk = (labelUk == null || labelUk.isBlank()) ? key : labelUk.trim();
            var cleaned = new LinkedHashSet<String>();
            if (members != null) {
                for (String m : members) {
                    if (m != null && !m.isBlank()) {
                        cleaned.add(m.trim().toUpperCase(Locale.ROOT));
                    }
                }
            }
            members = List.copyOf(cleaned);
        }

        String primary() {
            return members.isEmpty() ? key : members.getFirst();
        }
    }

    MaterialGroups {
        var copy = new LinkedHashMap<String, Group>();
        if (groups != null) {
            for (var entry : groups.entrySet()) {
                var g = entry.getValue();
                if (g != null && !g.members().isEmpty()) {
                    copy.put(g.key(), g);
                }
            }
        }
        groups = Map.copyOf(copy);
    }

    static final MaterialGroups DEFAULT = new MaterialGroups(defaultMap());
    static final MaterialGroups EMPTY = new MaterialGroups(Map.of());

    private static Map<String, Group> defaultMap() {
        var m = new LinkedHashMap<String, Group>();
        m.put("#LOGS", new Group("#LOGS", "Будь-яка колода", List.of(
            "OAK_LOG", "SPRUCE_LOG", "BIRCH_LOG", "JUNGLE_LOG",
            "ACACIA_LOG", "DARK_OAK_LOG", "MANGROVE_LOG", "CHERRY_LOG", "PALE_OAK_LOG")));
        m.put("#WOOL", new Group("#WOOL", "Будь-яка вовна", List.of(
            "WHITE_WOOL", "LIGHT_GRAY_WOOL", "GRAY_WOOL", "BLACK_WOOL",
            "BROWN_WOOL", "RED_WOOL", "ORANGE_WOOL", "YELLOW_WOOL",
            "LIME_WOOL", "GREEN_WOOL", "CYAN_WOOL", "LIGHT_BLUE_WOOL",
            "BLUE_WOOL", "PURPLE_WOOL", "MAGENTA_WOOL", "PINK_WOOL")));
        m.put("#STONE", new Group("#STONE", "Будівельний камінь", List.of(
            "COBBLESTONE", "COBBLED_DEEPSLATE", "ANDESITE", "GRANITE", "DIORITE", "TUFF", "BLACKSTONE")));
        m.put("#PLANKS", new Group("#PLANKS", "Будь-які дошки", List.of(
            "OAK_PLANKS", "SPRUCE_PLANKS", "BIRCH_PLANKS", "JUNGLE_PLANKS",
            "ACACIA_PLANKS", "DARK_OAK_PLANKS", "MANGROVE_PLANKS", "CHERRY_PLANKS", "PALE_OAK_PLANKS")));
        m.put("#COPPER_BLOCKS", new Group("#COPPER_BLOCKS", "Мідні блоки", List.of(
            "COPPER_BLOCK", "CUT_COPPER", "CHISELED_COPPER", "WAXED_COPPER_BLOCK", "WAXED_CUT_COPPER",
            "EXPOSED_COPPER", "WEATHERED_COPPER", "OXIDIZED_COPPER")));
        return m;
    }

    static String normalizeKey(String key) {
        return key == null ? "" : key.trim().toUpperCase(Locale.ROOT);
    }

    static boolean isGroup(String key) {
        return key != null && key.trim().startsWith("#");
    }

    Group group(String key) {
        if (key == null) return null;
        return groups.get(normalizeKey(key));
    }

    boolean matches(String requirement, String actualItem) {
        if (requirement == null || actualItem == null) return false;
        String req = normalizeKey(requirement);
        String act = normalizeKey(actualItem);
        if (req.equals(act)) return true;
        if (isGroup(req)) {
            Group g = groups.get(req);
            return g != null && g.members().contains(act);
        }
        return false;
    }

    /** Returns the canonical representative item key for pricing/fallback when requirement is a group. */
    String canonical(String requirement) {
        if (!isGroup(requirement)) return normalizeKey(requirement);
        Group g = group(requirement);
        return g == null ? normalizeKey(requirement) : g.primary();
    }

    String labelUk(String key) {
        if (isGroup(key)) {
            Group g = group(key);
            if (g != null) return g.labelUk();
        }
        return null;
    }

    List<String> members(String requirement) {
        if (!isGroup(requirement)) return List.of(normalizeKey(requirement));
        Group g = group(requirement);
        return g == null ? List.of() : g.members();
    }

    Set<String> keys() {
        return groups.keySet();
    }

    /** Computes normalized ratios (0..1, summing to 1.0) for a map of delivered material counts. */
    static Map<String, Double> ratios(Map<String, Long> delivered) {
        if (delivered == null || delivered.isEmpty()) return Map.of();
        long total = 0;
        for (long count : delivered.values()) {
            if (count > 0) total += count;
        }
        if (total <= 0) return Map.of();
        var result = new LinkedHashMap<String, Double>();
        for (var entry : delivered.entrySet()) {
            if (entry.getValue() > 0) {
                result.put(normalizeKey(entry.getKey()), (double) entry.getValue() / total);
            }
        }
        return Map.copyOf(result);
    }

    /** Chooses a concrete material from a delivered mix deterministically by slot index (0-based). */
    static String pickByRatio(Map<String, Long> delivered, int slotIndex, int totalSlots, String fallback) {
        if (delivered == null || delivered.isEmpty() || totalSlots <= 0) return fallback;
        var sorted = delivered.entrySet().stream()
            .filter(e -> e.getValue() > 0)
            .sorted((a, b) -> {
                int cmp = Long.compare(b.getValue(), a.getValue());
                return cmp != 0 ? cmp : a.getKey().compareTo(b.getKey());
            })
            .toList();
        if (sorted.isEmpty()) return fallback;
        long total = 0;
        for (var e : sorted) total += e.getValue();
        double target = ((Math.floorMod(slotIndex, totalSlots) + 0.5) / totalSlots) * total;
        double acc = 0;
        for (var e : sorted) {
            acc += e.getValue();
            if (target <= acc) return normalizeKey(e.getKey());
        }
        return normalizeKey(sorted.getLast().getKey());
    }
}
