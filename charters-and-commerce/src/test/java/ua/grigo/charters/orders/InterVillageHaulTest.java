package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class InterVillageHaulTest {
    private static final String A = "v-alpha", B = "v-beta";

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

    private void seedPair() throws Exception {
        db.transaction(() -> {
            db.registerVillageTrade(A, VillageTrade.PLAINS);
            db.registerVillageTrade(B, VillageTrade.TAIGA);
            db.saveVillageBell(A, "world", 0, 64, 0, true);
            db.saveVillageBell(B, "world", 500, 64, 0, true);
            db.seed(A, "WHEAT", 900);
            db.seed(B, "WHEAT", 10);
            db.seed(B, "EMERALD", 200);
            db.seed(A, "EMERALD", 200);
            return null;
        });
    }

    @Test void autoGeneratesLargeBaleRouteWithCooldownAndDistanceBonus() throws Exception {
        seedPair();
        var haul = new HaulConfig(true, 256, 640, 64, true, 70, 40, 86400, 1, 60, 4096, 3, 25, 25, 15, 10, 60);
        var econ = new RegionalEconomy(Map.of(), List.of(), 4096, 0, 60, 0, Map.of(), haul);
        var values = new ItemValues(Map.of("WHEAT", 2, "EMERALD", 16, "COBBLESTONE", 1));

        int created = db.transaction(() ->
            econ.dispatchInterVillageHauls(db, B, Map.of("WHEAT", 640), item -> 1024, values, 0));
        assertEquals(1, created);

        var open = db.openOrdersInPool(B).stream()
            .filter(o -> o.spec().kind() == Spec.Kind.DELIVER && o.spec().target().equals("WHEAT"))
            .findFirst().orElseThrow();
        assertTrue(open.spec().goal() >= 256 && open.spec().goal() <= 640);
        assertEquals(0, open.spec().goal() % 64, "Batch must be a whole number of 64-unit bales");
        assertEquals(A, db.routeSource(open.id()));
        assertTrue(haul.distanceMultiplier(500.0) > 1.4);

        // Complete the route; cooldown prevents immediate re-creation.
        db.transaction(() -> {
            db.pickup(open.id(), "carrier", open.spec().goal());
            db.contribute(open.id(), "carrier", Spec.Kind.DELIVER, open.spec().goal());
            return null;
        });
        assertEquals(1, db.routeCompletions(A, B));
        assertEquals(1, db.routeCompletions(B, A));
        assertEquals(HaulConfig.pairKey(A, B), HaulConfig.pairKey(B, A));

        int immediate = db.transaction(() ->
            econ.dispatchInterVillageHauls(db, B, Map.of("WHEAT", 640), item -> 1024, values, 0));
        assertEquals(0, immediate, "Cooldown must prevent immediate re-dispatch");

        time.seconds += 86401;
        db.transaction(() -> {
            long cur = db.quantity(OrderStore.fund(B), "WHEAT");
            if (cur > 0) db.consume(B, Map.of("WHEAT", (int) cur));
            db.seed(A, "WHEAT", 640);
            db.seed(B, "EMERALD", 100);
            return null;
        });
        int afterCooldown = db.transaction(() ->
            econ.dispatchInterVillageHauls(db, B, Map.of("WHEAT", 640), item -> 1024, values, 0));
        assertEquals(1, afterCooldown);
    }

    @Test void warehouseQuayAddsExtraRouteSlotAndThreeTripsEstablishRouteWithDiscounts() throws Exception {
        seedPair();
        var haul = HaulConfig.DEFAULT;
        var spec = new Spec("Лугоград → Тихопілля", Spec.Kind.DELIVER, "WHEAT",
            "world\n0\n64\n0\n12", "world\n500\n64\n0\n12", 64, "EMERALD", 4, 48);

        for (int i = 0; i < 3; i++) {
            db.transaction(() -> {
                long id = db.publishRoute(A, B, spec, 2048);
                db.pickup(id, "c" + db.time(), 64);
                db.contribute(id, "c" + db.time(), Spec.Kind.DELIVER, 64);
                return null;
            });
            time.seconds += 10;
        }
        assertTrue(db.isEstablishedRoute(A, B, haul.establishedThreshold()));
        assertTrue(db.isEstablishedRoute(B, A, haul.establishedThreshold()));
        assertTrue(db.hasAnyEstablishedRoute(B, haul.establishedThreshold()));
        assertEquals(1, db.establishedRoutes(3).size());

        // Scriptorium fee receives -15% established route discount.
        var scriptorium = new Services.Scriptorium(8, 8, 2, 1800, 10, 2, Map.of(), 8, 604800);
        var services = new Services(50, scriptorium, List.of());
        var book = new Book("minecraft:mending", 1);
        db.transaction(() -> {
            db.resolve(db.prepare("buyer", "EMERALD", 50), true);
            db.resolve(db.prepare("finder", book.key(), 1), true);
            db.addSample(B, "finder", "Finder", book, 8, 0, Map.of(), 0);
            return null;
        });
        int normalFee = scriptorium.emeralds(book, 2, VillageTrade.TAIGA);
        int discountedFee = haul.discountedServicePrice(normalFee, true);
        assertTrue(discountedFee < normalFee);
        db.transaction(() -> {
            services.orderCopy(db, B, "buyer", book, 2, haul);
            return null;
        });
        assertEquals(50 - discountedFee, db.quantity("buyer", "EMERALD"));

        // Warehouse quay adds +1 extra route slot once completed.
        var quay = new Project("Склад-пристань", 0,
            List.of(new Project.Stage("Палі", Map.of("OAK_LOG", 16))),
            null, 0, false, Map.of(), "", false, false, 0, 0, 1, 0);
        var root = new Project("Комора", 50, List.of(new Project.Stage("База", Map.of("COBBLESTONE", 16))),
            null, 0, false, Map.of(Project.WAREHOUSE_QUAY, quay), "", false, false, 0, 0, 0, 0);
        assertEquals(0, db.extraRouteSlotsFor(B, root));
        db.transaction(() -> {
            var site = db.startProject(B, Project.WAREHOUSE_QUAY);
            long orderId = db.publishForProject(site, new Spec("Склад-пристань · Палі", Spec.Kind.SUPPLY,
                "OAK_LOG", "", "", 16, "EMERALD", 4, 48));
            db.resolve(db.prepare("builder", "OAK_LOG", 16), true);
            db.contribute(orderId, "builder", Spec.Kind.SUPPLY, 16);
            db.finishStage(site, Map.of("OAK_LOG", 16), true);
            return null;
        });
        assertEquals(1, db.extraRouteSlotsFor(B, root));

        // Batch & reward bonuses scale cleanly on established routes.
        assertTrue(haul.rewardFor(10, 500, true) > haul.rewardFor(10, 500, false));
        assertTrue(haul.batchSize(2000, 2000, true) >= haul.batchSize(2000, 2000, false));
    }
}
