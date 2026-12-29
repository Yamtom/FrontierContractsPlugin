package ua.grigo.charters.orders;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class EconomyJournalTest {
    private static final String POOL="v-taiga";
    private static final UUID ACTOR=UUID.randomUUID();
    private static final Instant START=Instant.parse("2026-12-22T12:00:00Z");
    @TempDir Path dir;

    private Path database() { return dir.resolve("orders.db"); }

    private OrderStore open(long elapsed) throws SQLException {
        return new OrderStore(database(),Clock.fixed(START.plusSeconds(elapsed),ZoneOffset.UTC));
    }

    private static void deposit(OrderStore store,String item,int count) throws SQLException {
        store.resolve(store.prepare(ACTOR.toString(),item,count),true);
    }

    private long count(String filter) throws SQLException {
        try (var db=DriverManager.getConnection("jdbc:sqlite:"+database()); var sql=db.createStatement();
             var rows=sql.executeQuery("SELECT count(*) FROM economy_journal WHERE "+filter)) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    private static OrderStore.ScriptCopy copy(OrderStore store,UUID id,String pool,int fee) throws SQLException {
        return store.startScriptCopy(id,pool,ACTOR,"datapack:mending",1,30,Map.of("PAPER",2),fee);
    }

    @Test void copyKeepsItsMetadataAndReceiptsAcrossRetriesPoolMigrationAndRestart() throws Exception {
        UUID id=UUID.randomUUID();
        try (var store=open(0)) {
            store.transaction(()->{
                store.registerSettlement(POOL);
                deposit(store,"PAPER",4);
                deposit(store,"EMERALD",3);
                var started=copy(store,id,POOL,2);
                assertEquals(started,copy(store,id,POOL,2));
                assertEquals(START.plusSeconds(30).getEpochSecond(),started.readyAt());
                return null;
            });
            assertEquals(2,store.quantity(ACTOR.toString(),"PAPER"));
            assertEquals(1,store.quantity(ACTOR.toString(),"EMERALD"));
            assertThrows(IllegalArgumentException.class,()->store.transaction(()->copy(store,id,POOL,1)));
        }
        try (var store=open(29)) {
            store.transaction(()->{
                store.adoptPool(POOL,"v-new");
                store.finishScriptCopies();
                return null;
            });
            assertTrue(store.readyScriptCopies(ACTOR).isEmpty());
        }
        try (var store=open(30)) {
            assertThrows(SQLException.class,()->store.transaction(()->{
                store.finishScriptCopies();
                throw new SQLException("Rollback after producing");
            }));
            assertTrue(store.readyScriptCopies(ACTOR).isEmpty());
            store.transaction(()->{store.finishScriptCopies();return null;});
        }
        try (var store=open(31)) {
            store.transaction(()->{store.finishScriptCopies();return null;});
            var copy=assertDoesNotThrow(()->store.readyScriptCopies(ACTOR).getFirst());
            assertEquals(copy,store.transaction(()->copy(store,id,"v-new",2)));
            assertEquals("datapack:mending",copy.enchantment());
            assertEquals(1,copy.level());
            assertEquals(START.plusSeconds(30).getEpochSecond(),copy.completedAt());
            assertEquals(1,store.readyScriptCopies(ACTOR).size());
            assertTrue(store.readyScriptCopies(UUID.randomUUID()).isEmpty());
            assertEquals(0,store.quantity(ACTOR.toString(),"ENCHANTED_BOOK"));
            assertEquals(0,store.quantity(OrderStore.fund("v-new"),"EMERALD"));
        }
        assertEquals(3,count("source='SCRIPTORIUM' AND pool='v-new'"));
        assertEquals(1,count("source='SCRIPTORIUM' AND kind='PRODUCE'"));
    }

    @Test void insufficientCopyFeeRollsBackMaterialsAndAllowsTheSameRequestLater() throws Exception {
        UUID id=UUID.randomUUID();
        try (var store=open(0)) {
            store.transaction(()->{store.registerSettlement(POOL);deposit(store,"PAPER",2);return null;});
            assertThrows(IllegalArgumentException.class,()->store.transaction(()->copy(store,id,POOL,1)));
            assertEquals(2,store.quantity(ACTOR.toString(),"PAPER"));
            assertEquals(0,count("source='SCRIPTORIUM'"));
            store.transaction(()->{deposit(store,"EMERALD",1);return copy(store,id,POOL,1);});
            assertEquals(0,store.quantity(ACTOR.toString(),"PAPER"));
        }
    }

    @Test void serviceFeeCanBeRetriedAfterRollbackAndDebitsOnceAfterCommit() throws Exception {
        UUID id=UUID.randomUUID();
        try (var store=open(0)) {
            store.transaction(()->{deposit(store,"EMERALD",7);return null;});
            assertThrows(SQLException.class,()->store.transaction(()->{
                assertTrue(store.sinkServiceFee(id,POOL,ACTOR,4));
                throw new SQLException("Rollback service");
            }));
            assertEquals(7,store.quantity(ACTOR.toString(),"EMERALD"));
            assertThrows(IllegalArgumentException.class,()->store.transaction(()->store.sinkServiceFee(id,POOL,ACTOR,8)));
            assertEquals(0,count("kind='SINK'"));
            assertTrue(store.transaction(()->store.sinkServiceFee(id,POOL,ACTOR,4)));
        }
        try (var store=open(60)) {
            assertFalse(store.transaction(()->store.sinkServiceFee(id,POOL,ACTOR,4)));
            assertThrows(IllegalArgumentException.class,()->store.transaction(()->store.sinkServiceFee(id,POOL,ACTOR,3)));
            assertEquals(3,store.quantity(ACTOR.toString(),"EMERALD"));
            assertEquals(0,store.quantity(OrderStore.fund(POOL),"EMERALD"));
        }
        assertEquals(1,count("source='SERVICE' AND kind='SINK' AND amount=4"));
    }

    @Test void migrateV4WithCompletedAndPendingWorkWithoutReplayingBalances() throws Exception {
        try (var store=open(0)) {
            store.transaction(()->{
                store.registerSettlement(POOL);
                store.seed(POOL,"SPRUCE_LOG",8);
                store.seed(POOL,"WHEAT",20);
                store.startBatch(POOL,OrderRotation.CARPENTRY,10);
                store.consume(POOL,Map.of("WHEAT",5));
                return null;
            });
        }
        try (var store=open(10)) {
            store.transaction(()->{
                store.finishBatches();
                store.startBatch(POOL,OrderRotation.CARPENTRY,10);
                return null;
            });
        }
        try (var legacy=DriverManager.getConnection("jdbc:sqlite:"+database()); var sql=legacy.createStatement()) {
            sql.execute("DROP TABLE script_copies");
            sql.execute("DROP TABLE economy_journal");
            sql.execute("PRAGMA user_version=4");
        }
        try (var store=open(15)) {
            assertEquals(16,store.quantity(OrderStore.fund(POOL),"SPRUCE_PLANKS"));
            assertEquals(0,store.quantity(OrderStore.fund(POOL),"SPRUCE_LOG"));
            assertEquals(15,store.quantity(OrderStore.fund(POOL),"WHEAT"));
            assertEquals(4,count("pool='v-taiga'"));
            assertEquals(1,count("kind='PRODUCE'"));
            assertEquals(4,store.recentEconomy(POOL).size());
            assertTrue(store.recentEconomy("v-other").isEmpty());
        }
        try (var store=open(20)) {
            store.transaction(()->{store.finishBatches();store.finishBatches();return null;});
            assertEquals(32,store.quantity(OrderStore.fund(POOL),"SPRUCE_PLANKS"));
            assertEquals(2,count("kind='PRODUCE'"));
            assertEquals(5,count("pool='v-taiga'"));
        }
    }
}
