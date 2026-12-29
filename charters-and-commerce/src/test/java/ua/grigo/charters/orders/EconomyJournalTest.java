package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class EconomyJournalTest {
    private static final String POOL = "v-taiga", FUND = OrderStore.fund(POOL);
    private static final Instant START = Instant.parse("2026-12-29T10:00:00Z");

    @TempDir Path dir;
    private OrderStore db;

    @BeforeEach void open() throws Exception { reopen(0); }
    @AfterEach void close() throws Exception { if (db != null) db.close(); }
    private void reopen(long seconds) throws Exception {
        if (db != null) db.close();
        db = new OrderStore(dir.resolve("orders.db"), Clock.fixed(START.plusSeconds(seconds), ZoneOffset.UTC));
    }

    private long userVersion() throws Exception {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("orders.db"));
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("PRAGMA user_version")) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }

    private Map<String, Long> totalBalances() throws Exception {
        var totals = new HashMap<String, Long>();
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("orders.db"));
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT item, sum(n) FROM balance GROUP BY item")) {
            while (rs.next()) totals.put(rs.getString(1), rs.getLong(2));
        }
        return totals;
    }

    private Map<String, Long> openEscrow() throws Exception {
        var totals = new HashMap<String, Long>();
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("orders.db"));
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("""
                 SELECT reward, sum(amount - coalesce((SELECT sum(n) FROM payouts WHERE order_id=o.id), 0))
                 FROM orders o LEFT JOIN personal p ON p.order_id=o.id
                 WHERE o.state='OPEN' AND coalesce(p.special,0)=0
                 GROUP BY reward
                 """)) {
            while (rs.next()) totals.put(rs.getString(1), rs.getLong(2));
        }
        return totals;
    }

    /** A project that has already been brought this much. */
    private OrderStore.Site projectWith(String item, int n) throws SQLException {
        var site = db.startProject(POOL, Project.STOREHOUSE);
        long id = db.publishForProject(site, new Spec("Комора", Spec.Kind.SUPPLY, item, "", "", n, "COBBLESTONE", 1, 24));
        db.resolve(db.prepare("builder", item, n), true);
        db.contribute(id, "builder", Spec.Kind.SUPPLY, n);
        return site;
    }

    @Test void migratesV4ToV8PreservingDataAndRejectsV9() throws Exception {
        assertEquals(8, userVersion());
        long orderId = db.transaction(() -> {
            db.registerVillageTrade(POOL, VillageTrade.TAIGA);
            db.seed(POOL, "COBBLESTONE", 24);
            db.seed(POOL, "SPRUCE_LOG", 4);
            db.startBatch(POOL, OrderRotation.CARPENTRY, 300);
            db.consume(POOL, Map.of("COBBLESTONE", 4));
            return db.publish(POOL, new Spec("Деревина", Spec.Kind.SUPPLY, "OAK_LOG", "", "", 8, "COBBLESTONE", 8, 24));
        });
        db.close();
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("orders.db"));
             var stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE transcription_jobs");
            stmt.execute("DROP TABLE economy_journal");
            stmt.execute("PRAGMA user_version=4");
        }
        reopen(1);
        assertEquals(8, userVersion());
        assertEquals(12, db.quantity(FUND, "COBBLESTONE"));
        assertNotNull(db.pendingBatch(POOL));
        assertEquals(List.of(new OrderStore.Balance("COBBLESTONE", 4)), db.consumed(POOL));
        assertEquals(orderId, db.order(orderId).id());
        assertEquals(0, db.reconcileClosedOrders());

        db.close();
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("orders.db"));
             var stmt = conn.createStatement()) {
            stmt.execute("PRAGMA user_version=9");
        }
        db = null;
        assertThrows(SQLException.class, () -> new OrderStore(dir.resolve("orders.db"), Clock.fixed(START, ZoneOffset.UTC)));
    }

    @Test void sinkAndProjectConsumeAreIdempotentAndRollBackOnFailure() throws Exception {
        db.transaction(() -> {
            db.registerSettlement(POOL);
            db.seed(POOL, "COBBLESTONE", 30);
            db.seed(POOL, "EMERALD", 10);
            db.resolve(db.prepare("p1", "EMERALD", 7), true);
            return null;
        });
        var granary = db.transaction(() -> projectWith("COBBLESTONE", 30));
        String reserve = OrderStore.reserve(granary.id());

        assertTrue(db.transaction(() -> db.recordSink("sink-p1-1", POOL, "p1", "EMERALD", 3, "guild_fee")));
        assertFalse(db.transaction(() -> db.recordSink("sink-p1-1", POOL, "p1", "EMERALD", 3, "guild_fee")));
        assertEquals(4, db.quantity("p1", "EMERALD"));

        assertTrue(db.transaction(() -> db.recordSink("sink-fund-1", POOL, "", "EMERALD", 4, "town_upkeep")));
        assertFalse(db.transaction(() -> db.recordSink("sink-fund-1", POOL, "", "EMERALD", 4, "town_upkeep")));
        assertEquals(6, db.quantity(FUND, "EMERALD"));

        assertTrue(db.transaction(() -> db.recordProjectConsume("proj-granary-1", granary, "COBBLESTONE", 20, "granary_stage_1")));
        assertFalse(db.transaction(() -> db.recordProjectConsume("proj-granary-1", granary, "COBBLESTONE", 20, "granary_stage_1")));
        assertEquals(10, db.quantity(reserve, "COBBLESTONE"));

        // Rollback after debit + journal insert leaves both untouched.
        assertThrows(SQLException.class, () -> db.transaction(() -> {
            assertTrue(db.recordSink("sink-rollback", POOL, "p1", "EMERALD", 2, "fail_test"));
            throw new SQLException("boom");
        }));
        assertEquals(4, db.quantity("p1", "EMERALD"));
        assertTrue(db.journalEntries(POOL, OrderStore.JournalKind.SINK).stream()
            .noneMatch(e -> "sink-rollback".equals(e.idempotencyKey())));

        // Insufficient funds fail without journal entry.
        assertThrows(IllegalArgumentException.class, () -> db.transaction(() ->
            db.recordProjectConsume("proj-too-much", granary, "COBBLESTONE", 15, "granary_stage_2")));
        assertEquals(10, db.quantity(reserve, "COBBLESTONE"));
        assertEquals(1, db.journalEntries(POOL, OrderStore.JournalKind.PROJECT_CONSUME).size());
        assertEquals(2, db.journalEntries(POOL, OrderStore.JournalKind.SINK).size());
        assertEquals(7, db.journalAbsTotal(POOL, OrderStore.JournalKind.SINK));
        assertEquals(20, db.journalAbsTotal(POOL, OrderStore.JournalKind.PROJECT_CONSUME));
    }

    @Test void transcriptionLifecycleIsIdempotentAcrossRestartsAndPoolAdoption() throws Exception {
        db.transaction(() -> {
            db.resolve(db.prepare("a", "PAPER", 10), true);
            db.resolve(db.prepare("a", "LAPIS_LAZULI", 10), true);
            db.resolve(db.prepare("a", "EMERALD", 10), true);
            return null;
        });

        assertThrows(IllegalArgumentException.class, () -> db.transaction(() ->
            db.startTranscription("bad-key", POOL, "a", "Invalid Key!", 1, Map.of("PAPER", 1), "EMERALD", 1, 60)));

        assertThrows(SQLException.class, () -> db.transaction(() -> {
            db.startTranscription("tr-rollback", POOL, "a", "minecraft:mending", 1, Map.of("PAPER", 2), "EMERALD", 3, 120);
            throw new SQLException("rollback");
        }));
        assertEquals(10, db.quantity("a", "PAPER"));
        assertEquals(10, db.quantity("a", "EMERALD"));
        assertTrue(db.transcriptionJobs(POOL).isEmpty());

        var costs = Map.of("PAPER", 3, "LAPIS_LAZULI", 2);
        var job = db.transaction(() ->
            db.startTranscription("req-1", POOL, "a", "nova_structures:illager_bane", 2, costs, "EMERALD", 4, 300));
        var dup = db.transaction(() ->
            db.startTranscription("req-1", POOL, "a", "nova_structures:illager_bane", 2, costs, "EMERALD", 4, 300));
        assertEquals(job.id(), dup.id());
        assertEquals(7, db.quantity("a", "PAPER"));
        assertEquals(8, db.quantity("a", "LAPIS_LAZULI"));
        assertEquals(6, db.quantity("a", "EMERALD"));
        assertEquals("nova_structures:illager_bane", job.enchantmentKey());
        assertEquals(2, job.level());
        assertEquals(1, db.pendingTranscriptions("a").size());
        assertTrue(db.readyTranscriptions("a").isEmpty());

        // Pool adoption migrates both transcription_jobs and economy_journal.
        db.transaction(() -> { db.adoptPool(POOL, "v-taiga-new"); return null; });
        assertTrue(db.transcriptionJobs(POOL).isEmpty());
        assertEquals(1, db.transcriptionJobs("v-taiga-new").size());
        assertEquals(5, db.journalAbsTotal("v-taiga-new", OrderStore.JournalKind.TRANSCRIPTION_COST));
        assertEquals(4, db.journalAbsTotal("v-taiga-new", OrderStore.JournalKind.SINK));

        reopen(299);
        assertTrue(db.transaction(db::finishTranscriptions).isEmpty());
        assertNull(db.transaction(() -> db.claimTranscription(job.id(), "a")));

        reopen(300);
        var finished = db.transaction(db::finishTranscriptions);
        assertEquals(1, finished.size());
        assertEquals(job.id(), finished.getFirst().id());
        assertTrue(db.transaction(db::finishTranscriptions).isEmpty());
        assertEquals(1, db.readyTranscriptions("a").size());
        assertNull(db.transaction(() -> db.claimTranscription(job.id(), "other")));

        var claimed = db.transaction(() -> db.claimTranscription(job.id(), "a"));
        assertNotNull(claimed);
        assertTrue(claimed.claimedAt() >= claimed.completedAt());
        assertNull(db.transaction(() -> db.claimTranscription(job.id(), "a")));
        assertTrue(db.readyTranscriptions("a").isEmpty());
    }

    @Test void unifiedJournalBalancesConservationAndClosedOrderReconciliation() throws Exception {
        var initial = Map.of(
            "SPRUCE_LOG", 8L,
            "COBBLESTONE", 64L,
            "OAK_LOG", 20L,
            "PAPER", 6L,
            "LAPIS_LAZULI", 4L,
            "EMERALD", 10L,
            "SPRUCE_PLANKS", 4L
        );
        db.transaction(() -> {
            db.registerVillageTrade(POOL, VillageTrade.TAIGA);
            db.seed(POOL, "SPRUCE_LOG", 8);
            db.seed(POOL, "COBBLESTONE", 44);
            db.resolve(db.prepare("p1", "COBBLESTONE", 20), true);
            db.resolve(db.prepare("p1", "OAK_LOG", 20), true);
            db.resolve(db.prepare("p1", "PAPER", 6), true);
            db.resolve(db.prepare("p1", "LAPIS_LAZULI", 4), true);
            db.resolve(db.prepare("p1", "EMERALD", 10), true);
            return null;
        });

        // 1. Workshop batch (4 logs -> 16 planks after 300s).
        db.transaction(() -> { db.startBatch(POOL, OrderRotation.CARPENTRY, 300); return null; });
        reopen(300);
        db.transaction(() -> { db.finishBatches(); return null; });

        // 2. Daily upkeep consumption.
        db.transaction(() -> { db.consume(POOL, Map.of("COBBLESTONE", 6)); return null; });

        // 3. Project consumption (Omega).
        db.transaction(() -> db.recordProjectConsume("proj-1", projectWith("SPRUCE_PLANKS", 4), "SPRUCE_PLANKS", 4, "granary"));

        // 4. Transcription + emerald sink (Beta).
        var job = db.transaction(() -> db.startTranscription("tr-1", POOL, "p1", "minecraft:unbreaking", 3,
            Map.of("PAPER", 2, "LAPIS_LAZULI", 1), "EMERALD", 3, 120));
        reopen(420);
        db.transaction(() -> { db.finishTranscriptions(); return null; });
        assertNotNull(db.transaction(() -> db.claimTranscription(job.id(), "p1")));

        // 5. Orders: one COMPLETED, one CANCELLED (partial), one EXPIRED (untouched).
        long completedId = db.transaction(() -> {
            long id = db.publish(POOL, new Spec("Дуб", Spec.Kind.SUPPLY, "OAK_LOG", "", "", 4, "COBBLESTONE", 8, 12));
            db.contribute(id, "p1", Spec.Kind.SUPPLY, 4);
            return id;
        });
        long cancelledId = db.transaction(() -> {
            long id = db.publish(POOL, new Spec("Бруківка", Spec.Kind.SUPPLY, "COBBLESTONE", "", "", 8, "COBBLESTONE", 4, 12));
            db.contribute(id, "p1", Spec.Kind.SUPPLY, 2);
            db.cancel(id);
            return id;
        });
        long expiredId = db.transaction(() ->
            db.publish(POOL, new Spec("Ще дуб", Spec.Kind.SUPPLY, "OAK_LOG", "", "", 8, "COBBLESTONE", 8, 1)));
        reopen(420 + 7200);
        db.transaction(() -> { db.expire(); return null; });

        assertEquals("COMPLETED", db.order(completedId).state());
        assertEquals("CANCELLED", db.order(cancelledId).state());
        assertEquals("EXPIRED", db.order(expiredId).state());
        assertEquals(0, db.reconcileClosedOrders());

        var summary = db.journalSummary(POOL);
        assertEquals(3, summary.sinkItems());
        assertEquals(6, summary.consumedItems());
        assertEquals(4, summary.workshopDebits());
        assertEquals(16, summary.workshopCredits());
        assertEquals(3, summary.transcriptionCosts());
        assertEquals(4, summary.projectConsumed());
        assertEquals(0, summary.activeTranscriptions());
        assertEquals(0, summary.readyTranscriptions());
        assertEquals(1, summary.claimedTranscriptions());
        assertEquals(0, summary.closedOrderDiscrepancies());

        // Conservation: sum(balance) + sum(open_escrow) - sum(journal.delta) == initial for every item.
        var balances = totalBalances();
        var escrow = openEscrow();
        var journalDelta = new HashMap<String, Long>();
        for (var e : db.journalEntries(POOL, null)) {
            journalDelta.merge(e.item(), e.delta(), Long::sum);
        }
        var allItems = new java.util.HashSet<String>();
        allItems.addAll(initial.keySet());
        allItems.addAll(balances.keySet());
        allItems.addAll(escrow.keySet());
        allItems.addAll(journalDelta.keySet());
        for (var item : allItems) {
            long expected = initial.getOrDefault(item, 0L);
            long actual = balances.getOrDefault(item, 0L)
                + escrow.getOrDefault(item, 0L)
                - journalDelta.getOrDefault(item, 0L);
            assertEquals(expected, actual, "conservation mismatch for " + item);
        }
    }
}
