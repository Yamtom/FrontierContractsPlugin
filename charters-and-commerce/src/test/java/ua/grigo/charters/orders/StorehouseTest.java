package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The storehouse a settlement builds: its own reserve, stages that are used up once, and who brought what. */
class StorehouseTest {
    private static final long DAY=86400;
    private static final String POOL="v-a", FUND="fund/v-a";
    private static final Instant START=Instant.parse("2027-01-10T10:00:00Z");
    private static final Spec LOGS=new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",44,48,false,"template");
    private static final Spec STONE=new Spec("Stone",Spec.Kind.SUPPLY,"COBBLESTONE","","",32,"WHEAT",16,48,false,"template");
    /** Stock goals of one item keep the ordinary rotation quiet. */
    private static final List<OrderRotation.Candidate> QUIET=List.of(new OrderRotation.Candidate("logs",LOGS,1),new OrderRotation.Candidate("stone",STONE,1));
    private static final Project SMALL=project(50,Map.of("COBBLESTONE",32),Map.of("OAK_LOG",8));
    @TempDir Path dir;
    private OrderStore db;

    @BeforeEach void open() throws Exception {
        at(0);
        change(()->{
            db.registerSettlement(POOL);
            for (String item:List.of("COBBLESTONE","WHEAT","OAK_LOG")) db.seed(POOL,item,100);
            return null;
        });
    }
    @AfterEach void close() throws Exception { if (db!=null) db.close(); }
    private void at(long seconds) throws Exception {
        if (db!=null) db.close();
        db=new OrderStore(dir.resolve("orders.db"),Clock.fixed(START.plusSeconds(seconds),ZoneOffset.UTC));
    }
    private <T> T change(OrderStore.Work<T> work) throws Exception { return db.transaction(work); }

    @SafeVarargs private static Project project(int bonus,Map<String,Integer>... stages) {
        var list=new java.util.ArrayList<Project.Stage>();
        for (var needs:stages) list.add(new Project.Stage("Stage "+(list.size()+1),new TreeMap<>(needs)));
        return new Project("Storehouse",bonus,list);
    }
    private static OrderEngine engine(Project project,List<OrderRotation.Candidate> candidates) {
        return new OrderEngine(new OrderRotation("system",1,candidates,new OrderRotation.Income(0,Map.of()),0,0,OrderRotation.Upkeep.NONE,
            OrderRotation.CARPENTRY,OrderRotation.plankTradeFor(OrderRotation.CARPENTRY,16),VillageLife.NONE),OrderEngine.Tuning.NONE,project);
    }
    private void tick(Project project) throws Exception { change(()->{engine(project,QUIET).tick(db);return null;}); }
    private OrderStore.Site site() throws SQLException { return db.project(POOL,Project.STOREHOUSE); }
    private OrderStore.Order card() throws Exception {
        var open=db.openProjectOrders(site().id());
        assertEquals(1,open.size());
        return open.getFirst();
    }
    private void bring(String actor,int n) throws Exception {
        bring(card(),actor,n);
    }
    private void bring(OrderStore.Order card,String actor,int n) throws Exception {
        change(()->{db.resolve(db.prepare(actor,card.spec().itemKey(),n),true);return null;});
        change(()->db.contribute(card.id(),actor,Spec.Kind.SUPPLY,n));
    }
    private long reserve(String item) throws Exception { return db.quantity(OrderStore.reserve(site().id()),item); }

    @Test void paidCardsFillTheReserveAndEachStageIsUsedUpOnce() throws Exception {
        tick(SMALL);
        var card=card();
        assertEquals("Storehouse · Stage 1",card.spec().title());
        assertEquals(32,card.spec().goal());
        assertEquals(16,card.spec().amount());
        assertEquals(84,db.quantity(FUND,"WHEAT"),"the fund pays, as for any other order");

        bring("a",20);
        assertEquals(20,reserve("COBBLESTONE"));
        assertEquals(100,db.quantity(FUND,"COBBLESTONE"),"building materials are kept apart from the stock");
        assertEquals(10,db.quantity("a","WHEAT"));
        tick(SMALL);
        assertEquals(0,site().stage());
        assertTrue(db.journalEntries(POOL,OrderStore.JournalKind.PROJECT_CONSUME).isEmpty());

        // The second player comes a day later, after a restart.
        at(DAY);
        bring("b",12);
        tick(SMALL);
        assertEquals(1,site().stage());
        assertEquals(0,reserve("COBBLESTONE"));
        at(DAY+5);
        tick(SMALL);
        tick(SMALL);
        var used=db.journalEntries(POOL,OrderStore.JournalKind.PROJECT_CONSUME);
        assertEquals(1,used.size());
        assertEquals("COBBLESTONE",used.getFirst().item());
        assertEquals(-32,used.getFirst().delta());
        assertEquals("stage_1",used.getFirst().reason());

        assertEquals(8,card().spec().goal());
        bring("b",8);
        tick(SMALL);
        assertTrue(site().done());
        assertEquals(2,site().stage());
        assertEquals(40,db.journalAbsTotal(POOL,OrderStore.JournalKind.PROJECT_CONSUME));
        assertTrue(db.openProjectOrders(site().id()).isEmpty());
        assertEquals(0,db.reconcileClosedOrders());
        tick(SMALL);
        assertEquals(2,db.journalEntries(POOL,OrderStore.JournalKind.PROJECT_CONSUME).size());
        assertEquals(List.of(new OrderStore.Contributor("a",20),new OrderStore.Contributor("b",20)),db.contributors(site().id()));
    }

