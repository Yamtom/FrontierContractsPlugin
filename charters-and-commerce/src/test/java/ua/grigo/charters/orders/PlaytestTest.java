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

    @Test void multipleRoundsStayAccessibleByIdAndSummarizeAbMetrics() throws Exception {
        var cand = List.of(new OrderRotation.Candidate("wheat",
            new Spec("Пшениця",Spec.Kind.SUPPLY,"WHEAT","","",24,"OAK_LOG",15,48),64));
        String tA1="v-taiga-a1", tB1="v-taiga-b1", tA2="v-taiga-a2", tB2="v-taiga-b2";
        db.transaction(()->{
            for (String p:List.of(tA1,tB1,tA2,tB2)) {
                db.registerVillageTrade(p,VillageTrade.TAIGA);
                db.seed(p,STONE,12);
            }
            return null;
        });

        // Pair 1: A (no 2nd material) -> B (2nd material in taiga).
        var a1Players = new LinkedHashMap<String,String>(); a1Players.put("p1","Один"); a1Players.put("p2","Два");
        rotation = new OrderRotation("system",2,cand,new OrderRotation.Income(0,Map.of()),0,0);
        refresh();
        db.transaction(()->db.startPlaytest("A",a1Players));
        after(20); give("p1",tA1,4); // p1 first=20
        after(40); // p2 never hands in

        time.now += 1200;
        var b1Players = new LinkedHashMap<String,String>(); b1Players.put("p1","Один"); b1Players.put("p2","Два");
        rotation = new OrderRotation("system",2,cand,new OrderRotation.Income(0,Map.of()),0,300);
        refresh();
        db.transaction(()->db.startPlaytest("B",b1Players));
        after(10); give("p1",tB1,2);
        after(20); give("p2",tB1,2);
        after(300); give("p1",tB1,8); give("p2",tB1,8);

        // Pair 2: A (with second material) and B (with second material).
        time.now += 1200;
        var a2Players = new LinkedHashMap<String,String>(); a2Players.put("p3","Три"); a2Players.put("p4","Чотири");
        rotation = new OrderRotation("system",2,cand,new OrderRotation.Income(0,Map.of()),0,0);
        refresh();
        db.transaction(()->db.startPlaytest("A",a2Players));
        after(40); give("p3",tA2,4);
        after(20); give("p4",tA2,12);

        time.now += 1200;
        var b2Players = new LinkedHashMap<String,String>(); b2Players.put("p3","Три"); b2Players.put("p4","Чотири");
        rotation = new OrderRotation("system",2,cand,new OrderRotation.Income(0,Map.of()),0,300);
        refresh();
        db.transaction(()->db.startPlaytest("B",b2Players));
        after(30); give("p3",tB2,2);
        after(20); give("p4",tB2,2);
        after(300); give("p3",tB2,16);
        assertEquals(1,Playtest.summarize(db.playtests()).b().rounds(),"a running round is not a result yet");
        after(600);

        db.close();
        open();
        assertEquals(List.of("A","B","A","B"),db.playtests().stream().map(Playtest::variant).toList());

        var summary = Playtest.summarize(db.playtests());
        assertEquals(4,summary.rounds().size());
        assertEquals(2,summary.a().rounds());
        assertEquals(1,summary.a().secondMaterialRounds());
        assertEquals(0.5,summary.a().p());
        assertEquals(50,summary.a().medianFirstHandIn()); // [20, 40, 60, never] -> (40+60)/2
        assertTrue(summary.a().line().contains("(здали 3 з 4)"),summary.a().line());
        assertEquals(2,summary.b().rounds());
        assertEquals(2,summary.b().secondMaterialRounds());
        assertEquals(1.0,summary.b().p());
        assertEquals(30,summary.b().medianFirstHandIn()); // [10, 30, 30, 50] -> (30+30)/2 = 30
        assertTrue(summary.verdict().contains("P_B >= P_A"));
        assertTrue(summary.b().line().contains("P=2/2 (100%)"));
    }

    @Test void sessionsOnFreshDatabasesAddUpInTheSummary() throws Exception {
        var kept=dir.resolve("playtests");
        assertEquals(List.of(),OrderStore.playtests(kept,time));
        java.nio.file.Files.createDirectory(kept);
        for (String variant:List.of("A","B")) {
            assertFalse(start(variant),"each session has its own database");
            after(10); give("z",TAIGA,4);
            after(1000);
            db.close();
            java.nio.file.Files.move(dir.resolve("orders.db"),kept.resolve(variant+".db"));
            open();
        }
        var rounds=OrderStore.playtests(kept,time);
        assertEquals(List.of("A","B"),rounds.stream().map(Playtest::variant).toList());
        assertEquals(List.of(1L,1L),rounds.stream().map(Playtest::id).toList());
        assertEquals(1,Playtest.session(rounds,0));
        assertEquals(2,Playtest.session(rounds,1),"the pair already knows the board");
        var summary=Playtest.summarize(rounds);
        assertEquals(1,summary.a().rounds());
        assertEquals(1,summary.b().rounds());
        assertEquals(1,summary.b().handedIn());
        assertTrue(db.playtests().isEmpty());
    }

    @Test void summaryVerdictRequiresTwoPairsPerVariantAndHandlesEmptyFirstHandIns() {
        var empty = Playtest.summarize(List.of());
        assertEquals(-1,empty.a().medianFirstHandIn());
        assertEquals(0.0,empty.a().p());
        assertEquals(0.0,empty.a().avgNeeds());
        assertTrue(empty.verdict().contains("A=0, B=0"));

        var rA1 = new Playtest(1,"A",900,List.of(new Playtest.Tester("p1",-1,-1,-1,-1,-1,0,0)),100,0,-1);
        var rA2 = new Playtest(2,"A",900,List.of(new Playtest.Tester("p2",5,15,20,-1,-1,1,1)),120,0,-1);
        var rB1 = new Playtest(3,"B",900,List.of(new Playtest.Tester("p3",5,25,30,-1,-1,1,1)),-1,1,320);
        var rB2 = new Playtest(4,"B",900,List.of(new Playtest.Tester("p4",5,35,40,-1,-1,0,1)),-1,1,330);

        var partial = Playtest.summarize(List.of(rA1,rB1));
        assertTrue(partial.verdict().contains("A=1, B=1"));

        var lower = Playtest.summarize(List.of(rA1,rA2,rB1,rB2));
        assertTrue(lower.a().line().contains("медіана T1=>900 с (здали 1 з 2)"),lower.a().line());
        assertEquals(30,lower.b().medianFirstHandIn());
        assertTrue(lower.verdict().contains("P_B < P_A"));

        var again = Playtest.summarize(List.of(rA2,rB1,rA2,rB1));
        assertTrue(again.verdict().contains("A=1, B=1"),"one pair playing twice is still one pair");
        assertTrue(again.a().line().contains("пар=1 · P=2/2"),again.a().line());
    }

    @Test void aRoundReplacedByANewStartIsNotAResult() throws Exception {
        assertFalse(start("A"));
        after(60); start("A");
        after(20); give("z",TAIGA,4);
        after(899);
        assertEquals(List.of(2L),db.playtests().stream().map(Playtest::id).toList());
        after(1); start("B");
        assertEquals(List.of(2L,3L),db.playtests().stream().map(Playtest::id).toList(),"a round that ran its time stays");
    }

    @Test void aSecondMaterialForTheNeighbourIsNotAReturnToTheWorkshop() throws Exception {
        assertFalse(start("B"));
        after(10); give("z",TAIGA,4);
        after(60); give("z",DESERT,8);
        after(20); assertEquals(STONE,db.board(0,DESERT).getFirst().spec().target());
        give("b",DESERT,8);
        assertEquals(-1,db.playtest().other());
        after(300); give("b",TAIGA,16);
        assertEquals(390,db.playtest().other());
    }
}
