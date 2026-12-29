package ua.grigo.charters.orders;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Детермінований генератор благозвучних двочастинних українських назв поселень
 * з урахуванням біому, рельєфу (вода/гори/ліс) і наявних POI-будівель (кузня, скрипторій, ферма, пристань).
 */
final class VillageNames {
    enum Terrain { WATER, HIGHLAND, FOREST, OPEN }
    enum Landmark { SMITHY, LIBRARY, FARM, HARBOR, NONE }
    record Context(VillageTrade biome, Terrain terrain, Landmark landmark) {}

    private static final int MAX_LENGTH = 24;
    private static final Set<Character> VOWELS = Set.of(
        'а', 'е', 'є', 'и', 'і', 'ї', 'о', 'у', 'ю', 'я'
    );

    private static final Map<VillageTrade, List<String>> BIOME_PREFIXES = new EnumMap<>(VillageTrade.class);
    private static final Map<VillageTrade, List<String>> BIOME_SUFFIXES = new EnumMap<>(VillageTrade.class);
    private static final Map<Terrain, List<String>> TERRAIN_PREFIXES = new EnumMap<>(Terrain.class);
    private static final Map<Terrain, List<String>> TERRAIN_SUFFIXES = new EnumMap<>(Terrain.class);
    private static final Map<Landmark, List<String>> LANDMARK_PREFIXES = new EnumMap<>(Landmark.class);
    private static final Map<Landmark, List<String>> LANDMARK_SUFFIXES = new EnumMap<>(Landmark.class);

    static {
        // Карпатсько-північний акцент
        BIOME_PREFIXES.put(VillageTrade.TAIGA, List.of("Смерек", "Хвой", "Бор", "Вовч", "Кедр", "Сосн", "Тайг", "Мох"));
        BIOME_SUFFIXES.put(VillageTrade.TAIGA, List.of("бір", "гір’я", "вік", "даль", "бург", "гольм", "яри", "ліс"));

        // Північно-зимовий акцент
        BIOME_PREFIXES.put(VillageTrade.SNOWY, List.of("Льод", "Сніж", "Іній", "Зим", "Мороз", "Північ", "Хлад", "Край"));
        BIOME_SUFFIXES.put(VillageTrade.SNOWY, List.of("гольм", "вік", "даль", "бург", "гір’я", "град", "поле", "яр"));

        // Слов’янсько-середньоєвропейський акцент
        BIOME_PREFIXES.put(VillageTrade.PLAINS, List.of("Ясен", "Дуб", "Луг", "Світл", "Тих", "Злат", "Клен", "Верб"));
        BIOME_SUFFIXES.put(VillageTrade.PLAINS, List.of("пілля", "долина", "город", "став", "яри", "фельд", "даль", "град"));

        // Степово-східний акцент
        BIOME_PREFIXES.put(VillageTrade.DESERT, List.of("Сонц", "Піск", "Злот", "Оаз", "Дюн", "Жар", "Буршт", "Сам"));
        BIOME_SUFFIXES.put(VillageTrade.DESERT, List.of("стан", "дар", "вал", "кент", "град", "брід", "шлях", "курган"));

        // Саванний (тепло-вітровий) акцент
        BIOME_PREFIXES.put(VillageTrade.SAVANNA, List.of("Вітр", "Акац", "Руд", "Янтар", "Степ", "Сонц", "Жовч", "Тепл"));
        BIOME_SUFFIXES.put(VillageTrade.SAVANNA, List.of("вал", "стан", "пілля", "дар", "шлях", "даль", "кент", "град"));

        TERRAIN_PREFIXES.put(Terrain.WATER, List.of("Річ", "Заріч", "Озер", "Плесо", "Тих", "Струм"));
        TERRAIN_SUFFIXES.put(Terrain.WATER, List.of("брід", "став", "порт", "гольм", "рік", "залив"));

        TERRAIN_PREFIXES.put(Terrain.HIGHLAND, List.of("Верх", "Скель", "Кам’ян", "Круч", "Висок", "Гір"));
        TERRAIN_SUFFIXES.put(Terrain.HIGHLAND, List.of("гір’я", "верш", "град", "скеля", "бург", "вал"));

        TERRAIN_PREFIXES.put(Terrain.FOREST, List.of("Ліс", "Бор", "Дібров", "Гаїв", "Пущ", "Сосн"));
        TERRAIN_SUFFIXES.put(Terrain.FOREST, List.of("бір", "ліс", "гай", "діл", "вік", "яри"));

        TERRAIN_PREFIXES.put(Terrain.OPEN, List.of());
        TERRAIN_SUFFIXES.put(Terrain.OPEN, List.of());

        LANDMARK_PREFIXES.put(Landmark.SMITHY, List.of("Кузн", "Рудн", "Ковал", "Заліз", "Горн", "Молот"));
        LANDMARK_SUFFIXES.put(Landmark.SMITHY, List.of("град", "бург", "горн", "вал", "дар", "яр"));

        LANDMARK_PREFIXES.put(Landmark.LIBRARY, List.of("Книж", "Писар", "Свит", "Грамот", "Хронік", "Мудр"));
        LANDMARK_SUFFIXES.put(Landmark.LIBRARY, List.of("град", "вік", "діл", "фельд", "даль", "город"));

        LANDMARK_PREFIXES.put(Landmark.FARM, List.of("Жнив", "Хліб", "Млин", "Жито", "Зерн", "Полі"));
        LANDMARK_SUFFIXES.put(Landmark.FARM, List.of("пілля", "долина", "став", "фельд", "град", "дар"));

        LANDMARK_PREFIXES.put(Landmark.HARBOR, List.of("Прист", "Риб", "Човн", "Якір", "Берег", "Хвиль"));
        LANDMARK_SUFFIXES.put(Landmark.HARBOR, List.of("порт", "брід", "гольм", "став", "залив", "вік"));

        LANDMARK_PREFIXES.put(Landmark.NONE, List.of());
        LANDMARK_SUFFIXES.put(Landmark.NONE, List.of());
    }

