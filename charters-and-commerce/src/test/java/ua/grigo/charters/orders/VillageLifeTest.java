package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Seasons, raids and player behaviour on top of the ordinary rotation. */
class VillageLifeTest {
    private static final long HOUR=3600, DAY=24*HOUR;
    private static final Instant START=Instant.parse("2027-01-10T10:00:00Z");
    private static final Spec LOGS=new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",44,48,false,"template");
    @TempDir Path dir;
    private OrderStore db;

    @BeforeEach void open() throws Exception { at(0); }
    @AfterEach void close() throws Exception { db.close(); }
    private void at(long seconds) throws Exception {
        if (db!=null) db.close();
        db=new OrderStore(dir.resolve("orders.db"),Clock.fixed(START.plusSeconds(seconds),ZoneOffset.UTC));
    }
    private void change(OrderStore.Work<?> work) throws Exception { db.transaction(work); }
    private void seed(String pool,Object... stock) throws Exception {
        change(()->{
            db.registerSettlement(pool);
            for (int i=0;i<stock.length;i+=2) db.seed(pool,(String)stock[i],(Integer)stock[i+1]);
            return null;
        });
    }
    private void refill(OrderEngine engine) throws Exception { change(()->{engine.refill(db,"system");return null;}); }
    private OrderStore.Order only() throws Exception {
        var cards=db.board(0);
        assertEquals(1,cards.size());
        return cards.getFirst();
    }
    private void work(OrderStore.Order card,String actor,int n) throws Exception {
        change(()->{
            db.resolve(db.prepare(actor,card.spec().itemKey(),n),true);
            return null;
        });
        change(()->db.contribute(card.id(),actor,card.spec().kind(),n));
    }

    private static VillageLife life(VillageLife.Mood... seasons) {
        var raid=new VillageLife.Mood("Raid","walls",Map.of("COBBLESTONE",200));
        return new VillageLife(DAY,List.of(seasons),0,List.of(),raid,HOUR,75,150,80);
    }
    private static VillageLife.Mood season(String line,String item,int percent) {
        return new VillageLife.Mood(line,line,Map.of(item,percent));
    }
    private static OrderRotation plan(VillageLife life,OrderRotation.Upkeep upkeep,OrderRotation.Candidate... candidates) {
        return new OrderRotation("system",1,List.of(candidates),new OrderRotation.Income(0,Map.of()),0,0,upkeep,
            OrderRotation.CARPENTRY,OrderRotation.plankTradeFor(OrderRotation.CARPENTRY,16),life);
    }
    private static OrderEngine living(VillageLife life,OrderRotation.Candidate... candidates) {
        return new OrderEngine(plan(life,OrderRotation.Upkeep.NONE,candidates));
    }
    private static OrderRotation.Candidate want(String id,Spec spec,int stock) { return new OrderRotation.Candidate(id,spec,stock); }

    @Test void urgentNeedGrowsTheBatchWithoutImprovingTheRate() throws Exception {
        seed("system","COBBLESTONE",200);
        refill(living(life(),want("logs",LOGS,128)));
        var card=only();
        assertEquals(24,card.spec().goal());
        assertEquals(66,card.spec().amount());
        assertEquals(24,card.spec().hours());
        assertTrue(card.urgent());
        assertEquals("template",card.spec().reason(),"nothing special is going on, so the usual reason stays");
    }

    @Test void anUrgentBatchShrinksToWhatTheFundCanPay() throws Exception {
        seed("system","COBBLESTONE",30);
        refill(living(life(),want("logs",LOGS,128)));
        assertEquals(8,only().spec().goal());
        assertEquals(22,only().spec().amount());
    }

    @Test void aFillingStoreLowersThePriceAndASeasonRaisesItAgain() throws Exception {
        var logs=want("logs",LOGS,128);
        seed("system","COBBLESTONE",200,"OAK_LOG",96);
        refill(living(life(),logs));
        var calm=only();
        assertEquals(16,calm.spec().goal());
        assertEquals(37,calm.spec().amount(),"a quarter is missing: 86 percent of 44");
        assertFalse(calm.urgent());
        change(()->{db.cancel(calm.id());return null;});
        refill(living(life(season("frost","OAK_LOG",800)),logs));
        var cold=only();
        assertEquals(66,cold.spec().amount());
        assertEquals("frost",cold.spec().reason());
        assertTrue(cold.urgent());
    }

    @Test void aSeasonOfPlentyAsksForNothingWhileTheStoreLasts() throws Exception {
        var logs=want("logs",LOGS,128);
        seed("system","COBBLESTONE",200,"OAK_LOG",96);
        refill(living(life(season("plenty","OAK_LOG",50)),logs));
        assertTrue(db.board(0).isEmpty());
    }

