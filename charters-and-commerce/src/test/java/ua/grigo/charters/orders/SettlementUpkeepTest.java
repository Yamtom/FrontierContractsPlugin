package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class SettlementUpkeepTest {
    private static final long DAY=86400;
    private static final String POOL="v-taiga", FUND=OrderStore.fund(POOL);
    private static final OrderRotation.Income NO_INCOME=new OrderRotation.Income(0,Map.of());
    private static final OrderRotation.Upkeep DAILY=new OrderRotation.Upkeep(DAY,25,50);
    private static final List<OrderRotation.Candidate> CATALOG=List.of(
        new OrderRotation.Candidate("logs",new Spec("Колоди",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",44,48),128),
        new OrderRotation.Candidate("wheat",new Spec("Пшениця",Spec.Kind.SUPPLY,"WHEAT","","",24,"OAK_LOG",15,48),64),
        new OrderRotation.Candidate("stone",new Spec("Бруківка",Spec.Kind.SUPPLY,"COBBLESTONE","","",32,"WHEAT",16,48),128));

    private static OrderRotation rotation(OrderRotation.Upkeep upkeep,long carpentry) {
        return new OrderRotation("system",2,CATALOG,NO_INCOME,0,carpentry,upkeep);
    }
    private static final class Time extends Clock {
        long now=Instant.parse("2026-12-28T12:00:00Z").getEpochSecond();
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return Instant.ofEpochSecond(now); }
    }

    @TempDir Path dir;
    private final Time time=new Time();
    private OrderStore db;

    @BeforeEach void open() throws Exception { reopen(); }
    @AfterEach void close() throws Exception { db.close(); }
    private void reopen() throws Exception {
        if (db!=null) db.close();
        db=new OrderStore(dir.resolve("orders.db"),time);
    }
    private void village(VillageTrade trade,Map<String,Integer> stock) throws Exception {
        db.transaction(()->{
            db.registerVillageTrade(POOL,trade);
            for (var entry:stock.entrySet()) db.seed(POOL,entry.getKey(),entry.getValue());
            return null;
        });
    }
    private void refresh(OrderRotation rotation) throws Exception {
        db.transaction(()->{db.expire();new OrderEngine(rotation).tick(db);return null;});
    }
    private void supply(OrderStore.Order card,String player,int count) throws Exception {
        db.transaction(()->{
            db.resolve(db.prepare(player,card.spec().itemKey(),count),true);
            db.contribute(card.id(),player,Spec.Kind.SUPPLY,count);
            return null;
        });
    }
    /** Free stock and what open cards have reserved. */
    private long owned(String item) throws Exception {
        return db.quantity(FUND,item)+db.reservedRewards(POOL,item,false);
    }
    /** One player hands in whatever the board asks until it has been empty for longer than a carpentry batch. */
    private void saturate(OrderRotation rotation) throws Exception {
        for (int step=0,empty=0; empty<12; step++) {
            assertTrue(step<2000,"the village never reached its goals");
            time.now+=30;
            refresh(rotation);
            var cards=db.board(0,POOL);
            empty=cards.isEmpty()?empty+1:0;
            for (var card:cards) supply(card,"a",card.spec().goal()-card.done());
        }
    }

    @Test void aVillageThatHasEverythingAsksAgainTheNextDay() throws Exception {
        village(VillageTrade.TAIGA,Map.of("COBBLESTONE",96));
        saturate(rotation(OrderRotation.Upkeep.NONE,300));
        time.now+=30*DAY;
        refresh(rotation(OrderRotation.Upkeep.NONE,300));
        assertTrue(db.board(0,POOL).isEmpty(),"without consumption the board stays empty for good");

        var living=rotation(DAILY,300);
        refresh(living);
        assertTrue(db.consumed(POOL).isEmpty(),"the first refresh only starts the clock");
        assertEquals(time.now+DAY,new OrderEngine(living).nextUse(db,POOL));
        time.now+=DAY;
        refresh(living);
        refresh(living);
        assertFalse(db.consumed(POOL).isEmpty());
        assertEquals(2,db.board(0,POOL).size());
    }

    @Test void eachPeriodTakesAQuarterOfTheGoalAndStopsAtHalf() throws Exception {
        village(VillageTrade.DESERT,Map.of("COBBLESTONE",128,"OAK_LOG",70,"WHEAT",64,"CACTUS",32,"DIAMOND",5));
        var rotation=rotation(DAILY,0);
        assertEquals(Map.of("CACTUS",8,"COBBLESTONE",32,"OAK_LOG",6,"WHEAT",16),new OrderEngine(rotation).needs(db,POOL));
        db.transaction(()->{
            assertFalse(db.upkeepDue(POOL,DAY));
            return null;
        });
        reopen();
        time.now+=DAY-1;
        db.transaction(()->{assertFalse(db.upkeepDue(POOL,DAY));return null;});
        time.now+=1+9*DAY;
        db.transaction(()->{
            assertTrue(db.upkeepDue(POOL,DAY));
            db.consume(POOL,new OrderEngine(rotation).needs(db,POOL));
            assertFalse(db.upkeepDue(POOL,DAY),"nine missed days count as one");
            return null;
        });
        assertEquals(List.of("CACTUS × 24","COBBLESTONE × 96","DIAMOND × 5","OAK_LOG × 64","WHEAT × 48"),db.balances(FUND));
        db.transaction(()->{
            for (int day=0;day<5;day++) db.consume(POOL,new OrderEngine(rotation).needs(db,POOL));
            return null;
        });
        assertEquals(List.of("CACTUS × 16","COBBLESTONE × 64","DIAMOND × 5","OAK_LOG × 64","WHEAT × 32"),db.balances(FUND));
        assertTrue(new OrderEngine(rotation).needs(db,POOL).isEmpty());
        assertEquals(0,new OrderEngine(rotation).nextUse(db,POOL));
    }

    @Test void playersPaymentIsReservedBeforeTheSettlementTakesItsShare() throws Exception {
        village(VillageTrade.PLAINS,Map.of("COBBLESTONE",100));
        var rotation=rotation(DAILY,0);
        db.transaction(()->{db.upkeepDue(POOL,DAY);return null;});
        time.now+=DAY;
        refresh(rotation);
        var card=db.board(0,POOL).getFirst();
        assertEquals("OAK_LOG",card.spec().target());
        assertEquals(44,db.reservedRewards(POOL,"COBBLESTONE",false));
        assertEquals(56,db.quantity(FUND,"COBBLESTONE"),"56 free stones are below half of 128");
        assertTrue(db.consumed(POOL).isEmpty());
        supply(card,"a",16);
        assertEquals(44,db.quantity("a","COBBLESTONE"));
    }

    @Test void consumptionIsNobodysContribution() throws Exception {
        village(VillageTrade.SNOWY,Map.of("COBBLESTONE",8));
        var rotation=rotation(DAILY,0);
        refresh(rotation);
        supply(db.board(0,POOL).getFirst(),"a",4);
        db.transaction(()->{db.seed(POOL,"SNOW_BLOCK",12);db.seed("v-other","SNOW_BLOCK",16);return null;});
        long earned=db.reputation(POOL,"a");
        assertEquals(4,earned);
        time.now+=DAY;
        db.transaction(()->{db.consume(POOL,new OrderEngine(rotation).needs(db,POOL));return null;});
        assertEquals(List.of(new OrderStore.Balance("SNOW_BLOCK",4)),db.consumed(POOL));
        assertEquals(earned,db.reputation(POOL,"a"));
        assertEquals(16,db.quantity("fund/v-other","SNOW_BLOCK"));
        assertTrue(db.consumed("v-other").isEmpty());
        time.now+=DAY;
        assertTrue(db.consumed(POOL).isEmpty(),"the menu shows the last day only");
    }

    @Test void theWorkshopKeepsItsLogsAndSpentBoardsStartTheNextBatch() throws Exception {
        village(VillageTrade.TAIGA,Map.of("SPRUCE_LOG",40,"SPRUCE_PLANKS",17,"COBBLESTONE",128,"OAK_LOG",128,"WHEAT",64));
        var workshop=rotation(DAILY,300);
        assertFalse(new OrderEngine(workshop).needs(db,POOL).containsKey("SPRUCE_LOG"));
        assertEquals(4,new OrderEngine(rotation(DAILY,0)).needs(db,POOL).get("SPRUCE_LOG"));
        refresh(workshop);
        assertNull(db.pendingBatch(POOL));
        time.now+=DAY;
        refresh(workshop);
        assertEquals(13,db.quantity(FUND,"SPRUCE_PLANKS"));
        refresh(workshop);
        assertNotNull(db.pendingBatch(POOL));
        assertEquals(36,db.quantity(FUND,"SPRUCE_LOG"));
    }

    @Test void aFailedRefreshTakesNothingAndKeepsThePeriodDue() throws Exception {
        village(VillageTrade.PLAINS,Map.of("COBBLESTONE",128,"OAK_LOG",128,"WHEAT",64,"CARROT",32));
        var rotation=rotation(DAILY,0);
        refresh(rotation);
        time.now+=DAY;
        var before=db.balances(FUND);
        assertThrows(SQLException.class,()->db.transaction(()->{
            new OrderEngine(rotation).tick(db);
            assertFalse(db.consumed(POOL).isEmpty());
            throw new SQLException("after consumption");
        }));
        assertEquals(before,db.balances(FUND));
        assertTrue(db.consumed(POOL).isEmpty());
        refresh(rotation);
        assertEquals(4,db.consumed(POOL).size());
    }

    @Test void movingToTheNewPoolKeepsTheRecordAndDoesNotConsumeTwice() throws Exception {
        village(VillageTrade.PLAINS,Map.of("COBBLESTONE",128,"OAK_LOG",128,"WHEAT",64,"CARROT",32));
        var rotation=rotation(DAILY,0);
        refresh(rotation);
        time.now+=DAY;
        refresh(rotation);
        var used=db.consumed(POOL);
        db.transaction(()->{db.adoptPool(POOL,"v-new");return null;});
        refresh(rotation);
        assertEquals(used,db.consumed("v-new"));
        assertTrue(db.consumed(POOL).isEmpty());
        assertEquals(0,db.lastUpkeep(POOL));
    }

    @Test void aWrongClockDoesNotStopConsumptionForGood() throws Exception {
        village(VillageTrade.PLAINS,Map.of("COBBLESTONE",128,"OAK_LOG",128,"WHEAT",64,"CARROT",32));
        var rotation=rotation(DAILY,0);
        refresh(rotation);
        time.now+=365*DAY;
        refresh(rotation);
        assertFalse(db.consumed(POOL).isEmpty());
        time.now-=364*DAY;
        assertTrue(db.consumed(POOL).isEmpty(),"next year's record is not yesterday's");
        var before=db.balances(FUND);
        db.transaction(()->{assertFalse(db.upkeepDue(POOL,DAY));return null;});
        assertEquals(before,db.balances(FUND));
        time.now+=DAY;
        db.transaction(()->{assertTrue(db.upkeepDue(POOL,DAY));return null;});
    }

    @Test void theForecastIsExactlyWhatTheSettlementUsesNext() throws Exception {
        var rotation=rotation(DAILY,300);
        village(VillageTrade.TAIGA,Map.of("COBBLESTONE",128,"OAK_LOG",125,"SPRUCE_PLANKS",17,"WHEAT",57,"DIRT",5));
        refresh(rotation);
        var forecast=new OrderEngine(rotation).needs(db,POOL);
        assertFalse(forecast.isEmpty());
        assertFalse(forecast.containsKey("DIRT"));
        assertEquals(time.now+DAY,new OrderEngine(rotation).nextUse(db,POOL));
        assertEquals(List.of(),db.consumed(POOL),"looking at the forecast uses nothing");
        time.now=new OrderEngine(rotation).nextUse(db,POOL)-1;
        refresh(rotation);
        assertEquals(forecast,new OrderEngine(rotation).needs(db,POOL));
        assertEquals(List.of(),db.consumed(POOL));
        time.now++;
        refresh(rotation);
        var used=new TreeMap<String,Integer>();
        for (var row:db.consumed(POOL)) used.put(row.item(),(int)row.quantity());
        assertEquals(forecast,used);
        assertEquals(time.now+DAY,new OrderEngine(rotation).nextUse(db,POOL));
    }

    @Test void aClockOnceSetAheadStopsNeitherTheIncomeNorTheWorkshop() throws Exception {
        var income=new OrderRotation.Income(DAY,Map.of("WHEAT",new OrderRotation.Stock(8,32)));
        var rotation=new OrderRotation("system",2,CATALOG,income,0,300,OrderRotation.Upkeep.NONE);
        time.now+=365*DAY;
        village(VillageTrade.TAIGA,Map.of("SPRUCE_LOG",4));
        refresh(rotation);
        assertNotNull(db.pendingBatch(POOL));
        time.now-=365*DAY;
        refresh(rotation);
        assertNull(db.pendingBatch(POOL));
        assertEquals(1,db.completedBatchCount(POOL));
        assertEquals(16,owned("SPRUCE_PLANKS"));
        assertEquals(0,owned("WHEAT"),"the wrong date only restarts the period");
        time.now+=DAY-1;
        refresh(rotation);
        assertEquals(0,owned("WHEAT"));
        time.now++;
        refresh(rotation);
        assertEquals(8,owned("WHEAT"));
        refresh(rotation);
        assertEquals(8,owned("WHEAT"));
        assertEquals(1,db.completedBatchCount(POOL));
    }

    @Test void incomeAboveASmallGoalDoesNotSilenceTheBoard() throws Exception {
        var small=List.of(new OrderRotation.Candidate("logs",CATALOG.get(0).spec(),24),
            new OrderRotation.Candidate("wheat",CATALOG.get(1).spec(),24),
            new OrderRotation.Candidate("stone",CATALOG.get(2).spec(),48));
        var income=new OrderRotation.Income(DAY,Map.of("COBBLESTONE",new OrderRotation.Stock(16,64),
            "OAK_LOG",new OrderRotation.Stock(6,32),"WHEAT",new OrderRotation.Stock(8,32),"BREAD",new OrderRotation.Stock(5,9)));
        for (var upkeep:List.of(OrderRotation.Upkeep.NONE,DAILY)) {
            String pool=upkeep==DAILY?"living":"idle";
            var rotation=new OrderRotation(pool,2,small,income,0,0,upkeep);
            db.transaction(()->{db.seed(pool,"COBBLESTONE",52);db.seed(pool,"OAK_LOG",24);db.seed(pool,"WHEAT",26);return null;});
            int asked=0;
            for (int day=0;day<12;day++) {
                time.now+=DAY;
                refresh(rotation);
                time.now+=5;
                refresh(rotation);
                for (var card:db.board(0,pool)) {
                    asked++;
                    supply(card,"a",card.spec().goal());
                }
            }
            assertEquals(9,db.quantity("fund/"+pool,"BREAD"),"an item without a goal keeps its own cap");
            assertEquals(upkeep==DAILY,asked>=10,pool+" asked "+asked+" times");
        }
    }

    /** Whatever players do, items leave only through recorded consumption and carpentry. */
    @Test void randomPlayAccountsForEveryItem() throws Exception {
        String[] items={"SPRUCE_LOG","COBBLESTONE","OAK_LOG","WHEAT","CACTUS"};
        long used=0;
        for (int seed=0;seed<6;seed++) {
            var random=new Random(seed);
            var file=dir.resolve("random"+seed+".db");
            var rotation=rotation(DAILY,300);
            var expected=new TreeMap<String,Long>();
            var store=new OrderStore(file,time);
            try {
                for (String pool:List.of("v-a","v-b")) {
                    var target=store;
                    target.transaction(()->{
                        target.registerVillageTrade(pool,pool.equals("v-a")?VillageTrade.TAIGA:VillageTrade.DESERT);
                        for (String item:items) {
                            int n=1+random.nextInt(140);
                            target.seed(pool,item,n);
                            expected.merge(item,(long)n,Long::sum);
                        }
                        return null;
                    });
                }
                for (int step=0;step<80;step++) {
                    var current=store;
                    time.now+=random.nextInt(4)==0?DAY:random.nextInt(400);
                    current.transaction(()->{current.expire();new OrderEngine(rotation).tick(current);return null;});
                    var cards=new ArrayList<OrderStore.Order>(current.board(0));
                    if (!cards.isEmpty()) {
                        var card=cards.get(random.nextInt(cards.size()));
                        String player="p"+random.nextInt(3);
                        int n=current.quoteHandIn(card.id(),player,1+random.nextInt(card.spec().goal())).quantity();
                        if (n>0) {
                            current.transaction(()->{
                                current.resolve(current.prepare(player,card.spec().itemKey(),n),true);
                                current.contribute(card.id(),player,Spec.Kind.SUPPLY,n);
                                return null;
                            });
                            expected.merge(card.spec().itemKey(),(long)n,Long::sum);
                        }
                    }
                    if (random.nextInt(10)==0) {
                        store.close();
                        store=new OrderStore(file,time);
                    }
                    assertEquals(expected,everything(file),"seed "+seed+", step "+step);
                }
            } finally { store.close(); }
            used+=count(file,"SELECT coalesce(sum(n),0) FROM consumption");
        }
        assertTrue(used>0);
    }
    private static long count(Path file,String sql) throws SQLException {
        try (var link=DriverManager.getConnection("jdbc:sqlite:"+file); var s=link.createStatement(); var row=s.executeQuery(sql)) {
            return row.next()?row.getLong(1):0;
        }
    }
    private static Map<String,Long> everything(Path file) throws SQLException {
        var result=new TreeMap<String,Long>();
        try (var link=DriverManager.getConnection("jdbc:sqlite:"+file); var s=link.createStatement(); var rows=s.executeQuery("""
                SELECT item,n FROM balance
                UNION ALL SELECT item,n FROM consumption
                UNION ALL SELECT reward,amount-coalesce((SELECT sum(n) FROM payouts WHERE order_id=orders.id),0)
                    FROM orders WHERE state='OPEN'
                UNION ALL SELECT input,consumed FROM workshop_batches
                UNION ALL SELECT output,-produced FROM workshop_batches WHERE completed_at IS NOT NULL
                """)) {
            while (rows.next()) result.merge(rows.getString(1),rows.getLong(2),Long::sum);
        }
        result.values().removeIf(n->n==0);
        return result;
    }
}
