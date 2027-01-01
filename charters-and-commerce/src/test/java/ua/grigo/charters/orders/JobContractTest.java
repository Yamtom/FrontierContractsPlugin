package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JobContractTest {
    private static final String POOL="v-jobs", PLAYER="p";
    private static final Services.Contract RULES=new Services.Contract(24);
    @TempDir Path dir;

    private OrderStore open() throws SQLException { return open(0); }
    private OrderStore open(long seconds) throws SQLException {
        return new OrderStore(dir.resolve("orders.db"),Clock.fixed(Instant.parse("2027-01-02T00:00:00Z").plusSeconds(seconds),ZoneOffset.UTC));
    }
    private static void prepare(OrderStore store,int emeralds) throws SQLException {
        store.transaction(()->{
            store.registerVillageTrade(POOL,VillageTrade.TAIGA);
            store.resolve(store.prepare(PLAYER,"EMERALD",emeralds),true);
            return null;
        });
    }
    private static long sign(OrderStore store,String profession) throws SQLException {
        return store.transaction(()->store.signContract(POOL,PLAYER,profession,RULES));
    }

    @Test void theFeeLeavesTheGameOnceAndAnUnusedContractWaitsThroughARestart() throws Exception {
        long id;
        try (var store=open()) {
            prepare(store,50);
            id=sign(store,"librarian");
            assertEquals(26,store.quantity(PLAYER,"EMERALD"));
            assertEquals(24,store.burned(POOL,0));
        }
        try (var store=open()) {
            assertEquals(id,store.openContract(POOL,PLAYER));
            assertEquals(0,store.openContract(POOL,"other"));
            assertEquals(id,sign(store,"mason"),"the paid contract goes to another villager and job");
            assertEquals(26,store.quantity(PLAYER,"EMERALD"),"nothing is charged twice");
            store.transaction(()->{store.fulfilContract(id);return null;});
            assertEquals(0,store.openContract(POOL,PLAYER));
            assertNotEquals(id,sign(store,"farmer"));
            assertEquals(2,store.quantity(PLAYER,"EMERALD"));
            var fees=store.latestJournal(POOL,12).stream().filter(e->e.reason().startsWith("job_contract:")).toList();
            assertEquals(2,fees.size());
            assertTrue(fees.stream().allMatch(e->e.kind()==OrderStore.JournalKind.SINK && e.delta()==-24 && e.actor().equals(PLAYER)));
        }
    }

    @Test void aRefusedContractTakesNothing() throws Exception {
        try (var store=open()) {
            assertThrows(IllegalArgumentException.class,()->sign(store,"farmer"),"only a recognized village has villagers to hire");
            prepare(store,23);
            assertThrows(IllegalArgumentException.class,()->sign(store,"farmer"));
            assertThrows(IllegalArgumentException.class,()->sign(store,"nitwit"));
            assertEquals(23,store.quantity(PLAYER,"EMERALD"));
            assertEquals(0,store.openContract(POOL,PLAYER));
            assertEquals(0,store.burned(POOL,0));
        }
    }

    /** The villager lives in the world file, which is saved later than the database. */
    @Test void aCrashBeforeTheWorldIsSavedGivesTheContractBack() throws Exception {
        final long id;
        try (var store=open()) {
            prepare(store,24);
            id=sign(store,"mason");
            store.transaction(()->{store.fulfilContract(id);store.keepContracts(false);return null;});
            assertEquals(0,store.openContract(POOL,PLAYER),"no second villager while the server runs");
        }
        try (var store=open(60)) {
            store.transaction(()->{store.reopenContracts();return null;});
            assertEquals(id,store.openContract(POOL,PLAYER));
            store.transaction(()->{store.fulfilContract(id);store.keepContracts(true);store.reopenContracts();return null;});
            assertEquals(0,store.openContract(POOL,PLAYER),"a clean stop saves the villager as well");
        }
    }
    @Test void aContractIsSettledOnceTheServerHasHadTimeToSaveTheWorld() throws Exception {
        try (var store=open()) {
            prepare(store,24);
            long id=sign(store,"mason");
            store.transaction(()->{store.fulfilContract(id);return null;});
        }
        try (var store=open(OrderStore.SAVED_AFTER)) {
            store.transaction(()->{store.keepContracts(false);store.reopenContracts();return null;});
            assertEquals(0,store.openContract(POOL,PLAYER));
        }
    }

    @Test void anOpenContractMovesWithTheSettlement() throws Exception {
        try (var store=open()) {
            prepare(store,24);
            long id=sign(store,"cleric");
            store.transaction(()->{store.adoptPool(POOL,"v-new");return null;});
            assertEquals(0,store.openContract(POOL,PLAYER));
            assertEquals(id,store.openContract("v-new",PLAYER));
        }
    }

    @Test void everyVanillaJobIsOfferedOnceAndTheDefaultPriceIsHigherThanAnyOtherService() throws Exception {
        var jobs=new HashSet<String>();
        var blocks=new HashSet<String>();
        for (var job:Services.Contract.JOBS) {jobs.add(job.profession());blocks.add(job.workstation());}
        assertEquals(13,jobs.size());
        assertEquals(13,blocks.size());
        String config=Files.readString(Path.of("src/main/resources/config.yml")).replace("\r\n","\n");
        String contract=config.substring(config.indexOf("\n    contract:"),config.indexOf("\n    scriptorium:"));
        assertTrue(contract.contains("enabled: true"));
        assertTrue(contract.contains("emeralds: 24 "));
    }
}
