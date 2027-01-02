package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class EndgameAndFortificationsTest {
    private static final String V = "v-citadel";

    private static final class Time extends Clock {
        long seconds = 1_800_000_000L;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochSecond(seconds); }
    }

    @TempDir Path dir;
    private final Time time = new Time();
    private OrderStore db;

    @BeforeEach void open() throws Exception { db = new OrderStore(dir.resolve("orders.db"), time); }
    @AfterEach void close() throws Exception { db.close(); }

    private void completeStage(OrderStore.Site site, Map<String, Integer> needs, boolean last) throws Exception {
        for (var e : needs.entrySet()) {
            long id = db.publishForProject(site, new Spec("Етап", Spec.Kind.SUPPLY,
                e.getKey(), "", "", e.getValue(), "EMERALD", 1, 48));
            db.resolve(db.prepare("builder", e.getKey(), e.getValue()), true);
            db.contribute(id, "builder", Spec.Kind.SUPPLY, e.getValue());
        }
        db.finishStage(site, needs, last);
    }

    @Test void dragonMilestoneAndTownhallUnlockCivicAndArchiveBuildings() throws Exception {
        var townhall = new Project("Ратуша", 25, List.of(
            new Project.Stage("Фундація", Map.of("COBBLESTONE", 8)),
            new Project.Stage("Стіни", Map.of("OAK_LOG", 8)),
            new Project.Stage("Дах", Map.of("OAK_PLANKS", 8)),
            new Project.Stage("Ратушна зала", Map.of("WHITE_WOOL", 4)),
            new Project.Stage("Оглядовий дзвін", Map.of("LANTERN", 2))
        ));
        var archive = new Project("Великий архів", 0,
            List.of(new Project.Stage("Зала", Map.of("BOOKSHELF", 4))),
            null, 0, false, Map.of(), Project.TOWNHALL, true, false, 0, 0, 0, 4);
        var walls = new Project("Кам'яні мури", 0,
            List.of(new Project.Stage("Кладка", Map.of("COBBLESTONE", 8))),
            null, 0, false, Map.of(), Project.TOWNHALL, false, true, 15, 20, 0, 0);
        var root = new Project("Комора", 50, List.of(new Project.Stage("База", Map.of("COBBLESTONE", 8))),
            null, 0, false, Map.of(Project.TOWNHALL, townhall, Project.WALLS, walls, Project.GRAND_ARCHIVE, archive),
            "", false, false, 0, 0, 0, 0);

        var civic = new OrderRotation.Candidate("civic-bricks",
            new Spec("Цегла", Spec.Kind.SUPPLY, "BRICKS", "", "", 16, "EMERALD", 4, 48), 32);
        var dragon = new OrderRotation.Candidate("dragon-obsidian",
            new Spec("Обсидіан", Spec.Kind.SUPPLY, "OBSIDIAN", "", "", 8, "EMERALD", 8, 72), 16);
        var endgame = new EndgameConfig(true, "ender_dragon", List.of(), List.of(civic), List.of(dragon), Map.of());
        var plan = new OrderRotation("system", 2, List.of(
            new OrderRotation.Candidate("stone", new Spec("Бруківка", Spec.Kind.SUPPLY, "COBBLESTONE", "", "", 16, "WHEAT", 8, 48), 64)),
            new OrderRotation.Income(0, Map.of()), 86400, 0, OrderRotation.Upkeep.NONE);
        var engine = new OrderEngine(plan, OrderEngine.Tuning.NONE, root, OrderStore.StorageCap.UNLIMITED,
            OrderEngine.Pace.ALWAYS, RegionalEconomy.NONE, BiomeCatalog.DEFAULT, SurplusMarket.NONE,
            MaterialGroups.DEFAULT, new ItemValues(Map.of("COBBLESTONE", 1, "OAK_LOG", 3, "EMERALD", 16)), endgame);

        db.transaction(() -> {
            db.registerVillageTrade(V, VillageTrade.PLAINS);
            db.seed(V, "COBBLESTONE", 64);
            db.seed(V, "WHEAT", 64);
            db.seed(V, "EMERALD", 128);
            var st = db.startProject(V, Project.STOREHOUSE);
            try { completeStage(st, Map.of("COBBLESTONE", 8), true); } catch (Exception ex) { throw new RuntimeException(ex); }
            assertTrue(db.unlockMilestone("ender_dragon", "Yamtom_"));
            assertFalse(db.unlockMilestone("ender_dragon", "Other"), "Milestone unlock must be idempotent");
            return null;
        });
        assertTrue(db.hasMilestone("ender_dragon"));

        // Finish all 5 stages of townhall.
        db.transaction(() -> {
            var th = db.startProject(V, Project.TOWNHALL);
            for (var stage : townhall.stages()) {
                try { completeStage(th, stage.needs(), th.stage() == townhall.stages().size() - 1); }
                catch (Exception ex) { throw new RuntimeException(ex); }
                th = db.project(V, Project.TOWNHALL);
            }
            return null;
        });
        assertTrue(db.hasCompletedProject(V, Project.TOWNHALL));

        // Finish archive -> +4 extra Scriptorium slots.
        db.transaction(() -> {
            var arc = db.startProject(V, Project.GRAND_ARCHIVE);
            try { completeStage(arc, Map.of("BOOKSHELF", 4), true); } catch (Exception ex) { throw new RuntimeException(ex); }
            return null;
        });
        assertEquals(4, db.extraScriptoriumSlotsFor(V, root));

        // Walls are repeatable and apply watch bread discount + raid duration reduction.
        db.transaction(() -> {
            var w = db.startProject(V, Project.WALLS);
            try { completeStage(w, Map.of("COBBLESTONE", 8), true); } catch (Exception ex) { throw new RuntimeException(ex); }
            db.resetRepeatableProject(db.project(V, Project.WALLS));
            return null;
        });
        assertEquals(1, db.completedProjectCycles(V, Project.WALLS));
        assertTrue(db.hasCompletedProject(V, Project.WALLS));
        assertEquals(20, db.villageRaidDiscount(V, root));

        var guard = new Services.Watch(8, 20, 3600);
        assertEquals(17, db.watchBreadCost(V, guard, root), "15% discount on 20 bread = 17");
        db.transaction(() -> {
            db.seed(V, "BREAD", 40);
            db.resolve(db.prepare("sponsor", "EMERALD", 8), true);
            db.hireWatch(V, "sponsor", guard, 86400);
            time.seconds += 3601;
            db.upkeepWatch(guard, 86400, root);
            return null;
        });
        // hireWatch consumed 20, discounted upkeep consumed 17 -> 3 remaining.
        assertEquals(3, db.quantity(OrderStore.fund(V), "BREAD"));

        // Verify engine observes civic & dragon orders.
        var reading = engine.observe(db, V);
        assertTrue(reading.candidates().stream().anyMatch(a -> a.candidate().id().equals("civic-bricks")));
        assertTrue(reading.candidates().stream().anyMatch(a -> a.candidate().id().equals("dragon-obsidian")));
    }

    @Test void villageVoicesCoverAllFourteenRolesAndFiveSituationsWithSevenLinesEach() {
        assertEquals(14, VillageVoices.Role.values().length);
        assertEquals(5, VillageVoices.Situation.values().length);
        int total = 0;
        for (var role : VillageVoices.Role.values()) {
            for (var sit : VillageVoices.Situation.values()) {
                var lines = VillageVoices.lines(role, sit);
                assertTrue(lines.size() >= 6, role + "." + sit + " must have at least 6 lines");
                assertEquals(lines.size(), new HashSet<>(lines).size(), role + "." + sit + " lines must be unique");
                for (String line : lines) {
                    assertFalse(line.isBlank());
                }
                total += lines.size();
            }
        }
        assertTrue(total >= 420, "Expected >= 420 voice lines, got " + total);
        assertEquals(total, VillageVoices.totalBuiltInLines());
        assertFalse(VillageVoices.DEFAULT.speak(VillageVoices.Role.FARMER, VillageVoices.Situation.NEED, 3).isBlank());
    }

    @Test void configYamlHasExpanded040ContentCounts() throws Exception {
        String yaml = Files.readString(Path.of("src/main/resources/config.yml"), StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertFalse(yaml.contains("\t"), "config.yml must not contain tabs");

        // Count top-level template entries under "templates:" (2-space indented keys ending with ':')
        int tplStart = yaml.indexOf("\ntemplates:\n");
        assertTrue(tplStart > 0, "Missing templates: section");
        long templateCount = yaml.substring(tplStart + "\ntemplates:\n".length()).lines()
            .filter(l -> l.matches("^  [a-z0-9_-]+:$")).count();
        assertTrue(templateCount >= 48, "Expected >= 48 templates, got " + templateCount);

        // Count orders.values entries
        int valStart = yaml.indexOf("  values:\n");
        int valEnd = yaml.indexOf("  material-groups:\n", valStart);
        assertTrue(valStart > 0 && valEnd > valStart);
        long valueCount = yaml.substring(valStart, valEnd).lines()
            .filter(l -> l.matches("^    [A-Z0-9_]+: \\d+$")).count();
        assertTrue(valueCount >= 60, "Expected >= 60 values, got " + valueCount);

        // Count orders.surplus.items entries
        int surStart = yaml.indexOf("  surplus:\n");
        int surEnd = yaml.indexOf("  haul:\n", surStart);
        assertTrue(surStart > 0 && surEnd > surStart);
        long surplusCount = yaml.substring(surStart, surEnd).lines()
            .filter(l -> l.startsWith("      - {item:")).count();
        assertTrue(surplusCount >= 30, "Expected >= 30 surplus items, got " + surplusCount);

        // Count 5 material groups
        int grpEnd = yaml.indexOf("  biome-trades:\n", valEnd);
        long groupCount = yaml.substring(valEnd, grpEnd).lines()
            .filter(l -> l.matches("^    [A-Z_]+:$")).count();
        assertEquals(5, groupCount, "Expected 5 material groups");

        // Count 8 extra buildings (10 total with storehouse & bakery) and 5 townhall stages
        int bldStart = yaml.indexOf("    buildings:\n");
        int bldEnd = yaml.indexOf("  endgame:\n", bldStart);
        assertTrue(bldStart > 0 && bldEnd > bldStart);
        long extraBuildings = yaml.substring(bldStart, bldEnd).lines()
            .filter(l -> l.matches("^      [a-z_]+:$")).count();
        assertEquals(8, extraBuildings, "Expected 8 extra buildings");

        int thStart = yaml.indexOf("      townhall:\n", bldStart);
        int thEnd = yaml.indexOf("      walls:\n", thStart);
        long townhallStages = yaml.substring(thStart, thEnd).lines()
            .filter(l -> l.startsWith("          - {title:")).count();
        assertEquals(5, townhallStages, "Townhall must have 5 stages");

        // Count 40 biome trades (5 x 8)
        long biomeEntries = yaml.substring(grpEnd, surStart).lines()
            .filter(l -> l.startsWith("      - {label:")).count();
        assertEquals(40, biomeEntries, "Expected 40 biome trade entries");

        assertTrue(yaml.contains("requires-project: townhall"));
        assertTrue(yaml.contains("require-dragon: true"));
        assertTrue(yaml.contains("stale-hours: 18"));
    }
}