    @Test void contributionsPrioritizeOneProjectAndPreserveTheOtherReserve() throws Exception {
        var bakery=project(0,Map.of("COBBLESTONE",8));
        var plan=new Project("Storehouse",50,bakery.stages(),bakery,6);
        var engine=engine(plan,QUIET);
        var loaves=new Services.Good("loaves","Loaves",Map.of("WHEAT",1),0,"BREAD",2,60,Services.Voice.NONE,Project.BAKERY);
        tick(plan);
        assertNull(db.projectPriority(POOL));
        var bake=db.project(POOL,Project.BAKERY);
        assertThrows(IllegalArgumentException.class,()->Services.NONE.checkGood(db,engine,POOL,"a",loaves));
        bring(card(),"a",2);
        bring(db.openProjectOrders(bake.id()).getFirst(),"b",4);
        tick(plan);
        assertEquals(Project.BAKERY,db.projectPriority(POOL));
        assertTrue(db.openProjectOrders(site().id()).isEmpty());
        assertEquals(2,reserve("COBBLESTONE"));

        at(DAY);
        tick(plan);
        bring(db.openProjectOrders(bake.id()).getFirst(),"b",4);
        tick(plan);
        assertTrue(db.project(POOL,Project.BAKERY).done());
        assertEquals(Project.BAKERY,db.projectPriority(POOL));
        assertDoesNotThrow(()->Services.NONE.checkGood(db,engine,POOL,"a",loaves));
        tick(plan);
        assertEquals(6,card().spec().goal()-card().done());
        assertEquals(2,reserve("COBBLESTONE"));
        bring("a",6);
        tick(plan);
        assertTrue(site().done());
        assertEquals(16,db.journalAbsTotal(POOL,OrderStore.JournalKind.PROJECT_CONSUME));
    }

