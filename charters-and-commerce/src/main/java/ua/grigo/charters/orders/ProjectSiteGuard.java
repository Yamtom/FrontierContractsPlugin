package ua.grigo.charters.orders;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Архітектурна межа між {@code Charters & Commerce} та {@code YMCAdventure} для блокового будівництва:
 * <ul>
 *   <li><b>{@code YMCAdventure}</b> ({@code ConstructionQueue}) відповідає за багатоетапне зведення
 *       сезонного форпосту зі структурних шаблонів {@code .nbt}.</li>
 *   <li><b>{@code Charters & Commerce}</b> відповідає за економічні проєкти ванільних сіл
 *       ({@code Комора}, {@code Пекарня}) та після завершення проєкту опційно ставить лише
 *       компактну пам'ятну споруду {@code 3×3} ({@code orders.project.place-blocks: true}).</li>
 * </ul>
 * Чисті правила перевірки ділянки без залежностей від Bukkit (покрито JUnit).
 * Розміщення блоків у світі виконує {@link ProjectSitePlacer}.
 */
final class ProjectSiteGuard {
    static final int MAX_RELIEF = 4;

    private static final Pattern MAN_MADE = Pattern.compile(
        "_(planks|stairs|slab|door|trapdoor|fence|fence_gate|wall|bed|wool|carpet|concrete|concrete_powder|"
            + "glazed_terracotta|sign|banner|button|pressure_plate|glass|glass_pane|shulker_box|rail|bricks)$"
            + "|^(stripped_|waxed_|polished_|chiseled_|cut_|smooth_stone|smooth_quartz)"
            + "|^(glass|glass_pane|bricks|cobblestone|mossy_cobblestone|farmland|dirt_path|torch|wall_torch|"
            + "soul_torch|lantern|soul_lantern|crafting_table|furnace|blast_furnace|smoker|chest|trapped_chest|"
            + "barrel|ladder|rail|scaffolding|hay_block|bookshelf|lectern|bell|iron_block|gold_block|"
            + "diamond_block|emerald_block|redstone_wire|cake|anvil|chipped_anvil|damaged_anvil|cauldron|composter|"
            + "grindstone|smithing_table|cartography_table|fletching_table|loom|stonecutter|brewing_stand)$"
    );

    private static final Set<String> NATURAL_GROUND = Set.of(
        "grass_block", "dirt", "coarse_dirt", "podzol", "rooted_dirt",
        "sand", "red_sand", "sandstone", "red_sandstone", "snow_block",
        "gravel", "stone", "andesite", "diorite", "granite", "tuff",
        "clay", "mud", "terracotta", "mycelium", "moss_block"
    );

    private static final Set<String> CLEAR_FLORA = Set.of(
        "air", "cave_air", "void_air", "short_grass", "tall_grass", "fern", "large_fern",
        "snow", "bush", "dead_bush", "leaf_litter", "brown_mushroom", "red_mushroom",
        "pink_petals", "wildflowers", "dandelion", "poppy", "blue_orchid", "allium",
        "azure_bluet", "oxeye_daisy", "cornflower", "lily_of_the_valley", "sunflower",
        "lilac", "rose_bush", "peony", "red_tulip", "orange_tulip", "white_tulip", "pink_tulip"
    );

    record Cell(int groundY, String groundKey, List<String> aboveKeys, boolean hasTileEntity, boolean playerEdited) {
        Cell(int groundY, String groundKey, List<String> aboveKeys, boolean hasTileEntity) {
            this(groundY, groundKey, aboveKeys, hasTileEntity, false);
        }
    }

    record CheckResult(boolean safe, String reasonUk) {
        static final CheckResult OK = new CheckResult(true, "ok");
    }

    enum History { CLEAR, EDITED, UNAVAILABLE }

    static History historyResult(Object result) {
        if (!(result instanceof List<?> rows)) return History.UNAVAILABLE;
        for (Object row : rows) {
            if (!(row instanceof String[] fields) || fields.length < 2 || fields[1] == null || fields[1].isBlank()) {
                return History.UNAVAILABLE;
            }
            if (!fields[1].startsWith("#")) return History.EDITED;
        }
        return History.CLEAR;
    }

    private ProjectSiteGuard() {}

    static String bare(String materialKey) {
        if (materialKey == null) return "";
        String lower = materialKey.toLowerCase(Locale.ROOT).trim();
        return lower.startsWith("minecraft:") ? lower.substring("minecraft:".length()) : lower;
    }

    /** Чи схожий блок на поставлений гравцем або частину рукотворної будівлі. */
    static boolean isManMade(String materialKey) {
        String key = bare(materialKey);
        if (key.isEmpty() || key.equals("moss_carpet")) return false;
        return MAN_MADE.matcher(key).find();
    }

    /** Чи придатний блок ґрунту як основа для компактної споруди {@code 3×3}. */
    static boolean isNaturalGround(String materialKey) {
        String key = bare(materialKey);
        if (key.isEmpty() || isManMade(key)) return false;
        return NATURAL_GROUND.contains(key);
    }

    /** Чи можна безпечно замінити блок над ґрунтом (повітря, трава, квіти, шар снігу). */
    static boolean isClearAirOrFlora(String materialKey) {
        String key = bare(materialKey);
        if (key.isEmpty() || isManMade(key)) return false;
        return CLEAR_FLORA.contains(key);
    }

    /**
     * Перевіряє зріз ділянки {@code 3×3} (9 клітинок): природний ґрунт із перепадом до 4 блоків,
     * жодних блоків гравця чи tile entity та чисті 3 блоки повітря/трави зверху.
     */
    static CheckResult evaluatePlot(List<Cell> cells) {
        if (cells == null || cells.size() != 9) {
            return new CheckResult(false, "неповна ділянка 3×3");
        }
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (Cell cell : cells) {
            if (cell == null) return new CheckResult(false, "порожня клітинка");
            if (cell.playerEdited()) return new CheckResult(false, "гравець змінював ділянку");
            if (cell.hasTileEntity()) return new CheckResult(false, "на ділянці є контейнер або блок-механізм");
            if (isManMade(cell.groundKey())) return new CheckResult(false, "під ногами блок гравця (" + bare(cell.groundKey()) + ")");
            if (!isNaturalGround(cell.groundKey())) return new CheckResult(false, "непридатний ґрунт (" + bare(cell.groundKey()) + ")");
            if (cell.groundY() < minY) minY = cell.groundY();
            if (cell.groundY() > maxY) maxY = cell.groundY();
            if (cell.aboveKeys() != null) {
                for (String above : cell.aboveKeys()) {
                    if (isManMade(above)) return new CheckResult(false, "на ділянці є блок гравця (" + bare(above) + ")");
                    if (!isClearAirOrFlora(above)) return new CheckResult(false, "ділянка зайнята (" + bare(above) + ")");
                }
            }
        }
        if (maxY - minY > MAX_RELIEF) {
            return new CheckResult(false, "нерівний рельєф (перепад " + (maxY - minY) + " бл.)");
        }
        return CheckResult.OK;
    }
}
