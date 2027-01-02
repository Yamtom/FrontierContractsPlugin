package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ItemValuesAndLightingTest {
    private static final String POOL="v-lighting-test";
    private static final String FUND="fund/"+POOL;
    private static final ItemValues VALUES=new ItemValues(Map.ofEntries(
        Map.entry("COBBLESTONE",1),
        Map.entry("OAK_LOG",3),
        Map.entry("WHEAT",2),
        Map.entry("BREAD",4),
        Map.entry("TORCH",1),
        Map.entry("LANTERN",5),
        Map.entry("EMERALD",16)
    ));

    private static final class TestClock extends Clock {
        long now=1_700_000_000L;
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochSecond(now); }
    }

    @TempDir Path dir;
    private TestClock time;
    private OrderStore db;

    @BeforeEach void setUp() throws Exception {
        time=new TestClock();
        db=new OrderStore(dir.resolve("orders.db"),time);
        db.transaction(()->{db.registerVillageTrade(POOL,VillageTrade.PLAINS);return null;});
    }

    @AfterEach void tearDown() throws Exception {
        if (db!=null) db.close();
    }

    private void reopen() throws Exception {
        db.close();
        db=new OrderStore(dir.resolve("orders.db"),time);
    }

    @Test void shippedConfigDefinesCompleteValueTableAndLightingDefaults() throws Exception {
        String text=Files.readString(Path.of("src/main/resources/config.yml")).replace("\r\n","\n");
        assertEquals(1,text.lines().filter("  values:"::equals).count());
        for (String key:List.of(
                "COBBLESTONE: 1","STONE: 2","STONE_BRICKS: 2","OAK_LOG: 3","OAK_PLANKS: 1",
                "SPRUCE_LOG: 3","SPRUCE_PLANKS: 1","ACACIA_LOG: 3","WHEAT: 2","CARROT: 2",
                "CACTUS: 2","SNOW_BLOCK: 2","BREAD: 4","COAL: 2","IRON_INGOT: 8",
                "PAPER: 1","LEATHER: 4","BOOK: 6","LAPIS_LAZULI: 3","CHEST: 4","BARREL: 4",
                "TORCH: 1","LANTERN: 5","EMERALD: 16","DIAMOND: 48")) {
            assertTrue(text.contains("\n    "+key), "missing orders.values entry: "+key);
        }
        assertTrue(text.contains("\n  lighting:\n    enabled: true"));
        assertTrue(text.contains("\n    places: 4"));
        assertTrue(text.contains("\n    spacing: 6"));
        assertTrue(text.contains("\n    radius: 24"));
        assertTrue(text.contains("\n    emeralds: 2"));
        assertTrue(text.contains("\n    hours: 24"));
    }

    @Test void projectEstimatesComputeExactUnitsEmeraldEquivalentAndMissingItems() {
        var storehouse=List.of(
            new Project.Stage("Підмурок",Map.of("COBBLESTONE",64)),
            new Project.Stage("Стіни",Map.of("OAK_LOG",48)),
            new Project.Stage("Дах",Map.of("COBBLESTONE",32,"OAK_LOG",16))
        );
        var bakery=List.of(
            new Project.Stage("Підмурок печі",Map.of("COBBLESTONE",32)),
            new Project.Stage("Піч і робочий стіл",Map.of("COBBLESTONE",16,"OAK_LOG",24))
        );
        // 64*1 + 48*3 + 32*1 + 16*3 = 64 + 144 + 32 + 48 = 288 -> 18 emeralds
        assertEquals(288,VALUES.estimate(storehouse));
        assertEquals(18,VALUES.emeraldEquivalent(288));
        assertTrue(VALUES.missing(storehouse).isEmpty());
        // 32*1 + 16*1 + 24*3 = 120 -> round(120/16) = 8 emeralds
        assertEquals(120,VALUES.estimate(bakery));
        assertEquals(8,VALUES.emeraldEquivalent(120));
        assertEquals(64,VALUES.estimateStage(storehouse.getFirst()));
        assertEquals(212,VALUES.estimate(storehouse.subList(1,storehouse.size()))-VALUES.worth(Map.of("OAK_LOG",4)));

        var unknown=List.of(new Project.Stage("Етап",Map.of("COBBLESTONE",8,"GOLD_BLOCK",2,"AMETHYST_SHARD",1)));
        assertEquals(-1,VALUES.estimate(unknown));
        assertEquals(List.of("AMETHYST_SHARD","GOLD_BLOCK"),VALUES.missing(unknown));
        assertEquals(0,VALUES.emeraldEquivalent(0));
    }

    @Test void lightingChoosesEmeraldWhenAvailableAndFallsBackToFundStockUsingItemValues() throws Exception {
        var lighting=new Lighting(4,6,24,2,24);
        String area="world\n0\n64\n0\n24";

        var withEmeralds=lighting.chooseContract(area,VALUES,Map.of("EMERALD",2L,"WHEAT",16L));
        assertEquals("EMERALD",withEmeralds.reward());
        assertEquals(2,withEmeralds.amount());

        var plains=lighting.chooseContract(area,VALUES,Map.of("WHEAT",16L));
        assertEquals("WHEAT",plains.reward());
        assertEquals(16,plains.amount());

        var taiga=lighting.chooseContract(area,VALUES,Map.of("COBBLESTONE",32L));
        assertEquals("COBBLESTONE",taiga.reward());
        assertEquals(32,taiga.amount());

        var savanna=lighting.chooseContract(area,VALUES,Map.of("OAK_LOG",32L));
        assertEquals("OAK_LOG",savanna.reward());
        assertEquals(11,savanna.amount()); // ceil(32 / 3)

        // Empty fund cannot publish a lighting contract.
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->db.publishLighting(POOL,lighting,area,VALUES)));
        assertTrue(Lighting.blocksHostileSpawns(1));
        assertTrue(Lighting.blocksHostileSpawns(14));
        assertFalse(Lighting.blocksHostileSpawns(0));
    }

    @Test void lightingLifecycleSpacingMigrationAndPersistence() throws Exception {
        var lighting=new Lighting(2,6,24,2,24);
        String area="world\n0\n64\n0\n24";
        db.transaction(()->{db.seed(POOL,"COBBLESTONE",32);return null;});

        long orderId=db.transaction(()->db.publishLighting(POOL,lighting,area,VALUES));
        assertEquals(orderId,db.transaction(()->db.publishLighting(POOL,lighting,area,VALUES)));
        assertEquals(0,db.quantity(FUND,"COBBLESTONE"));

        var r1=db.transaction(()->db.lightPlace(orderId,"a","world",0,64,0,lighting.spacing()));
        assertEquals(1,r1.added());
        assertFalse(r1.completed());
        assertEquals(1,r1.done());

        reopen();
        var tooClose=db.transaction(()->db.lightPlace(orderId,"b","world",5,64,0,lighting.spacing()));
        assertEquals(0,tooClose.added());
        assertFalse(tooClose.completed());
        assertEquals(1,tooClose.done());

        var r2=db.transaction(()->db.lightPlace(orderId,"b","world",6,64,0,lighting.spacing()));
        assertEquals(1,r2.added());
        assertTrue(r2.completed());
        assertEquals(2,r2.done());
        assertEquals(16,db.quantity("a","COBBLESTONE"));
        assertEquals(16,db.quantity("b","COBBLESTONE"));
        assertEquals(2,db.lightingPlaces(POOL).size());

        // Migrate pool and ensure lighting_places move cleanly.
        String moved="v-lighting-moved";
        db.transaction(()->{
            db.registerVillageTrade(moved,VillageTrade.PLAINS);
            db.adoptPool(POOL,moved);
            return null;
        });
        assertTrue(db.lightingPlaces(POOL).isEmpty());
        assertEquals(2,db.lightingPlaces(moved).size());
    }
}
