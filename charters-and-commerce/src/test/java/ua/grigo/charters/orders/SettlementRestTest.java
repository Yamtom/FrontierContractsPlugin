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

/** A settlement nobody deals with is looked at rarely, and nobody can tell from the board. */
class SettlementRestTest {
    private static final long DAY=86400, AWAKE=900, CHECK=600;
    private static final String NEAR="v-near", FAR="v-far";
    private static final List<OrderRotation.Candidate> CATALOG=List.of(
        new OrderRotation.Candidate("logs",new Spec("Колоди",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",44,48),128),
        new OrderRotation.Candidate("wheat",new Spec("Пшениця",Spec.Kind.SUPPLY,"WHEAT","","",24,"OAK_LOG",15,48),64),
        new OrderRotation.Candidate("stone",new Spec("Бруківка",Spec.Kind.SUPPLY,"COBBLESTONE","","",32,"WHEAT",16,48),128));
    private static final VillageLife RAIDS=new VillageLife(0,List.of(),0,List.of(),
        new VillageLife.Mood("Після нальоту","",Map.of("COBBLESTONE",200)),DAY,0,100,100);

    private static final class Time extends Clock {
        long now=Instant.parse("2026-12-30T12:00:00Z").getEpochSecond();
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return Instant.ofEpochSecond(now); }
    }

    @TempDir Path dir;
    private final Time time=new Time();
    private OrderStore db;
    private OrderEngine engine;

    @BeforeEach void open() throws Exception {
        db=new OrderStore(dir.resolve("orders.db"),time);
        engine=engine(new OrderEngine.Pace(AWAKE,CHECK));
    }
    @AfterEach void close() throws Exception { db.close(); }

    private static OrderEngine engine(OrderEngine.Pace pace) {
        var plan=new OrderRotation("system",2,CATALOG,new OrderRotation.Income(0,Map.of()),0,300,new OrderRotation.Upkeep(DAY,25,50),
            OrderRotation.CARPENTRY,OrderRotation.plankTradeFor(OrderRotation.CARPENTRY,16),RAIDS);
        return new OrderEngine(plan,OrderEngine.Tuning.NONE,Project.NONE,OrderStore.StorageCap.UNLIMITED,pace);
    }
    private void village(String pool,VillageTrade trade,Map<String,Integer> stock) throws Exception {
        db.transaction(()->{
            if (trade==null) db.registerSettlement(pool); else db.registerVillageTrade(pool,trade);
            for (var entry:stock.entrySet()) db.seed(pool,entry.getKey(),entry.getValue());
            return null;
        });
    }
    /** The background pass, as the module runs it. Returns how many pools it looked at. */
    private int pass() throws Exception { return db.transaction(()->{db.expire();return engine.tick(db);}); }
    private int passAfter(long seconds) throws Exception {
        time.now+=seconds;
        return pass();
    }
    private void wake(String pool) throws Exception { db.transaction(()->{engine.wake(db,pool);return null;}); }
    /** Everybody falls asleep: the shared fund and every settlement. */
    private void fallAsleep() throws Exception {
        pass();
        passAfter(AWAKE);
        assertEquals(0,passAfter(5),"everyone rests");
    }
    private OrderStore.Order card(String pool,String item) throws Exception {
        return db.board(0,pool).stream().filter(o->o.spec().itemKey().equals(item)).findFirst().orElseThrow();
    }

    @Test void onlyTheSettlementSomebodyDealsWithIsLookedAtEveryTime() throws Exception {
        village(NEAR,VillageTrade.DESERT,Map.of("COBBLESTONE",96));
        village(FAR,VillageTrade.DESERT,Map.of("COBBLESTONE",96));
        assertEquals(3,pass(),"a new server looks at everyone, the shared fund too");
        assertTrue(engine.resting().isEmpty());
        fallAsleep();
        assertEquals(java.util.Set.of("system",NEAR,FAR),engine.resting());

        wake(NEAR);
        for (int i=0;i<20;i++) assertEquals(1,passAfter(5));
        assertEquals(java.util.Set.of("system",FAR),engine.resting());
        assertEquals(3,passAfter(CHECK),"once in a while everyone gets a look");
        assertEquals(1,passAfter(5));
    }

    @Test void dailyNeedsReachARestingSettlementWithinOneCheck() throws Exception {
        village(FAR,VillageTrade.DESERT,Map.of("COBBLESTONE",128,"OAK_LOG",128,"WHEAT",64,"CACTUS",32));
        fallAsleep();
        int looks=0;
        for (long end=time.now+DAY+CHECK;time.now<end;) looks+=passAfter(60);
        assertEquals(Map.of("CACTUS",8L,"COBBLESTONE",32L,"OAK_LOG",32L,"WHEAT",16L),
            db.consumed(FAR).stream().collect(java.util.stream.Collectors.toMap(OrderStore.Balance::item,OrderStore.Balance::quantity)));
        assertFalse(db.board(0,FAR).isEmpty(),"and the settlement asks for what it used up");
        assertTrue(looks<2*(DAY/CHECK+1)+AWAKE/60+CHECK/60+2,"looked "+looks+" times instead of "+2*(DAY/60));
    }

    @Test void theBoardOfARestingSettlementIsAsFreshAsEver() throws Exception {
        village(FAR,VillageTrade.DESERT,Map.of("COBBLESTONE",128,"OAK_LOG",128,"WHEAT",64,"CACTUS",32));
        pass();
        long started=db.lastUpkeep(FAR);
        time.now=started+DAY-CHECK/2;
        pass();
        time.now=started+DAY;
        pass();
        assertTrue(engine.resting().contains(FAR));
        assertTrue(db.board(0,FAR).isEmpty());
        wake(FAR);
        assertFalse(db.board(0,FAR).isEmpty(),"the needs of the day are there when the board opens");
        assertEquals(time.now,db.lastUpkeep(FAR));
        var before=db.board(0,FAR);
        wake(FAR);
        assertEquals(before,db.board(0,FAR));
    }

    /** The list of all orders is read at once, but one glance must not keep every settlement awake. */
    @Test void theListOfAllOrdersIsFreshAndEveryoneRestsOn() throws Exception {
        for (var pool:List.of(NEAR,FAR)) village(pool,VillageTrade.DESERT,Map.of("COBBLESTONE",128,"OAK_LOG",128,"WHEAT",64,"CACTUS",32));
        pass();
        time.now+=DAY-CHECK/2;
        pass();
        time.now+=CHECK/2;
        assertEquals(0,pass());
        assertTrue(db.board(0,null).isEmpty());
        assertTrue(engine.rests(FAR) && engine.rests(NEAR));
        db.transaction(()->{engine.catchUp(db);return null;});
        assertFalse(db.board(0,FAR).isEmpty());
        assertEquals(db.board(0,FAR).size()+db.board(0,NEAR).size(),db.board(0,null).size());
        // New cards keep a settlement awake; without them it would rest from the next pass on.
        passAfter(AWAKE);
        assertEquals(0,passAfter(5));
        db.transaction(()->{engine.catchUp(db);return null;});
        assertEquals(0,passAfter(5));
    }

    @Test void delaysOfARestingSettlementDoNotAddUp() throws Exception {
        village(FAR,null,Map.of("COBBLESTONE",100000));
        pass();
        long first=db.lastUpkeep(FAR);
        for (int day=1;day<=10;day++) {
            while (time.now<first+day*DAY+CHECK) passAfter(60);
            assertEquals(first+day*DAY,db.lastUpkeep(FAR),"day "+day);
        }
        assertEquals(10*32,100000-db.quantity(OrderStore.fund(FAR),"COBBLESTONE")-db.reservedRewards(FAR,"COBBLESTONE",false));
        time.now=first+10*DAY+DAY*19/10;
        pass();
        assertEquals(time.now,db.lastUpkeep(FAR),"after a long stop two periods do not end in a row");
    }

    @Test void giftsContributionsAndExpiryWakeTheSettlement() throws Exception {
        village(FAR,null,Map.of("COBBLESTONE",44));
        db.transaction(()->{db.resolve(db.prepare("a","WHEAT",24),true);db.resolve(db.prepare("a","OAK_LOG",64),true);return null;});
        pass();
        assertEquals(1,db.board(0,FAR).size(),"the fund can pay for one card");
        fallAsleep();
        db.transaction(()->{db.fund("a",FAR,"OAK_LOG",15);return null;});
        assertEquals(1,passAfter(5));
        assertEquals(2,db.board(0,FAR).size(),"the gift pays for another card at once");

        time.now+=AWAKE;
        pass();
        assertEquals(0,passAfter(5));
        var logs=card(FAR,"OAK_LOG");
        db.transaction(()->db.contribute(logs.id(),"a",Spec.Kind.SUPPLY,16));
        assertEquals(1,passAfter(5));

        var wheat=card(FAR,"WHEAT");
        time.now=wheat.end()-CHECK/2;
        pass();
        passAfter(5);
        assertTrue(engine.resting().contains(FAR));
        time.now=wheat.end();
        pass();
        assertEquals("EXPIRED",db.order(wheat.id()).state());
        assertFalse(engine.resting().contains(FAR),"the returned payment is spent in the same pass");
        assertTrue(db.board(0,FAR).stream().anyMatch(o->o.id()>wheat.id()));
    }

    @Test void whatIsTakenFromTheFundWakesTheSettlement() throws Exception {
        village(FAR,VillageTrade.DESERT,Map.of("COBBLESTONE",128,"OAK_LOG",128,"WHEAT",64,"CACTUS",32));
        fallAsleep();
        db.transaction(()->db.publish(FAR,new Spec("Сходи",Spec.Kind.CRAFT,"OAK_STAIRS","","",8,"OAK_LOG",64,24)));
        assertEquals(1,passAfter(5));
        assertEquals("OAK_LOG",db.board(0,FAR).stream().filter(o->o.spec().kind()==Spec.Kind.SUPPLY).findFirst().orElseThrow().spec().itemKey());
    }

    @Test void aFinishedBatchPaysInTheSamePass() throws Exception {
        engine=engine(new OrderEngine.Pace(60,CHECK));
        village(FAR,VillageTrade.TAIGA,Map.of("SPRUCE_LOG",4));
        pass();
        var batch=db.pendingBatch(FAR);
        assertNotNull(batch);
        time.now=batch.readyAt()-10;
        pass();
        passAfter(5);
        assertTrue(engine.resting().contains(FAR));
        time.now=batch.readyAt();
        pass();
        assertNull(db.pendingBatch(FAR));
        assertEquals("SPRUCE_PLANKS",card(FAR,"COBBLESTONE").spec().reward());
    }

    @Test void aRaidWakesTheVillageAndARestartLooksAtEveryone() throws Exception {
        village(FAR,VillageTrade.DESERT,Map.of("COBBLESTONE",128,"OAK_LOG",128,"WHEAT",64,"CACTUS",32));
        fallAsleep();
        db.transaction(()->{engine.afterRaid(db,FAR);return null;});
        assertEquals(1,passAfter(5));
        assertEquals("COBBLESTONE",db.board(0,FAR).getFirst().spec().itemKey());

        passAfter(AWAKE);
        assertEquals(0,passAfter(5));
        db.close();
        open();
        assertEquals(2,pass());
    }

    @Test void aClockSetBackDoesNotLeaveAnyoneAsleep() throws Exception {
        village(FAR,VillageTrade.DESERT,Map.of("COBBLESTONE",96));
        time.now+=30*DAY;
        fallAsleep();
        time.now-=30*DAY;
        assertEquals(2,pass());
    }

    @Test void aStrangersPoolIsNotRemembered() throws Exception {
        pass();
        assertTrue(db.takePoolsChanged());
        assertFalse(db.takePoolsChanged());
        wake("nowhere");
        assertFalse(db.takePoolsChanged());
        assertFalse(db.stirredWithin("nowhere",AWAKE));
        db.transaction(()->{db.registerSettlement(FAR);return null;});
        assertTrue(db.takePoolsChanged(),"a new settlement joins the command hints");
    }

    @Test void withoutRestEverySettlementIsLookedAtEveryTime() throws Exception {
        engine=engine(OrderEngine.Pace.ALWAYS);
        village(FAR,VillageTrade.DESERT,Map.of("COBBLESTONE",96));
        for (int i=0;i<3;i++) assertEquals(2,passAfter(10*AWAKE));
        assertTrue(engine.resting().isEmpty());
    }
}
