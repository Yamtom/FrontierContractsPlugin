package ua.grigo.charters.orders;

import java.util.Locale;
import java.util.Map;

/**
 * Повна українська база назв біомів для ванільного Minecraft ({@code minecraft:*})
 * та усіх 95 біомів датапаку <b>Terralith v2.6.5+26.3</b> ({@code terralith:*}).
 * Також визначає відповідний кліматичний профіль {@link VillageTrade} для сіл у біомах Terralith.
 */
final class BiomeNames {

    private static final Map<String, String> NAMES_UK = Map.ofEntries(
        // === Terralith v2.6.5+26.3 (усі 95 біомів, включно з 11 печерними) ===
        Map.entry("terralith:alpha_islands", "Альфа-острови"),
        Map.entry("terralith:alpha_islands_winter", "Зимові Альфа-острови"),
        Map.entry("terralith:alpine_grove", "Альпійський гай"),
        Map.entry("terralith:alpine_highlands", "Альпійське високогір’я"),
        Map.entry("terralith:amethyst_canyon", "Аметистовий каньйон"),
        Map.entry("terralith:amethyst_rainforest", "Аметистовий тропічний ліс"),
        Map.entry("terralith:ancient_sands", "Давні піски"),
        Map.entry("terralith:arid_highlands", "Посушливе високогір’я"),
        Map.entry("terralith:ashen_savanna", "Попільна савана"),
        Map.entry("terralith:basalt_cliffs", "Базальтові скелі"),
        Map.entry("terralith:birch_taiga", "Березова тайга"),
        Map.entry("terralith:blooming_plateau", "Квітуче плато"),
        Map.entry("terralith:blooming_valley", "Квітуча долина"),
        Map.entry("terralith:brushland", "Чагарники"),
        Map.entry("terralith:bryce_canyon", "Каньйон Брайс"),
        Map.entry("terralith:caldera", "Кальдера"),
        Map.entry("terralith:cave/andesite_caves", "Андезитові печери"),
        Map.entry("terralith:cave/deep_caves", "Глибокі печери"),
        Map.entry("terralith:cave/diorite_caves", "Діоритові печери"),
        Map.entry("terralith:cave/frostfire_caves", "Печери морозного вогню"),
        Map.entry("terralith:cave/fungal_caves", "Грибні печери"),
        Map.entry("terralith:cave/granite_caves", "Гранітні печери"),
        Map.entry("terralith:cave/infested_caves", "Заражені печери"),
        Map.entry("terralith:cave/mantle_caves", "Мантійні печери"),
        Map.entry("terralith:cave/thermal_caves", "Термальні печери"),
        Map.entry("terralith:cave/tuff_caves", "Туфові печери"),
        Map.entry("terralith:cave/underground_jungle", "Підземні джунглі"),
        Map.entry("terralith:cloud_forest", "Хмарний ліс"),
        Map.entry("terralith:cold_shrubland", "Холодні чагарники"),
        Map.entry("terralith:deep_warm_ocean", "Глибокий теплий океан"),
        Map.entry("terralith:desert_canyon", "Пустельний каньйон"),
        Map.entry("terralith:desert_oasis", "Пустельний оазис"),
        Map.entry("terralith:desert_spires", "Пустельні шпилі"),
        Map.entry("terralith:emerald_peaks", "Смарагдові вершини"),
        Map.entry("terralith:forested_highlands", "Лісисті верховини"),
        Map.entry("terralith:fractured_savanna", "Розколота савана"),
        Map.entry("terralith:frozen_cliffs", "Крижані скелі"),
        Map.entry("terralith:glacial_chasm", "Льодовикова прірва"),
        Map.entry("terralith:granite_cliffs", "Гранітні скелі"),
        Map.entry("terralith:gravel_beach", "Гравійний берег"),
        Map.entry("terralith:gravel_desert", "Гравійна пустеля"),
        Map.entry("terralith:haze_mountain", "Імлиста гора"),
        Map.entry("terralith:highlands", "Високогір’я"),
        Map.entry("terralith:hot_shrubland", "Спекотні чагарники"),
        Map.entry("terralith:ice_marsh", "Крижані болота"),
        Map.entry("terralith:jungle_mountains", "Джунглеві гори"),
        Map.entry("terralith:lavender_forest", "Лавандовий ліс"),
        Map.entry("terralith:lavender_valley", "Лавандова долина"),
        Map.entry("terralith:lush_desert", "Квітуча пустеля"),
        Map.entry("terralith:lush_valley", "Пишна долина"),
        Map.entry("terralith:mirage_isles", "Острови міражів"),
        Map.entry("terralith:moonlight_grove", "Місячний гай"),
        Map.entry("terralith:moonlight_valley", "Місячна долина"),
        Map.entry("terralith:orchid_swamp", "Орхідейне болото"),
        Map.entry("terralith:painted_mountains", "Барвисті гори"),
        Map.entry("terralith:red_oasis", "Червоний оазис"),
        Map.entry("terralith:rocky_jungle", "Скелясті джунглі"),
        Map.entry("terralith:rocky_mountains", "Скелясті гори"),
        Map.entry("terralith:rocky_shrubland", "Скелясті чагарники"),
        Map.entry("terralith:sakura_grove", "Сакуровий гай"),
        Map.entry("terralith:sakura_valley", "Сакурова долина"),
        Map.entry("terralith:sandstone_valley", "Пісковикова долина"),
        Map.entry("terralith:savanna_badlands", "Саванні пустища"),
        Map.entry("terralith:savanna_slopes", "Саванні схили"),
        Map.entry("terralith:scarlet_mountains", "Багряні гори"),
        Map.entry("terralith:shield", "Кам’яний щит"),
        Map.entry("terralith:shield_clearing", "Галявина щита"),
        Map.entry("terralith:shrubland", "Чагарникова рівнина"),
        Map.entry("terralith:siberian_grove", "Сибірський гай"),
        Map.entry("terralith:siberian_taiga", "Сибірська тайга"),
        Map.entry("terralith:skylands_autumn", "Осінні піднебесні острови"),
        Map.entry("terralith:skylands_spring", "Весняні піднебесні острови"),
        Map.entry("terralith:skylands_summer", "Літні піднебесні острови"),
        Map.entry("terralith:skylands_winter", "Зимові піднебесні острови"),
        Map.entry("terralith:snowy_badlands", "Засніжені пустища"),
        Map.entry("terralith:snowy_cherry_grove", "Засніжений вишневий гай"),
        Map.entry("terralith:snowy_maple_forest", "Засніжений кленовий ліс"),
        Map.entry("terralith:snowy_shield", "Засніжений щит"),
        Map.entry("terralith:steppe", "Степ"),
        Map.entry("terralith:stony_spires", "Кам’яні шпилі"),
        Map.entry("terralith:temperate_highlands", "Помірне високогір’я"),
        Map.entry("terralith:tropical_jungle", "Тропічні джунглі"),
        Map.entry("terralith:valley_clearing", "Долинна галявина"),
        Map.entry("terralith:volcanic_crater", "Вулканічний кратер"),
        Map.entry("terralith:volcanic_peaks", "Вулканічні піки"),
        Map.entry("terralith:warm_river", "Тепла річка"),
        Map.entry("terralith:warped_mesa", "Химерна меса"),
        Map.entry("terralith:white_cliffs", "Білі скелі"),
        Map.entry("terralith:white_mesa", "Біла меса"),
        Map.entry("terralith:windswept_spires", "Вітряні шпилі"),
        Map.entry("terralith:wintry_forest", "Зимовий ліс"),
        Map.entry("terralith:wintry_lowlands", "Зимові низини"),
        Map.entry("terralith:yellowstone", "Єллоустоун"),
        Map.entry("terralith:yosemite_cliffs", "Йосемітські скелі"),
        Map.entry("terralith:yosemite_lowlands", "Йосемітські низини"),

        // === Ванільні біоми Minecraft (Overworld / Nether / End) ===
        Map.entry("minecraft:plains", "Рівнини"),
        Map.entry("minecraft:taiga", "Тайга"),
        Map.entry("minecraft:snowy_plains", "Засніжені рівнини"),
        Map.entry("minecraft:desert", "Пустеля"),
        Map.entry("minecraft:savanna", "Савана"),
        Map.entry("minecraft:meadow", "Луки"),
        Map.entry("minecraft:cherry_grove", "Вишневий гай"),
        Map.entry("minecraft:pale_garden", "Блідий сад"),
        Map.entry("minecraft:forest", "Ліс"),
        Map.entry("minecraft:birch_forest", "Березовий ліс"),
        Map.entry("minecraft:dark_forest", "Темний ліс"),
        Map.entry("minecraft:flower_forest", "Квітковий ліс"),
        Map.entry("minecraft:sunflower_plains", "Соняшникові рівнини"),
        Map.entry("minecraft:swamp", "Болото"),
        Map.entry("minecraft:mangrove_swamp", "Мангрове болото"),
        Map.entry("minecraft:jungle", "Джунглі"),
        Map.entry("minecraft:sparse_jungle", "Рідколісся джунглів"),
        Map.entry("minecraft:bamboo_jungle", "Бамбукові джунглі"),
        Map.entry("minecraft:badlands", "Пустища"),
        Map.entry("minecraft:eroded_badlands", "Вивітрені пустища"),
        Map.entry("minecraft:wooded_badlands", "Лісисті пустища"),
        Map.entry("minecraft:old_growth_pine_taiga", "Прадавня соснова тайга"),
        Map.entry("minecraft:old_growth_spruce_taiga", "Прадавня ялинова тайга"),
        Map.entry("minecraft:old_growth_birch_forest", "Прадавній березовий ліс"),
        Map.entry("minecraft:snowy_taiga", "Засніжена тайга"),
        Map.entry("minecraft:grove", "Гірський гай"),
        Map.entry("minecraft:snowy_slopes", "Засніжені схили"),
        Map.entry("minecraft:jagged_peaks", "Зубчасті вершини"),
        Map.entry("minecraft:frozen_peaks", "Замерзлі вершини"),
        Map.entry("minecraft:stony_peaks", "Кам’янисті вершини"),
        Map.entry("minecraft:windswept_hills", "Вітряні пагорби"),
        Map.entry("minecraft:windswept_forest", "Вітряний ліс"),
        Map.entry("minecraft:windswept_gravelly_hills", "Вітряні гравійні пагорби"),
        Map.entry("minecraft:windswept_savanna", "Вітряна савана"),
        Map.entry("minecraft:savanna_plateau", "Плато савани"),
        Map.entry("minecraft:stony_shore", "Кам’янистий берег"),
        Map.entry("minecraft:beach", "Пляж"),
        Map.entry("minecraft:snowy_beach", "Засніжений пляж"),
        Map.entry("minecraft:river", "Річка"),
        Map.entry("minecraft:frozen_river", "Замерзла річка"),
        Map.entry("minecraft:ice_spikes", "Крижані піки"),
        Map.entry("minecraft:mushroom_fields", "Грибні поля"),
        Map.entry("minecraft:ocean", "Океан"),
        Map.entry("minecraft:deep_ocean", "Глибокий океан"),
        Map.entry("minecraft:warm_ocean", "Теплий океан"),
        Map.entry("minecraft:lukewarm_ocean", "Помірно теплий океан"),
        Map.entry("minecraft:cold_ocean", "Холодний океан"),
        Map.entry("minecraft:frozen_ocean", "Замерзлий океан"),
        Map.entry("minecraft:deep_lukewarm_ocean", "Глибокий помірно теплий океан"),
        Map.entry("minecraft:deep_cold_ocean", "Глибокий холодний океан"),
        Map.entry("minecraft:deep_frozen_ocean", "Глибокий замерзлий океан"),
        Map.entry("minecraft:dripstone_caves", "Сталактитові печери"),
        Map.entry("minecraft:lush_caves", "Пишні печери"),
        Map.entry("minecraft:deep_dark", "Глибока темрява"),
        Map.entry("minecraft:nether_wastes", "Пустки Незеру"),
        Map.entry("minecraft:crimson_forest", "Багряний ліс"),
        Map.entry("minecraft:warped_forest", "Химерний ліс"),
        Map.entry("minecraft:soul_sand_valley", "Долина піску душ"),
        Map.entry("minecraft:basalt_deltas", "Базальтові дельти"),
        Map.entry("minecraft:the_end", "Енд"),
        Map.entry("minecraft:end_highlands", "Височини Енду"),
        Map.entry("minecraft:end_midlands", "Середзем’я Енду"),
        Map.entry("minecraft:small_end_islands", "Малі острови Енду"),
        Map.entry("minecraft:end_barrens", "Пустища Енду")
    );