    /** Regional cards follow a recipe or a fixed exchange, so neither moods nor tempo may change them. */
    @Test void moodsLeaveTheWorkshopAlone() throws Exception {
        String pool="v-taiga";
        change(()->{db.registerSettlement(pool);return db.registerVillageTrade(pool,VillageTrade.TAIGA);});
        seed(pool,"COBBLESTONE",12,"SPRUCE_LOG",1);
        var plan=new OrderRotation("system",1,List.of(want("logs",LOGS,128)),new OrderRotation.Income(0,Map.of()),0,300,
            OrderRotation.Upkeep.NONE,OrderRotation.CARPENTRY,OrderRotation.plankTradeFor(OrderRotation.CARPENTRY,16),
            life(season("frost","SPRUCE_LOG",500)));
        change(()->{new OrderEngine(plan,new OrderEngine.Tuning(4,50,50,200,DAY,0,1)).refill(db,pool);return null;});
        var card=db.board(0,pool).getFirst();
        assertEquals(3,card.spec().goal());
        assertEquals(9,card.spec().amount());
        assertEquals(48,card.spec().hours());
        assertFalse(card.urgent());
    }

    /** One rule for daily use: a hard season uses up more and keeps more. */
    @Test void dailyUseFollowsTheSeason() throws Exception {
        seed("system","OAK_LOG",200);
        var upkeep=new OrderRotation.Upkeep(DAY,25,50);
        var usual=new OrderEngine(plan(VillageLife.NONE,upkeep,want("logs",LOGS,128)));
        var winter=new OrderEngine(plan(life(season("frost","OAK_LOG",150)),upkeep,want("logs",LOGS,128)));
        assertEquals(Map.of("OAK_LOG",32),usual.needs(db,"system"));
        assertEquals(Map.of("OAK_LOG",48),winter.needs(db,"system"));
        assertEquals(Map.of("OAK_LOG",192),winter.goals(db,"system"));
        for (int day=0;day<4;day++) {
            at(day*DAY);
            change(()->{winter.tick(db);return null;});
        }
        assertEquals(96,db.quantity(OrderStore.fund("system"),"OAK_LOG"),"never below half of the winter demand");
        assertEquals(List.of(new OrderStore.Balance("OAK_LOG",8)),db.consumed("system"));
    }

