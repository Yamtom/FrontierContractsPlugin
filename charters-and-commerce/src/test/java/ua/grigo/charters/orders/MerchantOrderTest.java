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
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MerchantOrderTest {
    private static final String POOL="v-merchant-test";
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

    private void give(String actor,String item,int n) throws SQLException {
        db.transaction(()->{db.resolve(db.prepare(actor,item,n),true);return null;});
    }

    @Test void configValidationAndDefaults() throws Exception {
        String text=Files.readString(Path.of("src/main/resources/config.yml")).replace("\r\n","\n");
        assertTrue(text.contains("\n  merchants:\n    deferred: true"));
        assertTrue(text.contains("\n    stock: 2"));
        assertTrue(text.contains("\n    window-hours: 24"));
        assertTrue(text.contains("\n    minutes: 30"));

        assertTrue(MerchantOrder.DEFAULT.deferred());
        assertEquals(2,MerchantOrder.DEFAULT.stock());
        assertEquals(24,MerchantOrder.DEFAULT.windowHours());
        assertEquals(30,MerchantOrder.DEFAULT.waitMinutes());

        var off=MerchantOrder.OFF;
        assertFalse(off.deferred());
        var offer=new MerchantOrder(MerchantOrder.offerKey(UUID.randomUUID(),0),Map.of("EMERALD",1),"BREAD",4);
        assertThrows(IllegalArgumentException.class,()->db.checkMerchantOrder(POOL,offer,off));
    }

    @Test void unifiedAvailableCalculationRespectsBothVillagerAndBoardLimits() {
        assertEquals(2,MerchantOrder.available(0,3,0,2));
        assertEquals(1,MerchantOrder.available(2,3,0,2));
        assertEquals(1,MerchantOrder.available(0,5,1,2));
        assertEquals(0,MerchantOrder.available(3,3,0,2));
        assertEquals(0,MerchantOrder.available(0,3,2,2));
        assertEquals(0,MerchantOrder.available(5,3,0,2));
        assertEquals(0,MerchantOrder.available(0,0,0,2));
        assertEquals(2,MerchantOrder.available(-1,3,-1,2));
    }

    @Test void boardUsedMapCountsOnlyActiveWindowAndExactVillager() throws Exception {
        UUID v1=UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID v2=UUID.fromString("00000000-0000-0000-0000-000000000002");
        var v1Offer0=new MerchantOrder(MerchantOrder.offerKey(v1,0),Map.of("EMERALD",1),"BREAD",4);
        var v1Offer1=new MerchantOrder(MerchantOrder.offerKey(v1,1),Map.of("EMERALD",2),"COOKED_BEEF",2);
        var v2Offer0=new MerchantOrder(MerchantOrder.offerKey(v2,0),Map.of("EMERALD",1),"BREAD",4);

        var rules=new MerchantOrder.Rules(true,3,3600L,600L);
        give("p1","EMERALD",20);
        give("p2","EMERALD",20);

        db.transaction(()->db.startMerchantOrder(POOL,"p1",v1Offer0,rules));
        time.now+=1000;
        db.transaction(()->db.startMerchantOrder(POOL,"p2",v1Offer0,rules));
        db.transaction(()->db.startMerchantOrder(POOL,"p1",v1Offer1,rules));
        db.transaction(()->db.startMerchantOrder(POOL,"p1",v2Offer0,rules));

        reopen();
        var used1=db.merchantBoardUsed(v1,rules.windowSeconds());
        assertEquals(Map.of(v1Offer0.offer(),2,v1Offer1.offer(),1),used1);
        assertEquals(Map.of(v2Offer0.offer(),1),db.merchantBoardUsed(v2,rules.windowSeconds()));

        // First order expires out of the 1h window; second order remains active.
        time.now+=2600;
        var afterExpiry=db.merchantBoardUsed(v1,rules.windowSeconds());
        assertEquals(Map.of(v1Offer0.offer(),1,v1Offer1.offer(),1),afterExpiry);
    }

    @Test void journalIntegrityForMerchantOrders() throws Exception {
        UUID v=UUID.randomUUID();
        var offer=new MerchantOrder(MerchantOrder.offerKey(v,0),Map.of("EMERALD",2,"WHEAT",3),"BREAD",4);
        var rules=new MerchantOrder.Rules(true,2,86400L,1800L);

        // Missing second ingredient rolls back completely: no service job, no journal row, no debit.
        give("buyer","EMERALD",2);
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->db.startMerchantOrder(POOL,"buyer",offer,rules)));
        assertEquals(2,db.quantity("buyer","EMERALD"));
        assertTrue(db.merchantBoardUsed(v,rules.windowSeconds()).isEmpty());
        assertTrue(db.latestJournal(POOL,20).isEmpty());

        // With full payment, both parts are recorded as SINK merchant_order and credited once on completion.
        give("buyer","WHEAT",3);
        long id=db.transaction(()->db.startMerchantOrder(POOL,"buyer",offer,rules));
        assertEquals(0,db.quantity("buyer","EMERALD"));
        assertEquals(0,db.quantity("buyer","WHEAT"));
        assertEquals(2,db.burned(POOL,0));

        var pending=db.pendingWork(POOL,"buyer");
        assertEquals(time.now+rules.waitSeconds(),pending.get(offer.offer()));

        reopen();
        time.now+=rules.waitSeconds();
        db.transaction(()->{db.finishServices();return null;});
        var claimed=db.transaction(()->db.claimFinishedWork("buyer"));
        assertEquals(1,claimed.size());
        assertEquals(id,claimed.getFirst().id());
        assertEquals("BREAD",claimed.getFirst().item());
        assertEquals(4,claimed.getFirst().n());
        assertEquals(4,db.quantity("buyer","BREAD"));
        assertTrue(db.transaction(()->db.claimFinishedWork("buyer")).isEmpty());

        var entries=db.latestJournal(POOL,20);
        long sinks=entries.stream().filter(j->j.kind()==OrderStore.JournalKind.SINK && "merchant_order".equals(j.reason())).count();
        long credits=entries.stream().filter(j->j.kind()==OrderStore.JournalKind.SERVICE_CREDIT && j.refId()==id).count();
        assertEquals(2,sinks);
        assertEquals(1,credits);
    }
}