    private BiomeNames() {}

    static String normalizeKey(String raw) {
        if (raw == null) return "";
        String key = raw.trim().toLowerCase(Locale.ROOT);
        if (key.isEmpty()) return "";
        return key.contains(":") ? key : "minecraft:" + key;
    }

    static boolean hasKnownUk(String biomeKey) {
        return NAMES_UK.containsKey(normalizeKey(biomeKey));
    }

    static int terralithCount() {
        int count = 0;
        for (String key : NAMES_UK.keySet()) {
            if (key.startsWith("terralith:")) count++;
        }
        return count;
    }

    /** Українська назва біому, або охайна форматована назва ID для невідомого стороннього датапаку. */
    static String labelUk(String biomeKey) {
        String norm = normalizeKey(biomeKey);
        if (norm.isEmpty()) return "Невідомий біом";
        String hit = NAMES_UK.get(norm);
        if (hit != null) return hit;
        String path = norm.substring(norm.indexOf(':') + 1);
        int slash = path.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < path.length()) {
            path = path.substring(slash + 1);
        }
        String spaced = path.replace('_', ' ').replace('-', ' ').trim();
        if (spaced.isEmpty()) return "Невідомий біом";
        StringBuilder sb = new StringBuilder(spaced.length());
        boolean cap = true;
        for (int i = 0; i < spaced.length(); i++) {
            char c = spaced.charAt(i);
            if (c == ' ') {
                sb.append(c);
                cap = true;
            } else if (cap) {
                sb.append(Character.toUpperCase(c));
                cap = false;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Визначає найближчий торговельний профіль {@link VillageTrade} для села у будь-якому
     * біомі ванільного Minecraft або Terralith.
     */
    static VillageTrade inferVillageTrade(String biomeKey) {
        String norm = normalizeKey(biomeKey);
        if (norm.isEmpty()) return VillageTrade.PLAINS;
        String path = norm.substring(norm.indexOf(':') + 1);
        if (containsAny(path, "snow", "frozen", "glacial", "ice", "wintry", "winter", "frost", "alpha_islands_winter")) {
            return VillageTrade.SNOWY;
        }
        if (containsAny(path, "desert", "oasis", "sands", "sandstone", "mesa", "arid", "mirage", "bryce")) {
            return VillageTrade.DESERT;
        }
        if (containsAny(path, "savanna", "badlands", "brushland", "hot_shrubland", "steppe")) {
            return VillageTrade.SAVANNA;
        }
        if (containsAny(path, "taiga", "siberian", "alpine", "shield", "yosemite", "yellowstone", "grove",
                "highlands", "mountain", "cliffs", "peaks", "spires", "cold_shrubland", "caldera", "volcanic")) {
            return VillageTrade.TAIGA;
        }
        return VillageTrade.PLAINS;
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }
}