    @Test void raidReplacesUntouchedCardsAndPassesWithTime() throws Exception {
        var logs=new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"WHEAT",16,48);
        var stone=new Spec("Stone",Spec.Kind.SUPPLY,"COBBLESTONE","","",16,"WHEAT",16,48);
        var plan=plan(life(),OrderRotation.Upkeep.NONE,want("logs",logs,64),want("stone",stone,64));
        var engine=new OrderEngine(plan,new OrderEngine.Tuning(4,20,60,160,DAY,0,1));
        seed("system","WHEAT",100,"COBBLESTONE",32);
        refill(engine);
        assertEquals("OAK_LOG",only().spec().target());
        change(()->{db.seed("system","OAK_LOG",32);engine.afterRaid(db,"system");return null;});
        assertEquals("COBBLESTONE",only().spec().target());
        assertEquals("walls",only().spec().reason());
        assertEquals(List.of("Raid"),engine.moods(db,"system").stream().map(VillageLife.Mood::name).toList());
        assertEquals(100,engine.observe(db,"system").candidates().stream()
            .filter(c->c.candidate().id().equals("logs")).findFirst().orElseThrow().tempoPercent(),
            "the village withdrew the card itself, nobody ignored it");
        at(HOUR);
        assertTrue(engine.moods(db,"system").isEmpty());
        at(-DAY);
        assertTrue(engine.moods(db,"system").isEmpty(),"a clock once set ahead leaves no endless raid");
    }

    @Test void aRaidLeavesStartedAndRegionalCards() throws Exception {
        String pool="v-plains";
        change(()->{db.registerSettlement(pool);return db.registerVillageTrade(pool,VillageTrade.PLAINS);});
        seed(pool,"WHEAT",40,"COBBLESTONE",200);
        var engine=new OrderEngine(new OrderRotation("system",2,List.of(want("logs",LOGS,128)),
            new OrderRotation.Income(0,Map.of()),0,0,OrderRotation.Upkeep.NONE,OrderRotation.CARPENTRY,
            OrderRotation.plankTradeFor(OrderRotation.CARPENTRY,16),life()));
        change(()->{engine.refill(db,pool);return null;});
        var before=db.board(0,pool);
        assertEquals(List.of("CARROT","OAK_LOG"),before.stream().map(o->o.spec().target()).sorted().toList());
        var logs=before.stream().filter(o->o.spec().target().equals("OAK_LOG")).findFirst().orElseThrow();
        work(logs,"A",4);
        change(()->{engine.afterRaid(db,pool);return null;});
        assertEquals(before.stream().map(OrderStore.Order::id).toList(),db.board(0,pool).stream().map(OrderStore.Order::id).toList());
    }

    private static OrderEngine adaptive(OrderRotation.Candidate... candidates) {
        return new OrderEngine(plan(VillageLife.NONE,OrderRotation.Upkeep.NONE,candidates),
            new OrderEngine.Tuning(4,20,60,160,DAY,2,3));
    }

    @Test void filledCardsGrowTheNextOneAndIgnoredOnesShrinkIt() throws Exception {
        var engine=adaptive(want("logs",new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",20,"COBBLESTONE",40,48),500));
        seed("system","COBBLESTONE",500);
        refill(engine);
        work(only(),"A",20);
        refill(engine);
        var bigger=only();
        assertEquals(24,bigger.spec().goal());
        assertEquals(48,bigger.spec().amount());
        change(()->{db.cancel(bigger.id());engine.refill(db,"system");return null;});
        assertEquals(20,only().spec().goal());
        change(()->{db.cancel(db.board(0).getFirst().id());engine.refill(db,"system");return null;});
        assertEquals(16,only().spec().goal());
    }

    /** Batches grow in whole lots of the rate, so a batch the fund cannot fully pay still leaves a smaller card. */
    @Test void aGrownBatchNeverLosesTheConfiguredRate() throws Exception {
        var engine=adaptive(want("logs",LOGS,500));
        seed("system","COBBLESTONE",44+30);
        refill(engine);
        work(only(),"A",16);
        refill(engine);
        assertEquals(8,only().spec().goal());
        assertEquals(22,only().spec().amount());
    }

    @Test void moreWorkersOpenMoreCards() throws Exception {
        var logs=new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",32,"WHEAT",32,48);
        var stone=new Spec("Stone",Spec.Kind.SUPPLY,"COBBLESTONE","","",32,"WHEAT",32,48);
        var engine=adaptive(want("logs",logs,64),want("stone",stone,64));
        seed("system","WHEAT",200);
        refill(engine);
        var card=only();
        for (var actor : List.of("A","B","C")) work(card,actor,4);
        refill(engine);
        assertEquals(3,db.read(()->engine.observe(db,"system")).workers());
        assertEquals(2,db.board(0).size());
        at(2*DAY);
        assertEquals(1,engine.observe(db,"system").slots(),"yesterday's crew has left");
    }

    /** Seasons are shared; events differ between settlements, and neither needs to be stored. */
    @Test void moodsFollowTheClockAndTheSettlement() {
        var a=season("a","WHEAT",150); var b=season("b","WHEAT",50);
        var life=new VillageLife(DAY,List.of(a,b),HOUR,List.of(a,b),null,0,75,150,80);
        assertEquals(a,life.season(0));
        assertEquals(b,life.season(DAY));
        assertEquals(a,life.season(2*DAY));
        assertEquals(life.event("v-one",5*HOUR),life.event("v-one",5*HOUR+HOUR-1));
        assertTrue(java.util.stream.LongStream.range(0,50).anyMatch(h->!life.event("v-one",h*HOUR).equals(life.event("v-two",h*HOUR))));
        assertEquals(Math.max(1,64*150/100*50/100),VillageLife.demand(List.of(a,b),"WHEAT",64));
        assertEquals(64,VillageLife.demand(List.of(a,b),"STONE",64));
    }

    @Test void version6GainsUrgentCardsAndRaids() throws Exception {
        seed("system","COBBLESTONE",200);
        refill(living(VillageLife.NONE,want("logs",LOGS,128)));
        var before=only();
        db.close();
        try (var sql=java.sql.DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("orders.db")); var s=sql.createStatement()) {
            s.execute("ALTER TABLE orders DROP COLUMN urgent");
            s.execute("DROP TABLE village_raid");
            s.execute("DROP INDEX village_work");
            s.execute("PRAGMA user_version=6");
        }
        at(60);
        assertEquals(before,only());
        change(()->{db.raid("system",HOUR);return null;});
        assertTrue(db.raided("system",HOUR));
    }

    @Test void theOldPoolHandsItsRaidOver() throws Exception {
        change(()->{
            db.registerSettlement("v-old");
            db.raid("v-old",HOUR);
            db.adoptPool("v-old","v-new");
            return null;
        });
        assertTrue(db.raided("v-new",HOUR));
        assertFalse(db.raided("v-old",HOUR));
    }
}
