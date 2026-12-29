package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** The report behind docs/ORDER-ALPHA-PLAYTEST.uk.md, on the board the protocol prepares. */
class PlaytestTest {
    private static final String TAIGA="v-taiga", DESERT="v-desert", STONE="COBBLESTONE", LOG="SPRUCE_LOG";
    private static final class Time extends Clock {
        long now=Instant.parse("2026-12-29T12:00:00Z").getEpochSecond();
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return Instant.ofEpochSecond(now); }
    }
    @TempDir Path dir;
    private final Time time=new Time();
    private OrderStore db;
    private OrderRotation rotation;

    @BeforeEach void open() throws Exception { db=new OrderStore(dir.resolve("orders.db"),time); }
    @AfterEach void close() throws Exception { db.close(); }

    private boolean start(String variant) throws Exception {
        rotation=new OrderRotation("system",2,List.of(new OrderRotation.Candidate("wheat",
            new Spec("Пшениця",Spec.Kind.SUPPLY,"WHEAT","","",24,"OAK_LOG",15,48),64)),
            new OrderRotation.Income(0,Map.of()),0,variant.equals("B")?300:0);
        db.transaction(()->{
            db.registerVillageTrade(TAIGA,VillageTrade.TAIGA);
            db.registerVillageTrade(DESERT,VillageTrade.DESERT);
            db.seed(TAIGA,STONE,12);
            db.seed(DESERT,STONE,12);
            return null;
        });
        refresh();
        var testers=new LinkedHashMap<String,String>();
        testers.put("z","Перший");
        testers.put("b","Другий");
        return db.transaction(()->db.startPlaytest(variant,testers));
    }
    private void refresh() throws Exception { db.transaction(()->{new OrderEngine(rotation).tick(db);return null;}); }
    private void visit(String player,String pool) throws Exception { db.transaction(()->{db.visit(player,pool);return null;}); }
    private void give(String player,String pool,int n) throws Exception {
        var card=db.board(0,pool).getFirst();
        db.transaction(()->{
            db.resolve(db.prepare(player,card.spec().itemKey(),n),true);
            return db.contribute(card.id(),player,Spec.Kind.SUPPLY,n);
        });
        refresh();
    }
    private void after(long seconds) throws Exception { time.now+=seconds; refresh(); }

    @Test void theWorkshopRoundIsMeasuredFromTheLedger() throws Exception {
        assertFalse(start("B"));
        after(10); visit("z",TAIGA);
        after(5); give("z",TAIGA,2);
        after(5); visit("b",DESERT); visit("b",TAIGA);
        after(10); give("b",TAIGA,2);
        after(20); visit("z",TAIGA);
        var waiting=db.playtest();
        assertEquals(50,waiting.elapsed());
        assertFalse(waiting.over());
        assertEquals(1,waiting.batches());
        assertEquals(-1,waiting.ready());
        assertEquals(-1,waiting.other(),"more logs would not have been another need");
        after(300); visit("z",TAIGA);
        assertEquals(STONE,db.board(0,TAIGA).getFirst().spec().target());
        after(10); give("z",TAIGA,8);
        assertEquals(1,db.playtest().testers().getFirst().needs(),"the stone card is still open");
        after(10); give("b",TAIGA,8);
        after(1000);
        var round=db.playtest();
        assertTrue(round.over());
        assertEquals("B",round.variant());
        assertEquals(List.of(new Playtest.Tester("Перший",10,15,30,50,360,2,1),new Playtest.Tester("Другий",20,30,30,-1,370,2,2)),round.testers());
        assertEquals(360,round.other());
        assertEquals(1,round.batches());
        assertEquals(350,round.ready());
        assertEquals("| Перший | B | 10 / 15 / 30 | 50 / 360 | 2 / 1 | | |",round.testers().getFirst().row("B"));
        assertEquals("| Другий | B | 20 / 30 / 30 | — / 370 | 2 / 2 | | |",round.testers().getLast().row("B"));
    }

    @Test void nothingOutsideTheRoundOrItsTestersCounts() throws Exception {
        assertNull(db.playtest());
        start("A");
        visit("stranger",TAIGA);
        give("stranger",TAIGA,2);
        after(Playtest.SECONDS); visit("z",TAIGA); give("z",TAIGA,1);
        after(1); visit("b",TAIGA); give("b",TAIGA,1); visit("z",DESERT);
        var round=db.playtest();
        assertEquals(new Playtest.Tester("Перший",900,900,-1,-1,-1,0,1),round.testers().getFirst(),"the card was closed a second too late");
        assertEquals(new Playtest.Tester("Другий",-1,-1,-1,-1,-1,0,0),round.testers().getLast());
        assertEquals(-1,round.other());
        assertEquals(0,round.batches());
        assertEquals(-1,round.ready());
    }

    @Test void anotherVillageIsNotTheNextLocalNeed() throws Exception {
        start("A");
        give("z",TAIGA,4);
        after(30); give("z",DESERT,8);
        assertEquals(-1,db.playtest().other());
        assertEquals(30,db.playtest().testers().getFirst().next());
        after(30); give("b",TAIGA,12);
        assertEquals(60,db.playtest().other(),"either of the pair may do it");
    }

    @Test void aPairThatStartsInTheOtherVillageIsMeasuredTheSame() throws Exception {
        start("B");
        after(40); give("b",DESERT,4);
        after(10); give("z",TAIGA,2);
        after(10); give("b",TAIGA,2);
        after(300); give("z",TAIGA,8);
        var round=db.playtest();
        assertEquals(360,round.other());
        assertEquals(1,round.batches());
        assertEquals(360,round.ready());
        assertEquals(new Playtest.Tester("Перший",-1,50,60,-1,360,1,1),round.testers().getFirst(),"the stone card is still open");
        assertEquals(new Playtest.Tester("Другий",-1,40,-1,-1,60,1,2),round.testers().getLast());
    }

    @Test void leavingForAnotherVillageIsNotAReturn() throws Exception {
        start("B");
        visit("z",TAIGA); give("z",TAIGA,2);
        after(100); visit("z",DESERT);
        assertEquals(-1,db.playtest().testers().getFirst().returned());
        after(100); visit("z",TAIGA);
        assertEquals(200,db.playtest().testers().getFirst().returned());
    }

    @Test void aUsedDatabaseIsReportedAndTheLatestRoundIsShownAfterRestart() throws Exception {
        assertFalse(start("A"));
        after(5); visit("z",TAIGA); give("z",TAIGA,2);
        after(5);
        assertTrue(db.transaction(()->db.startPlaytest("B",Map.of("b","Другий"))),"hand-ins are left from the first round");
        visit("z",TAIGA); visit("b","v-old");
        db.transaction(()->{db.registerSettlement("v-old");db.adoptPool("v-old",TAIGA);return null;});
        visit("b",TAIGA);
        try (var c=java.sql.DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("orders.db"));
             var r=c.createStatement().executeQuery("SELECT count(*) FROM playtest_visits WHERE round_id=1")) {
            assertEquals(1,r.getInt(1),"a finished comparison is not added to");
        }
        db.close();
        open();
        var round=db.playtest();
        assertEquals("B",round.variant());
        assertEquals(List.of(new Playtest.Tester("Другий",0,-1,-1,-1,-1,0,1)),round.testers(),"the renamed village is still one village");
    }
}