    @Test void nothingAppearsOrVanishesOutsideTheJournal() throws Exception {
        var project=project(0,Map.of("COBBLESTONE",40,"OAK_LOG",10),Map.of("OAK_LOG",3));
        long brought=0;
        for (int round=0;round<20;round++) {
            at(round*3600);
            tick(project);
            if (site().done()) break;
            var card=card();
            int n=Math.min(7,card.spec().goal()-card.done());
            bring("p"+round%3,n);
            brought+=n;
        }
        tick(project);
        assertTrue(site().done());
        assertEquals(53,brought,"no card asks for more than the stage still needs");
        var left=new HashMap<String,Long>();
        try (var link=DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("orders.db")); var s=link.createStatement();
             var r=s.executeQuery("SELECT item,sum(n) FROM balance GROUP BY item")) {
            while (r.next()) left.put(r.getString(1),r.getLong(2));
        }
        for (var entry:db.journalEntries(POOL,null)) left.merge(entry.item(),-entry.delta(),Long::sum);
        assertEquals(Map.of("COBBLESTONE",140L,"WHEAT",100L,"OAK_LOG",113L),left);
    }

    @Test void theReserveBelongsToTheProjectAlone() throws Exception {
        tick(SMALL);
        bring("a",20);
        change(()->{db.consume(POOL,Map.of("COBBLESTONE",100));return null;});
        assertEquals(0,db.quantity(FUND,"COBBLESTONE"));
        assertEquals(20,reserve("COBBLESTONE"));
        assertThrows(IllegalArgumentException.class,()->change(()->db.recordSink("s",POOL,"","COBBLESTONE",1,"upkeep")));
        assertEquals(20,reserve("COBBLESTONE"));
    }

    @Test void aStageIsUsedUpWholeOrNotAtAll() throws Exception {
        var both=Map.of("COBBLESTONE",32,"OAK_LOG",8);
        tick(project(0,both));
        while (!db.openProjectOrders(site().id()).isEmpty()) {
            var card=card();
            bring("a",card.spec().goal());
            if (reserve("COBBLESTONE")==32 && reserve("OAK_LOG")==8) break;
            tick(project(0,both));
        }
        assertThrows(SQLException.class,()->change(()->{
            db.finishStage(site(),both,true);
            throw new SQLException("boom");
        }));
        assertEquals(32,reserve("COBBLESTONE"));
        assertEquals(8,reserve("OAK_LOG"));
        assertEquals(0,site().stage());
        assertTrue(db.journalEntries(POOL,null).isEmpty());
        assertFalse(db.hasProjectNotices("a"));
        assertThrows(IllegalArgumentException.class,()->change(()->{db.finishStage(site(),Map.of("COBBLESTONE",32,"OAK_LOG",9),true);return null;}));
        assertEquals(32,reserve("COBBLESTONE"));
    }

    @Test void finishingTheSameStageAgainTakesNothing() throws Exception {
        var stones=project(0,Map.of("COBBLESTONE",64));
        for (int i=0;i<2;i++) {
            tick(stones);
            bring("a",32);
        }
        var stale=site();
        for (int i=0;i<2;i++) change(()->{db.finishStage(stale,Map.of("COBBLESTONE",32),false);return null;});
        assertEquals(32,reserve("COBBLESTONE"));
        assertEquals(1,site().stage());
        var used=db.journalEntries(POOL,OrderStore.JournalKind.PROJECT_CONSUME);
        assertEquals(1,used.size());
        assertEquals("pj:"+stale.id()+":1:COBBLESTONE",used.getFirst().idempotencyKey());
        change(()->{db.finishStage(site(),Map.of("COBBLESTONE",32),false);return null;});
        change(()->{db.finishStage(stale,Map.of("COBBLESTONE",32),false);return null;});
        assertEquals(2,site().stage(),"a late repeat does not move the project back");
    }

    @Test void anEmptyFundWaitsForADonation() throws Exception {
        change(()->{db.consume(POOL,Map.of("WHEAT",100));return null;});
        tick(SMALL);
        assertTrue(db.openProjectOrders(site().id()).isEmpty());
        var shown=engine(SMALL,QUIET).building(db,POOL,"a").parts().getFirst();
        assertEquals(new OrderEngine.Part("COBBLESTONE",32,0,0,0,"WHEAT",false),shown);

        change(()->{
            db.resolve(db.prepare("a","WHEAT",5),true);
            db.fund("a",POOL,"WHEAT",5);
            return null;
        });
        tick(SMALL);
        assertEquals(10,card().spec().goal(),"as much as the fund can pay for");
        assertEquals(5,card().spec().amount());
        assertEquals(0,engine(SMALL,QUIET).building(db,POOL,"a").own(),"a donation is not a contribution");
    }

    @Test void theLastPiecesStillMakeACard() throws Exception {
        tick(project(0,Map.of("OAK_LOG",3)));
        assertEquals(3,card().spec().goal());
        assertEquals(8,card().spec().amount(),"44 for 16, rounded down");
        bring("a",3);
        tick(project(0,Map.of("OAK_LOG",3)));
        assertTrue(site().done());
    }

    @Test void anExpiredCardKeepsWhatWasBrought() throws Exception {
        tick(SMALL);
        bring("a",20);
        at(3*DAY);
        tick(SMALL);
        change(()->{db.expire();return null;});
        tick(SMALL);
        assertEquals(20,reserve("COBBLESTONE"));
        assertEquals(12,card().spec().goal());
        assertEquals(0,db.reconcileClosedOrders());
    }

    @Test void theScreenShowsWhatIsMissingAndMyShare() throws Exception {
        tick(SMALL);
        bring("a",20);
        var building=engine(SMALL,QUIET).building(db,POOL,"a");
        assertEquals(List.of(new OrderEngine.Part("COBBLESTONE",32,20,20,card().id(),"WHEAT",true)),building.parts());
        assertEquals(20,building.own());
        assertEquals(0,engine(SMALL,QUIET).building(db,POOL,"b").own());
        assertNull(engine(SMALL,QUIET).building(db,null,"a"));
        assertNull(engine(SMALL,QUIET).building(db,"system","a"));
        assertNull(engine(Project.NONE,QUIET).building(db,POOL,"a"));
    }

    @Test void everyContributorHearsAboutEachStageOnce() throws Exception {
        tick(SMALL);
        bring("a",20);
        bring("b",12);
        assertFalse(db.hasProjectNotices("a"));
        tick(SMALL);
        at(60);
        assertTrue(db.hasProjectNotices("a"));
        assertFalse(db.hasProjectNotices("c"));
        assertEquals(List.of(new OrderStore.ProjectNotice(POOL,1,false,20)),change(()->db.takeProjectNotices("a")));
        assertEquals(List.of(),change(()->db.takeProjectNotices("a")));
        tick(SMALL);
        bring("c",8);
        tick(SMALL);
        assertEquals(List.of(new OrderStore.ProjectNotice(POOL,2,true,20)),change(()->db.takeProjectNotices("a")));
        assertEquals(List.of(new OrderStore.ProjectNotice(POOL,1,false,12),new OrderStore.ProjectNotice(POOL,2,true,12)),change(()->db.takeProjectNotices("b")));
        assertEquals(List.of(new OrderStore.ProjectNotice(POOL,2,true,8)),change(()->db.takeProjectNotices("c")));
    }

    @Test void aReadyStorehouseRaisesTheGoalsForOrdinaryStock() throws Exception {
        var candidates=List.of(new OrderRotation.Candidate("logs",LOGS,64),new OrderRotation.Candidate("stone",STONE,100));
        var tiny=project(50,Map.of("OAK_LOG",3));
        assertEquals(64,engine(tiny,candidates).goals(db,POOL).get("OAK_LOG"));
        tick(tiny);
        assertEquals(64,engine(tiny,candidates).goals(db,POOL).get("OAK_LOG"),"an unfinished one changes nothing");
        bring("a",3);
        tick(tiny);
        assertEquals(96,engine(tiny,candidates).goals(db,POOL).get("OAK_LOG"));
        assertEquals(150,engine(tiny,candidates).goals(db,POOL).get("COBBLESTONE"));
        assertEquals(64,engine(project(0,Map.of("OAK_LOG",3)),candidates).goals(db,POOL).get("OAK_LOG"));
        assertEquals(64,engine(Project.NONE,candidates).goals(db,POOL).get("OAK_LOG"));
    }

    @Test void aShorterListOrACheaperStageDoesNotStrandTheProject() throws Exception {
        tick(SMALL);
        bring("a",20);
        tick(project(0,Map.of("COBBLESTONE",16),Map.of("OAK_LOG",8)));
        assertEquals(1,site().stage());
        assertEquals(4,reserve("COBBLESTONE"));
        tick(project(0,Map.of("COBBLESTONE",16)));
        assertTrue(site().done());
        assertEquals(0,reserve("COBBLESTONE"));
        assertEquals(104,db.quantity(FUND,"COBBLESTONE"),"what is left over belongs to the settlement");
        assertEquals(0,db.reconcileClosedOrders());
    }

    @Test void aCardTheStageNoLongerNeedsMakesRoomForTheNext() throws Exception {
        tick(project(0,Map.of("COBBLESTONE",64),Map.of("OAK_LOG",8)));
        bring("a",32);
        tick(project(0,Map.of("COBBLESTONE",64),Map.of("OAK_LOG",8)));
        var old=card();
        long wheat=db.quantity(FUND,"WHEAT");
        tick(project(0,Map.of("COBBLESTONE",32),Map.of("OAK_LOG",8)));
        assertEquals("CANCELLED",db.order(old.id()).state());
        assertEquals(wheat+16,db.quantity(FUND,"WHEAT"));
        assertEquals("OAK_LOG",card().spec().itemKey());
        assertTrue(engine(project(0,Map.of("COBBLESTONE",32),Map.of("OAK_LOG",40)),QUIET).building(db,POOL,"a").parts().getFirst().payable());
    }

    @Test void anOverdueCardNoLongerNeededDoesNotFailThePass() throws Exception {
        var two=project(0,Map.of("COBBLESTONE",64));
        tick(two);
        bring("a",32);
        tick(two);
        var old=card();
        at(3*DAY);
        tick(project(0,Map.of("COBBLESTONE",32)));
        assertTrue(site().done());
        assertEquals("CANCELLED",db.order(old.id()).state());
    }

    @Test void aSwitchedOffProjectAsksForNothingAndGoesOnLater() throws Exception {
        tick(SMALL);
        var card=card();
        bring("a",20);
        change(()->{engine(Project.NONE,List.of()).tick(db);return null;});
        assertEquals("CANCELLED",db.order(card.id()).state());
        assertEquals(10,db.quantity("a","WHEAT"));
        assertEquals(90,db.quantity(FUND,"WHEAT"));
        assertEquals(20,reserve("COBBLESTONE"));
        assertEquals(0,db.reconcileClosedOrders());
        tick(SMALL);
        assertEquals(12,card().spec().goal());
    }

    @Test void aNumberIsNeverGivenToASecondProject() throws Exception {
        change(()->{db.registerSettlement("v-old");db.seed("v-old","WHEAT",100);return null;});
        tick(SMALL);
        long merged=db.project("v-old",Project.STOREHOUSE).id();
        change(()->{db.adoptPool("v-old",POOL);db.registerSettlement("v-z");return null;});
        tick(SMALL);
        assertTrue(db.project("v-z",Project.STOREHOUSE).id()>merged);
    }

    @Test void onlySettlementsBuild() throws Exception {
        change(()->{db.registerSettlement("system");db.seed("system","WHEAT",50);return null;});
        tick(SMALL);
        assertNull(db.project("system",Project.STOREHOUSE));
        assertNotNull(site());
        change(()->{db.registerSettlement("v-b");return null;});
        tick(Project.NONE);
        assertNull(db.project("v-b",Project.STOREHOUSE));
    }

    @Test void projectCardsStayOutOfTheOrdinaryRotation() throws Exception {
        var candidates=List.of(new OrderRotation.Candidate("stone",STONE,200));
        change(()->{engine(SMALL,candidates).tick(db);return null;});
        var project=card();
        var titles=db.board(0,POOL).stream().map(o->o.spec().title()).toList();
        assertEquals(2,titles.size());
        assertTrue(titles.contains("Stone") && titles.contains("Storehouse · Stage 1"));
        assertEquals("Storehouse · Stage 1",project.spec().title());
        assertEquals(100+STONE.goal(),db.projectedStock(POOL,"COBBLESTONE",0),"what the project collects will not reach the stock");
        bring("a",32);
        assertEquals(100,db.quantity(FUND,"COBBLESTONE"),"the ordinary card is still waiting");
    }

    @Test void twoBellsOfOneVillageShareTheProjectAfterwards() throws Exception {
        change(()->{
            db.registerSettlement("v-old");
            for (String item:List.of("COBBLESTONE","WHEAT")) db.seed("v-old",item,100);
            return null;
        });
        tick(SMALL);
        bring("a",20);
        var old=db.project("v-old",Project.STOREHOUSE);
        var card=db.openProjectOrders(old.id()).getFirst();
        change(()->{db.resolve(db.prepare("b","COBBLESTONE",32),true);return null;});
        change(()->db.contribute(card.id(),"b",Spec.Kind.SUPPLY,32));
        tick(SMALL);
        assertEquals(1,db.project("v-old",Project.STOREHOUSE).stage());
        change(()->db.bindPlaque("v-old",Project.STOREHOUSE,"w;1;2;3"));

        change(()->{db.adoptPool("v-old",POOL);return null;});
        assertNull(db.project("v-old",Project.STOREHOUSE));
        assertEquals(1,site().stage());
        assertEquals(20,reserve("COBBLESTONE"));
        assertEquals(List.of(new OrderStore.Contributor("b",32),new OrderStore.Contributor("a",20)),db.contributors(site().id()));
        assertEquals(List.of(new OrderStore.ProjectNotice(POOL,1,false,32)),change(()->db.takeProjectNotices("b")));
        assertEquals("w;1;2;3",db.stalePlaques().getFirst().place());
        assertEquals(0,count("SELECT count(*) FROM pragma_foreign_key_check"));

        for (int i=0;i<4 && !site().done();i++) {
            tick(SMALL);
            for (var open:db.openProjectOrders(site().id())) {
                int n=open.spec().goal()-open.done();
                change(()->{db.resolve(db.prepare("a",open.spec().itemKey(),n),true);return null;});
                change(()->db.contribute(open.id(),"a",Spec.Kind.SUPPLY,n));
            }
        }
        tick(SMALL);
        assertTrue(site().done());
        assertEquals(0,count("SELECT count(*) FROM balance WHERE owner LIKE 'project/%' AND n<>0"));
        assertEquals(0,db.reconcileClosedOrders());
    }

    @Test void aFinishedStorehouseEndsTheOtherBellsProject() throws Exception {
        change(()->{db.registerSettlement("v-old");db.seed("v-old","COBBLESTONE",100);return null;});
        var tiny=project(0,Map.of("OAK_LOG",3));
        tick(tiny);
        bring("a",3);
        tick(tiny);
        assertTrue(site().done());
        var old=db.project("v-old",Project.STOREHOUSE);
        var card=db.openProjectOrders(old.id()).getFirst();
        change(()->{db.resolve(db.prepare("b","OAK_LOG",2),true);return null;});
        change(()->db.contribute(card.id(),"b",Spec.Kind.SUPPLY,2));
        long logs=db.quantity(FUND,"OAK_LOG");
        change(()->{db.adoptPool("v-old",POOL);return null;});
        assertTrue(site().done());
        assertEquals("CANCELLED",db.order(card.id()).state());
        assertEquals(logs+2,db.quantity(FUND,"OAK_LOG"));
        assertEquals(5,db.quantity("b","COBBLESTONE"),"two of three logs are paid for");
        assertEquals(0,db.reconcileClosedOrders());
        assertEquals(0,count("SELECT count(*) FROM pragma_foreign_key_check"));
    }

    @Test void joinedFundsKeepTheBuildingThatStands() throws Exception {
        change(()->{db.registerSettlement("v-old");return null;});
        tick(project(0,Map.of("OAK_LOG",3)));
        var mine=site(); var old=db.project("v-old",Project.STOREHOUSE);
        change(()->{
            db.recordPlacedSite(mine.id(),"world",1,2,3,"NO_ROOM");
            db.recordPlacedSite(old.id(),"world",4,5,6,"PLACED");
            db.adoptPool("v-old",POOL);
            return null;
        });
        assertEquals(new OrderStore.PlacedSite(mine.id(),"world",4,5,6,"PLACED"),db.placedSite(mine.id()));
        assertNull(db.placedSite(old.id()));
        change(()->{db.registerSettlement("v-old");return null;});
        tick(project(0,Map.of("OAK_LOG",3)));
        var third=db.project("v-old",Project.STOREHOUSE);
        change(()->{db.recordPlacedSite(third.id(),"world",7,8,9,"NO_ROOM");db.adoptPool("v-old",POOL);return null;});
        assertEquals("PLACED",db.placedSite(mine.id()).status());

        // A building that went up minutes ago outweighs a refusal too.
        change(()->{db.recordPlacedSite(mine.id(),"world",4,5,6,"PLACING");db.registerSettlement("v-old");return null;});
        tick(project(0,Map.of("OAK_LOG",3)));
        var fourth=db.project("v-old",Project.STOREHOUSE);
        change(()->{db.recordPlacedSite(fourth.id(),"world",7,8,9,"SKIPPED:no_safe_plot");db.adoptPool("v-old",POOL);return null;});
        assertEquals(new OrderStore.PlacedSite(mine.id(),"world",4,5,6,"PLACING"),db.placedSite(mine.id()));
        change(()->{db.confirmPlacedSite(mine.id());return null;});
        assertEquals(new OrderStore.PlacedSite(mine.id(),"world",4,5,6,"PLACED"),db.placedSite(mine.id()));
        change(()->{db.recordPlacedSite(mine.id(),"world",1,2,3,"NO_ROOM");db.confirmPlacedSite(mine.id());return null;});
        assertEquals("NO_ROOM",db.placedSite(mine.id()).status(),"only a building that was being put up is confirmed");
        assertEquals(0,count("SELECT count(*) FROM pragma_foreign_key_check"));
    }

    @Test void thePlaqueIsRewrittenForEveryStage() throws Exception {
        assertFalse(change(()->db.bindPlaque(POOL,Project.STOREHOUSE,"w;1;2;3")),"nothing is being built yet");
        tick(SMALL);
        assertTrue(change(()->db.bindPlaque(POOL,Project.STOREHOUSE,"w;1;2;3")));
        var first=db.stalePlaques().getFirst();
        change(()->{db.plaqueDone(first,true);return null;});
        assertTrue(db.stalePlaques().isEmpty());
        bring("a",32);
        tick(SMALL);
        var second=db.stalePlaques().getFirst();
        assertEquals(1,second.site().stage());
        assertEquals(List.of(new OrderStore.Contributor("a",32)),second.contributors());

        // Someone moved the plaque while the old sign was being looked up.
        change(()->db.bindPlaque(POOL,Project.STOREHOUSE,"w;4;5;6"));
        change(()->{db.plaqueDone(second,false);return null;});
        var moved=db.stalePlaques().getFirst();
        assertEquals("w;4;5;6",moved.place());
        change(()->{db.plaqueDone(moved,false);return null;});
        assertTrue(db.stalePlaques().isEmpty());
        tick(SMALL);
        assertTrue(db.stalePlaques().isEmpty(),"a broken sign is forgotten");

        // A restart writes every plaque again, a renamed village gets its own number, one sign serves one project.
        change(()->db.bindPlaque(POOL,Project.STOREHOUSE,"w;1;2;3"));
        change(()->{db.plaqueDone(db.stalePlaques().getFirst(),true);return null;});
        change(()->{db.rewritePlaques();return null;});
        assertEquals(1,db.stalePlaques().size());
        change(()->{db.plaqueDone(db.stalePlaques().getFirst(),true);db.adoptPool(POOL,"v-new");return null;});
        assertEquals("v-new",db.stalePlaques().getFirst().site().pool());
        change(()->{db.registerSettlement(POOL);return null;});
        tick(SMALL);
        assertTrue(change(()->db.bindPlaque(POOL,Project.STOREHOUSE,"w;1;2;3")));
        assertEquals(List.of(POOL),db.stalePlaques().stream().map(p->p.site().pool()).toList());
    }

    @Test void version7GainsProjects() throws Exception {
        db.close();
        try (var link=DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("orders.db")); var s=link.createStatement()) {
            for (String table:List.of("project_notices","project_orders","projects")) s.execute("DROP TABLE "+table);
            s.execute("PRAGMA user_version=7");
        }
        db=null;
        at(60);
        assertEquals(8,count("PRAGMA user_version"));
        assertEquals(100,db.quantity(FUND,"WHEAT"));
        tick(SMALL);
        assertEquals(32,card().spec().goal());
    }
    @Test void plaqueFitsLongJavaBedrockAndCyrillicNamesWithinSignWidth() {
        var wip = Project.formatPlaque("Комора Північної Застави", 1, 3,
            "Довга кирилична назва другого етапу", false, List.of(), 0);
        assertEquals(4, wip.front().size());
        assertEquals(4, wip.back().size());
        for (String line : wip.front()) assertTrue(Project.signWidthPx(line) <= Project.SIGN_MAX_PX, "overflow: " + line);
        assertEquals("Етап 2 з 3", wip.front().get(1));
        assertTrue(wip.front().get(2).endsWith("…"));
        assertEquals("ПКМ · деталі", wip.front().get(3));

        var twoLong = Project.formatPlaque("Комора", 3, 3, "", true,
            List.of("WWWWWWWWWWWWWWWW", ".BedrockBuilder12"), 2);
        for (String line : twoLong.front()) assertTrue(Project.signWidthPx(line) <= Project.SIGN_MAX_PX, "overflow: " + line);
        assertTrue(twoLong.front().get(1).startsWith("WWW") && twoLong.front().get(1).endsWith("…"));
        assertTrue(twoLong.front().get(2).startsWith(".Bedrock") && twoLong.front().get(2).endsWith("…"));
        assertTrue(twoLong.back().stream().allMatch(String::isEmpty));

        var seven = Project.formatPlaque("Комора", 3, 3, "", true,
            List.of("A", "B", "C", "D", "E", "F", "G"), 7);
        assertEquals(List.of("Комора", "A", "B", "C"), seven.front());
        assertEquals(List.of("D", "E", "F", "G"), seven.back());

        var nine = Project.formatPlaque("Комора", 3, 3, "", true,
            List.of("A", "B", "C", "D", "E", "F", "G"), 9);
        assertEquals(List.of("Комора", "A", "B", "C"), nine.front());
        assertEquals(List.of("D", "E", "F", "і ще 3"), nine.back());
    }

    @Test void storageCapBlocksDonationsPastLimitAndExpandsWithGranary() throws Exception {
        var cap = new OrderStore.StorageCap(512, Map.of("WHEAT", 120));
        var rotation = new OrderRotation("system", 1, List.of(
            new OrderRotation.Candidate("wheat", new Spec("Wheat", Spec.Kind.SUPPLY, "WHEAT", "", "", 16, "COBBLESTONE", 24, 48, false, "template"), 100),
            new OrderRotation.Candidate("logs", LOGS, 1),
            new OrderRotation.Candidate("stone", STONE, 1)
        ), new OrderRotation.Income(0, Map.of()), 0, 0, OrderRotation.Upkeep.NONE,
            OrderRotation.CARPENTRY, OrderRotation.plankTradeFor(OrderRotation.CARPENTRY, 16), VillageLife.NONE);
        var limitedEngine = new OrderEngine(rotation, OrderEngine.Tuning.NONE, SMALL, cap);

        assertEquals(120, limitedEngine.storageLimit(db, POOL, "WHEAT"));
        assertEquals(20, limitedEngine.room(db, POOL, "WHEAT").free());

        change(() -> { db.resolve(db.prepare("donor", "WHEAT", 200), true); return null; });
        var over = assertThrows(IllegalArgumentException.class,
            () -> change(() -> { db.fund("donor", POOL, "WHEAT", 25, limitedEngine.storageLimit(db, POOL, "WHEAT")); return null; }));
        assertTrue(over.getMessage().contains("вміститься ще щонайбільше 20"), over.getMessage());
        assertEquals(200, db.quantity("donor", "WHEAT"));
        assertEquals(100, db.quantity(FUND, "WHEAT"));

        change(() -> { db.fund("donor", POOL, "WHEAT", 20, limitedEngine.storageLimit(db, POOL, "WHEAT")); return null; });
        assertEquals(120, db.quantity(FUND, "WHEAT"));
        var full = assertThrows(IllegalArgumentException.class,
            () -> change(() -> { db.fund("donor", POOL, "WHEAT", 1, limitedEngine.storageLimit(db, POOL, "WHEAT")); return null; }));
        assertTrue(full.getMessage().contains("вже заповнений (120/120)"), full.getMessage());
        assertEquals(180, db.quantity("donor", "WHEAT"));

        // Personal offers must not exceed the hard cap either.
        db.rules(new OrderStore.Rules(128, 64, List.of(new OrderStore.Rank("Знайомий", 10, 0)), "EMERALD"));
        var personalRules = new OrderRotation.Personal(86400L, List.of(32), List.of(0), 0, 0L, "DIAMOND", List.of(), 100, List.of());
        change(() -> { db.resolve(db.prepare("p", "WHEAT", 10), true); return null; });
        // Give reputation so personal offers are unlocked.
        change(() -> { limitedEngine.tick(db); return null; });
        bring("p", 32);
        change(() -> { limitedEngine.tick(db); return null; });
        bring("p", 8);
        change(() -> { limitedEngine.tick(db); return null; });
        assertTrue(site().done(), "granary is complete");
        assertEquals(180, limitedEngine.storageLimit(db, POOL, "WHEAT"), "+50% bonus from finished granary");
        // Stage 1 (32 cobblestone) paid 16 wheat from the fund, leaving 104/180 wheat -> 76 free space.
        assertEquals(76, limitedEngine.room(db, POOL, "WHEAT").free());

        // With 104/180 wheat in stock, personal offers allow <=76 (e.g. 32), and once full (180/180) skip wheat.
        var offersWithRoom = limitedEngine.personalOffers(db, POOL, "p", personalRules);
        assertFalse(offersWithRoom.isEmpty());
        for (var offer : offersWithRoom) {
            if (offer.spec().itemKey().equals("WHEAT")) assertTrue(offer.spec().goal() <= 76);
        }

        change(() -> { db.fund("donor", POOL, "WHEAT", 76, limitedEngine.storageLimit(db, POOL, "WHEAT")); return null; });
        assertEquals(180, db.quantity(FUND, "WHEAT"));
        assertThrows(IllegalArgumentException.class,
            () -> change(() -> { db.fund("donor", POOL, "WHEAT", 1, limitedEngine.storageLimit(db, POOL, "WHEAT")); return null; }));
        var offersWhenFull = limitedEngine.personalOffers(db, POOL, "p", personalRules);
        assertTrue(offersWhenFull.stream().noneMatch(o -> o.spec().itemKey().equals("WHEAT")),
            "personal offers must skip items already at the hard storage limit");
    }

    @Test void defaultConfigDeclaresStorageCapacityLimits() throws Exception {
        String text = Files.readString(Path.of("src/main/resources/config.yml"));
        assertTrue(text.contains("storage:"));
        assertTrue(text.contains("default-cap: 512"));
        assertTrue(text.contains("COBBLESTONE: 512"));
        assertTrue(text.contains("OAK_LOG: 384"));
        assertTrue(text.contains("WHEAT: 384"));
        assertTrue(text.contains("SPRUCE_LOG: 256"));
        assertTrue(text.contains("SPRUCE_PLANKS: 256"));
        assertTrue(text.contains("place-blocks: true"));
    }

    /** Every building that the default config offers opens exactly one service. */
    @Test void eachBuildingOpensOneServiceInTheDefaultConfig() throws Exception {
        String text = Files.readString(Path.of("src/main/resources/config.yml")).replace("\r\n", "\n");
        int start = text.indexOf("    goods:\n");
        int end = text.indexOf("  values:\n", start);
        String goods = start > 0 && end > start ? text.substring(start, end) : text;
        for (String kind : List.of(Project.STOREHOUSE, Project.BAKERY))
            assertEquals(2, goods.split("requires-project: "+kind, -1).length, kind);
    }

    @Test void theStorehouseServiceOpensOnlyWhenTheStorehouseStands() throws Exception {
        var barrels = new Services.Good("barrels","Barrels",Map.of("OAK_LOG",1),0,"BARREL",2,60,Services.Voice.NONE,Project.STOREHOUSE);
        var services = new Services(0,null,List.of(barrels));
        var plan = project(0, Map.of("COBBLESTONE", 8));
        var engine = engine(plan, QUIET);
        tick(plan);
        assertFalse(db.read(() -> services.conditions(db,engine,POOL)).containsKey("barrels"), "an unfinished building opens nothing");
        var error = assertThrows(IllegalArgumentException.class, () -> change(() -> services.orderGood(db,engine,POOL,"p",barrels)));
        assertTrue(error.getMessage().contains("після завершення будівництва"));
        bring(card(),"a",8);
        tick(plan);
        assertTrue(site().done());
        assertTrue(db.read(() -> services.conditions(db,engine,POOL)).containsKey("barrels"));
        long before = db.quantity(FUND,"OAK_LOG");
        change(() -> services.orderGood(db,engine,POOL,"p",barrels));
        assertEquals(before-1, db.quantity(FUND,"OAK_LOG"));
    }

    @Test void tieAtSelectAfterFavoursStorehouse() throws Exception {
        var bakery = project(0, Map.of("COBBLESTONE", 8));
        var plan = new Project("Storehouse", 50, bakery.stages(), bakery, 6);
        tick(plan);
        assertNull(db.projectPriority(POOL));
        var bake = db.project(POOL, Project.BAKERY);
        bring(card(), "a", 3);
        bring(db.openProjectOrders(bake.id()).getFirst(), "b", 3);
        tick(plan);
        assertEquals(Project.STOREHOUSE, db.projectPriority(POOL));
        assertTrue(db.openProjectOrders(bake.id()).isEmpty());
        assertEquals(3, db.quantity(OrderStore.reserve(bake.id()), "COBBLESTONE"));
    }

    @Test void migratedVillageWithStorehouseUnderwayKeepsPriorityAndAddsBakeryNext() throws Exception {
        var gStages = project(50, Map.of("COBBLESTONE", 8), Map.of("OAK_LOG", 4));
        tick(gStages);
        bring(card(), "a", 8);
        tick(gStages);
        assertEquals(1, site().stage());
        // Now enable Bakery on an already-started village
        var bakery = project(0, Map.of("COBBLESTONE", 8));
        var plan = new Project("Storehouse", 50, gStages.stages(), bakery, 6);
        tick(plan);
        assertEquals(Project.STOREHOUSE, db.projectPriority(POOL));
        var bake = db.project(POOL, Project.BAKERY);
        assertNotNull(bake);
        assertTrue(db.openProjectOrders(bake.id()).isEmpty(), "bakery waits until storehouse finishes");
        bring(card(), "a", 4);
        tick(plan);
        assertTrue(site().done());
        tick(plan);
        assertFalse(db.openProjectOrders(bake.id()).isEmpty(), "bakery opens right after storehouse finishes");
    }

    @Test void bakeryPlaqueAndPlacedSitePersistIdempotentlyAcrossReopen() throws Exception {
        var bakery = project(0, Map.of("COBBLESTONE", 8));
        var plan = new Project("Storehouse", 50, bakery.stages(), bakery, 6);
        tick(plan);
        var bake = db.project(POOL, Project.BAKERY);
        assertNotNull(bake);
        assertEquals(Project.BAKERY, bake.kind());
        assertTrue(change(() -> db.bindPlaque(POOL, Project.BAKERY, "world;10;64;20")));
        var stale = db.stalePlaques();
        assertEquals(1, stale.size());
        assertEquals(Project.BAKERY, stale.getFirst().site().kind());
        change(() -> { db.plaqueDone(stale.getFirst(), true); return null; });
        assertTrue(db.stalePlaques().isEmpty());

        bring(db.openProjectOrders(bake.id()).getFirst(), "b", 8);
        tick(plan);
        assertTrue(db.project(POOL, Project.BAKERY).done());
        assertEquals(1, db.completedUnplacedProjects().size());
        assertEquals(new OrderStore.Unplaced(db.project(POOL, Project.BAKERY), null), db.completedUnplacedProjects().getFirst());

        change(() -> { db.recordPlacedSite(bake.id(), "world", 12, 65, 22, "PLACED"); return null; });
        at(DAY);
        assertTrue(db.completedUnplacedProjects().isEmpty());
        assertEquals(new OrderStore.PlacedSite(bake.id(), "world", 12, 65, 22, "PLACED"), db.placedSite(bake.id()));

        // NO_ROOM is final; an attempt that was cut short and the refusals of 0.3.8 are looked at again.
        for (String status : List.of("PLACING", "SKIPPED:no_safe_plot", "NO_ROOM", "PLACED")) {
            change(() -> { db.recordPlacedSite(bake.id(), "world", 40, 65, 22, status); return null; });
            boolean again = List.of("PLACING", "SKIPPED:no_safe_plot").contains(status);
            assertEquals(again ? List.of(new OrderStore.PlacedSite(bake.id(), "world", 40, 65, 22, status)) : List.of(),
                db.completedUnplacedProjects().stream().map(OrderStore.Unplaced::placed).toList(), status);
        }
    }

    private long count(String sql) throws Exception {
        try (var link=DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("orders.db")); var s=link.createStatement(); var r=s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }
}