    private VillageNames() {}

    /** З’єднує основу та суфікс із коректним сполучним «о» (без подвоєнь приголосних чи зайвих голосних). */
    static String join(String prefix, String suffix) {
        String p = prefix == null ? "" : prefix.trim();
        String s = suffix == null ? "" : suffix.trim().toLowerCase(Locale.ROOT);
        if (p.isEmpty()) return capitalize(s);
        if (s.isEmpty()) return capitalize(p);
        char last = Character.toLowerCase(p.charAt(p.length() - 1));
        char first = s.charAt(0);
        String out;
        if (VOWELS.contains(last) || VOWELS.contains(first)) {
            out = (last == first ? p.substring(0, p.length() - 1) : p) + s;
        } else {
            // Soft stems ending in 'ж', 'ч', 'ш', 'щ', 'ь', 'й' blend cleanly with 'о' or directly
            String link = (last == 'ь' || last == 'й') ? "" : "о";
            out = p + link + s;
        }
        out = capitalize(out);
        return out.length() <= MAX_LENGTH ? out : out.substring(0, MAX_LENGTH);
    }

    private static String capitalize(String s) {
        if (s.isEmpty()) return s;
        return s.substring(0, 1).toUpperCase(Locale.ROOT) + s.substring(1);
    }

    private static long fnv1a(String value) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < value.length(); i++) {
            h ^= value.charAt(i);
            h *= 0x100000001b3L;
        }
        return h;
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Генерує детерміновану назву поселення, уникаючи вже зайнятих назв ({@code takenNames}, без урахування регістру).
     */
    static String generate(String pool, Context ctx, Set<String> takenNames) {
        VillageTrade biome = (ctx != null && ctx.biome() != null) ? ctx.biome() : VillageTrade.PLAINS;
        Terrain terrain = (ctx != null && ctx.terrain() != null) ? ctx.terrain() : Terrain.OPEN;
        Landmark landmark = (ctx != null && ctx.landmark() != null) ? ctx.landmark() : Landmark.NONE;

        Set<String> taken = new HashSet<>();
        if (takenNames != null) {
            for (String n : takenNames) if (n != null && !n.isBlank()) taken.add(norm(n));
        }

        long seed = fnv1a(pool == null ? "" : pool);
        List<String> tiers = new ArrayList<>();

        // Tier 1a: landmark prefix (smithy, library, farm, harbor) has top priority when present
        List<String> lp = LANDMARK_PREFIXES.getOrDefault(landmark, List.of());
        List<String> s1 = new ArrayList<>();
        s1.addAll(LANDMARK_SUFFIXES.getOrDefault(landmark, List.of()));
        s1.addAll(TERRAIN_SUFFIXES.getOrDefault(terrain, List.of()));
        s1.addAll(BIOME_SUFFIXES.getOrDefault(biome, List.of()));
        addShuffledPairs(tiers, lp, s1, seed);

        // Tier 1b: terrain prefix (water, highland, forest)
        List<String> tp = TERRAIN_PREFIXES.getOrDefault(terrain, List.of());
        addShuffledPairs(tiers, tp, s1, seed ^ 0x2545f4914f6cdd1dL);

        // Tier 2: biome primary
        List<String> p2 = BIOME_PREFIXES.getOrDefault(biome, List.of());
        List<String> s2 = new ArrayList<>(TERRAIN_SUFFIXES.getOrDefault(terrain, List.of()));
        s2.addAll(BIOME_SUFFIXES.getOrDefault(biome, List.of()));
        addShuffledPairs(tiers, p2, s2, seed ^ 0x9e3779b97f4a7c15L);

        // Tier 3: broad fallback across all biomes
        List<String> allP = new ArrayList<>();
        List<String> allS = new ArrayList<>();
        for (VillageTrade bt : VillageTrade.values()) {
            allP.addAll(BIOME_PREFIXES.getOrDefault(bt, List.of()));
            allS.addAll(BIOME_SUFFIXES.getOrDefault(bt, List.of()));
        }
        addShuffledPairs(tiers, allP, allS, seed ^ 0x517cc1b727220a95L);

        for (String candidate : tiers) {
            if (!taken.contains(norm(candidate))) return candidate;
        }
        String base = tiers.isEmpty() ? "Село" : tiers.getFirst();
        for (int n = 2; n < 1000; n++) {
            String numbered = base + " " + n;
            if (!taken.contains(norm(numbered))) return numbered;
        }
        return base;
    }

    private static void addShuffledPairs(List<String> out, List<String> prefixes, List<String> suffixes, long seed) {
        if (prefixes.isEmpty() || suffixes.isEmpty()) return;
        int np = prefixes.size();
        int ns = suffixes.size();
        int pOff = Math.floorMod(Long.hashCode(seed), np);
        int sOff = Math.floorMod(Long.hashCode(seed >>> 17), ns);
        int total = np * ns;
        for (int i = 0; i < total; i++) {
            int pi = (pOff + i) % np;
            int si = (sOff + i / np + i) % ns;
            String candidate = join(prefixes.get(pi), suffixes.get(si));
            if (!out.contains(candidate)) out.add(candidate);
        }
    }
}
