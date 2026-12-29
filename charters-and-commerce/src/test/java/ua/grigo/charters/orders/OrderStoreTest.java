package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.sql.*;
import java.time.*;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class OrderStoreTest {
    @TempDir Path dir;
    private OrderStore db;
    private final Instant start=Instant.parse("2026-12-22T00:00:00Z");
    @BeforeEach void setup() throws Exception { reopen(start); }
    @AfterEach void close() throws Exception { db.close(); }
    void reopen(Instant time) throws Exception {
        if(db!=null)db.close();
        db=new OrderStore(dir.resolve("orders.db"),Clock.fixed(time,ZoneOffset.UTC));
    }
    void deposit(String actor,String item,int n) throws Exception {
        var transfer=db.transaction(()->db.prepare(actor,item,n));
        db.transaction(()->{db.resolve(transfer,true);return null;});
    }
    long order(Spec.Kind kind,String target,int goal,int amount) throws Exception {
        deposit("admin","IRON",amount);
        return db.transaction(()->{
            db.fund("admin","village","IRON",amount);
            if (kind==Spec.Kind.DELIVER) db.seed("village",target,goal);
            return db.publish("village",new Spec("Test",kind,target,"","",goal,"IRON",amount,1));
        });
    }
    int progress(long id,String actor,Spec.Kind kind,int n) throws Exception {
        return db.transaction(()->db.contribute(id,actor,kind,n));
    }
    @Test void supplyConservesReserveAndRecordsSettlement() throws Exception {
        long id=order(Spec.Kind.SUPPLY,"WOOD",128,16);
        assertTrue(db.balances("fund/village").isEmpty());
        deposit("A","WOOD",80);deposit("B","WOOD",50);
        progress(id,"A",Spec.Kind.SUPPLY,80);
        assertThrows(IllegalArgumentException.class,()->progress(id,"B",Spec.Kind.SUPPLY,50));
        assertEquals(List.of("WOOD × 50"),db.balances("B"));
        reopen(start);
        assertEquals(80,db.board(0).getFirst().done());
        progress(id,"B",Spec.Kind.SUPPLY,48);
        assertEquals("COMPLETED",db.order(id).state());
        assertEquals(List.of("IRON × 10"),db.balances("A"));
        assertEquals(List.of("IRON × 6","WOOD × 2"),db.balances("B"));
        assertEquals(List.of("WOOD × 128"),db.balances("fund/village"));
        try(var conn=DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("orders.db"));var stmt=conn.createStatement();
            var rows=stmt.executeQuery("select actor,n,utc from ledger where settlement_id='village' and item='WOOD' order by id")){
            assertTrue(rows.next());assertEquals("A",rows.getString(1));assertEquals(80,rows.getInt(2));
            assertEquals(start.getEpochSecond(),rows.getLong(3));assertTrue(rows.next());assertEquals(48,rows.getInt(2));
            assertFalse(rows.next());
        }
        assertThrows(IllegalArgumentException.class,()->progress(id,"A",Spec.Kind.SUPPLY,1));
    }
    @Test void expiryAtExactDeadlineRefundsPoolAndUndeliveredCargo() throws Exception {
        long id=order(Spec.Kind.DELIVER,"STONE",64,8);
        db.transaction(()->{db.pickup(id,"A",64);return null;});
        assertThrows(IllegalArgumentException.class,()->progress(id,"B",Spec.Kind.DELIVER,1));
        progress(id,"A",Spec.Kind.DELIVER,16);
        reopen(start.plusSeconds(3600));
        assertThrows(IllegalArgumentException.class,()->progress(id,"A",Spec.Kind.DELIVER,1));
        db.transaction(()->{db.expire();db.expire();return null;});
        assertEquals("EXPIRED",db.order(id).state());
        assertEquals(List.of("IRON × 2"),db.balances("A"));
        assertEquals(List.of("IRON × 6","STONE × 64"),db.balances("fund/village"));
    }
    @Test void completedActionsCapAtGoalAndPayRoundedShares() throws Exception {
        for(var kind:List.of(Spec.Kind.CRAFT,Spec.Kind.HUNT,Spec.Kind.FISH)) {
            String target="TARGET";long id=order(kind,target,3,5);
            if (kind==Spec.Kind.CRAFT) {deposit("A"+kind,target,1);deposit("B"+kind,target,2);}
            progress(id,"A"+kind,kind,1);
            assertEquals(2,progress(id,"B"+kind,kind,kind==Spec.Kind.CRAFT?2:9));
            assertEquals(List.of("IRON × 2"),db.balances("A"+kind));
            assertEquals(List.of("IRON × 3"),db.balances("B"+kind));
        }
    }
    @Test void explorationCountsEachPlayerOnlyOnce() throws Exception {
        long id=order(Spec.Kind.EXPLORE,"minecraft:plains",2,2);
        progress(id,"A",Spec.Kind.EXPLORE,1);
        reopen(start);
        assertEquals(0,progress(id,"A",Spec.Kind.EXPLORE,1));
        progress(id,"B",Spec.Kind.EXPLORE,1);
        assertEquals("COMPLETED",db.order(id).state());
    }
    @Test void itemHuntAndFishRequireRealDeposits() throws Exception {
        for(var kind:List.of(Spec.Kind.HUNT,Spec.Kind.FISH)){
            long id=order(kind,"ITEM:COD",2,4);
            assertThrows(IllegalArgumentException.class,()->progress(id,"A",kind,1));
            deposit("A","COD",1);progress(id,"A",kind,1);
            db.transaction(()->{db.cancel(id);return null;});
            assertEquals("CANCELLED",db.order(id).state());
        }
        assertEquals(List.of("IRON × 4"),db.balances("A"));
    }
    @Test void publicationRequiresFullFundAndForeignFundIsIsolated() throws Exception {
        deposit("A","IRON",16);db.transaction(()->{db.fund("A","town","IRON",16);return null;});
        var spec=new Spec("test",Spec.Kind.SUPPLY,"WOOD","","",128,"IRON",16,1);
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->db.publish("other",spec)));
        assertTrue(db.board(0).isEmpty());
        db.transaction(()->db.publish("town",spec));
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->db.publish("town",spec)));
    }
    @Test void recoveryOnBothSidesOfInventorySaveIsIdempotent() throws Exception {
        var pending=db.transaction(()->db.prepare("A","IRON",10));
        reopen(start);
        assertEquals(pending,db.pending("A"));
        db.transaction(()->{db.resolve(pending,false);return null;});
        assertTrue(db.balances("A").isEmpty());
        deposit("A","IRON",12);
        var cancelled=db.transaction(()->db.prepare("A","IRON",-10));
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->db.prepare("A","IRON",-1)));
        db.transaction(()->{db.resolve(cancelled,false);db.resolve(cancelled,false);return null;});
        var withdrawn=db.transaction(()->db.prepare("A","IRON",-10));
        reopen(start);
        db.transaction(()->{db.resolve(withdrawn,true);db.resolve(withdrawn,true);return null;});
        assertEquals(List.of("IRON × 2"),db.balances("A"));
    }

    @Test void rotationReusesPlayerSuppliesAfterRestartAndPartialExpiry() throws Exception {
        var logs = new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",32,"COBBLESTONE",32,1);
        var wheat = new Spec("Wheat",Spec.Kind.SUPPLY,"WHEAT","","",16,"OAK_LOG",32,1);
        var stone = new Spec("Stone",Spec.Kind.SUPPLY,"COBBLESTONE","","",32,"WHEAT",16,1);
        var rotation = new OrderRotation("system",2,List.of(
            new OrderRotation.Candidate("logs",logs,128),
            new OrderRotation.Candidate("wheat",wheat,64),
            new OrderRotation.Candidate("stone",stone,128)));

        db.transaction(()->{new OrderEngine(rotation).refill(db,rotation.pool());return null;});
        assertTrue(db.board(0).isEmpty());
        deposit("admin","COBBLESTONE",32);
        db.transaction(()->{db.fund("admin","system","COBBLESTONE",32);new OrderEngine(rotation).refill(db,rotation.pool());return null;});
        var order = db.board(0).getFirst();
        assertEquals(logs, order.spec());
        reopen(start);
        db.transaction(()->{new OrderEngine(rotation).refill(db,rotation.pool());return null;});
        assertEquals(List.of(order),db.board(0));

        deposit("lumberjack","OAK_LOG",16);
        progress(order.id(),"lumberjack",Spec.Kind.SUPPLY,16);
        reopen(start.plusSeconds(3600));
        db.transaction(()->{db.expire();new OrderEngine(rotation).refill(db,rotation.pool());return null;});
        assertEquals(List.of("COBBLESTONE × 16"),db.balances("lumberjack"));
        var refreshed = db.board(0);
        assertEquals(2,refreshed.size());
        var wheatOrder = refreshed.stream().filter(o->o.spec().itemKey().equals("WHEAT")).findFirst().orElseThrow();
        assertEquals(8,wheatOrder.spec().goal());
        assertEquals(16,wheatOrder.spec().amount());
        deposit("farmer","WHEAT",8);
        progress(wheatOrder.id(),"farmer",Spec.Kind.SUPPLY,8);
        db.transaction(()->{new OrderEngine(rotation).refill(db,rotation.pool());return null;});
        var stoneOrder = db.board(0).stream().filter(o->o.spec().itemKey().equals("COBBLESTONE")).findFirst().orElseThrow();
        assertEquals(16,stoneOrder.spec().goal());
        deposit("miner","COBBLESTONE",16);
        progress(stoneOrder.id(),"miner",Spec.Kind.SUPPLY,16);
        assertEquals(List.of("WHEAT × 8"),db.balances("miner"));
        assertEquals(List.of("COBBLESTONE × 16"),db.balances("fund/system"));
    }

    @Test void boardFiltersByPoolWhenSpecified() throws Exception {
        deposit("admin","IRON",32);
        db.transaction(()->{
            db.fund("admin","village","IRON",16);
            db.fund("admin","system","IRON",16);
            db.publish("village",new Spec("Village",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"IRON",16,1));
            db.publish("system",new Spec("System",Spec.Kind.SUPPLY,"COBBLESTONE","","",16,"IRON",16,1));
            return null;
        });
        assertEquals(2,db.board(0,null).size());
        assertEquals(2,db.board(0,"").size());
        var village=db.board(0,"village");
        assertEquals(1,village.size());
        assertEquals("village",village.getFirst().pool());
        var system=db.board(0,"system");
        assertEquals(1,system.size());
        assertEquals("system",system.getFirst().pool());
        assertTrue(db.board(0,"other").isEmpty());
    }

    @Test void seedCreditsPoolAndFeedsRotation() throws Exception {
        var logs = new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",32,"COBBLESTONE",32,1);
        var rotation = new OrderRotation("system",1,List.of(new OrderRotation.Candidate("logs",logs,128)));
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->{db.seed("Bad Pool","COBBLESTONE",1);return null;}));
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->{db.seed("system","COBBLESTONE",0);return null;}));
        db.transaction(()->{
            db.seed("system","COBBLESTONE",32);
            new OrderEngine(rotation).refill(db,rotation.pool());
            return null;
        });
        assertEquals(1,db.board(0,"system").size());
        assertEquals("system",db.board(0,"system").getFirst().pool());
        assertTrue(db.balances("fund/system").isEmpty());
    }

    @Test void settlementRotationUsesLocalStockAndKeepsBoardsSeparate() throws Exception {
        var logs = new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",32,"COBBLESTONE",32,1);
        var stone = new Spec("Stone",Spec.Kind.SUPPLY,"COBBLESTONE","","",32,"OAK_LOG",32,1);
        var rotation = new OrderRotation("system",1,List.of(
            new OrderRotation.Candidate("logs",logs,64),new OrderRotation.Candidate("stone",stone,64)));
        deposit("A","COBBLESTONE",64);
        deposit("B","OAK_LOG",64);
        db.transaction(()->{
            db.registerSettlement("plains");
            db.registerSettlement("taiga");
            db.registerSettlement("empty");
            db.fund("A","plains","COBBLESTONE",64);
            db.fund("B","taiga","OAK_LOG",64);
            new OrderEngine(rotation).tick(db);
            return null;
        });
        var plains=db.board(0,"plains").getFirst();
        var taiga=db.board(0,"taiga").getFirst();
        assertEquals(logs,plains.spec());
        assertEquals(stone,taiga.spec());
        assertTrue(db.board(0,"empty").isEmpty());
        assertTrue(db.board(0,"system").isEmpty());
        deposit("B","OAK_LOG",32);
        progress(plains.id(),"B",Spec.Kind.SUPPLY,32);
        reopen(start);
        db.transaction(()->{new OrderEngine(rotation).tick(db);return null;});
        assertEquals(List.of(taiga),db.board(0,"taiga"));
        assertEquals(stone,db.board(0,"plains").getFirst().spec());
        assertEquals(List.of("COBBLESTONE × 32"),db.balances("fund/plains"));
    }

    @Test void starterGrantIsAtomicAndSurvivesRepeatedVisitsAndRestart() throws Exception {
        var stock=java.util.Map.of("WHEAT",16,"OAK_LOG",4);
        var template=new Spec("Stone",Spec.Kind.SUPPLY,"COBBLESTONE","","",32,"WHEAT",16,1);
        var rotation=new OrderRotation("system",2,List.of(new OrderRotation.Candidate("stone",template,128)));
        db.transaction(()->{db.registerSettlement("plains");return null;});
        assertThrows(IllegalStateException.class,()->db.transaction(()->{
            assertTrue(db.grantVillageStock("plains",stock));
            new OrderEngine(rotation).refill(db,"plains");
            throw new IllegalStateException("rollback");
        }));
        assertTrue(db.balances("fund/plains").isEmpty());
        db.transaction(()->{
            assertTrue(db.grantVillageStock("plains",stock));
            new OrderEngine(rotation).refill(db,"plains");
            assertFalse(db.grantVillageStock("plains",stock));
            return null;
        });
        var order=db.board(0,"plains").getFirst();
        reopen(start);
        db.transaction(()->{
            assertFalse(db.grantVillageStock("plains",java.util.Map.of("COBBLESTONE",32)));
            return null;
        });
        assertEquals(List.of(order),db.board(0,"plains"));
        assertEquals(List.of("OAK_LOG × 4"),db.balances("fund/plains"));
    }

    @Test void shareIsPaidAtOnceAndNeverTwice() throws Exception {
        long id=order(Spec.Kind.SUPPLY,"WOOD",32,16);
        deposit("A","WOOD",8);deposit("B","WOOD",24);
        progress(id,"A",Spec.Kind.SUPPLY,8);
        assertEquals(List.of("IRON × 4"),db.balances("A"));
        progress(id,"B",Spec.Kind.SUPPLY,24);
        assertEquals(List.of("IRON × 4"),db.balances("A"));
        assertEquals(List.of("IRON × 12"),db.balances("B"));
    }
    @Test void contributionThatEarnsNothingIsRefusedUnlessItClosesTheOrder() throws Exception {
        long id=order(Spec.Kind.SUPPLY,"WOOD",32,16);
        deposit("A","WOOD",31);deposit("B","WOOD",1);
        assertThrows(IllegalArgumentException.class,()->progress(id,"A",Spec.Kind.SUPPLY,1));
        assertEquals(List.of("WOOD × 31"),db.balances("A"));
        progress(id,"A",Spec.Kind.SUPPLY,31);
        progress(id,"B",Spec.Kind.SUPPLY,1);
        assertEquals("COMPLETED",db.order(id).state());
    }
    @Test void closingLeavesOneNoticePerContributorWithTheWholeReward() throws Exception {
        long id=order(Spec.Kind.SUPPLY,"WOOD",32,16);
        deposit("A","WOOD",8);
        progress(id,"A",Spec.Kind.SUPPLY,8);
        assertTrue(db.transaction(()->db.takeNotices("A")).isEmpty());
        db.transaction(()->{db.cancel(id);return null;});
        var notices=db.transaction(()->db.takeNotices("A"));
        assertEquals(1,notices.size());
        assertEquals(4,notices.getFirst().reward());
        assertEquals("CANCELLED",notices.getFirst().order().state());
        assertTrue(db.transaction(()->db.takeNotices("A")).isEmpty());
    }

    @Test void villageIncomeComesOncePerPeriodAndStopsAtTheCap() throws Exception {
        var income=new OrderRotation.Income(86400,java.util.Map.of("WHEAT",new OrderRotation.Stock(8,12)));
        db.transaction(()->{db.registerSettlement("plains");db.income("plains",income);return null;});
        assertTrue(db.balances("fund/plains").isEmpty());
        reopen(start.plusSeconds(86400*10));
        db.transaction(()->{db.income("plains",income);db.income("plains",income);return null;});
        assertEquals(List.of("WHEAT × 8"),db.balances("fund/plains"));
        reopen(start.plusSeconds(86400*11));
        db.transaction(()->{db.income("plains",income);return null;});
        assertEquals(List.of("WHEAT × 12"),db.balances("fund/plains"));
    }

    @Test void untouchedCardMakesWayButStartedOrIrreplaceableOnesStay() throws Exception {
        var logs=new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",60,48);
        var wheat=new Spec("Wheat",Spec.Kind.SUPPLY,"WHEAT","","",24,"OAK_LOG",20,48);
        var rotation=new OrderRotation("system",1,List.of(new OrderRotation.Candidate("logs",logs,128),
            new OrderRotation.Candidate("wheat",wheat,64)),new OrderRotation.Income(0,java.util.Map.of()),6*3600);
        db.transaction(()->{db.seed("system","COBBLESTONE",60);new OrderEngine(rotation).refill(db,rotation.pool());return null;});
        var first=db.board(0).getFirst();
        reopen(start.plusSeconds(6*3600));
        db.transaction(()->{new OrderEngine(rotation).refill(db,rotation.pool());return null;});
        assertEquals(List.of(first),db.board(0),"nothing else is affordable");
        db.transaction(()->{db.seed("system","OAK_LOG",20);new OrderEngine(rotation).refill(db,rotation.pool());return null;});
        var second=db.board(0).getFirst();
        assertEquals("WHEAT",second.spec().itemKey());
        assertEquals("CANCELLED",db.order(first.id()).state());
        assertEquals(List.of("COBBLESTONE × 60"),db.balances("fund/system"));
        deposit("A","WHEAT",6);
        progress(second.id(),"A",Spec.Kind.SUPPLY,6);
        reopen(start.plusSeconds(20*3600));
        db.transaction(()->{new OrderEngine(rotation).refill(db,rotation.pool());return null;});
        assertEquals(second.id(),db.board(0).getFirst().id());
    }

    @Test void dailyLimitGrowsWithRankAndEachRankGiftIsPaidOnce() throws Exception {
        db.rules(new OrderStore.Rules(10,5,List.of(new OrderStore.Rank("Friend",8,2)),"EMERALD"));
        long id=order(Spec.Kind.SUPPLY,"WOOD",100,100);
        deposit("A","WOOD",40);
        progress(id,"A",Spec.Kind.SUPPLY,8);
        assertEquals(List.of("EMERALD × 2","IRON × 8","WOOD × 32"),db.balances("A"));
        assertEquals(7,db.allowance("village","A"));
        assertThrows(IllegalArgumentException.class,()->progress(id,"A",Spec.Kind.SUPPLY,8));
        progress(id,"A",Spec.Kind.SUPPLY,7);
        assertEquals(0,db.allowance("village","A"));
        assertEquals(10,db.allowance("village","B"));
        assertEquals(10,db.allowance("other","B"));
        reopen(start.plusSeconds(1800));
        db.rules(new OrderStore.Rules(10,5,List.of(new OrderStore.Rank("Friend",8,2)),"EMERALD"));
        assertEquals(List.of("EMERALD × 2","IRON × 15","WOOD × 25"),db.balances("A"));
        assertEquals("Friend",db.standing("village","A").rank().name());
    }

    @Test void cargoIsCappedExpiresAndCanBeTakenOffTheRoad() throws Exception {
        db.delivery(30,50);
        long id=db.transaction(()->{
            db.seed("village","STONE",64);
            db.seed("village","IRON",8);
            return db.publish("village",new Spec("Team",Spec.Kind.DELIVER,"STONE","","",64,"IRON",8,1,true));
        });
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->{db.pickup(id,"A",33);return null;}));
        db.transaction(()->{db.pickup(id,"A",32);return null;});
        reopen(start.plusSeconds(1800));
        db.delivery(30,50);
        assertEquals(1,db.transaction(db::expireCargo).size());
        assertTrue(db.balances("A").isEmpty());
        db.transaction(()->{db.pickup(id,"A",32);return null;});
        assertEquals(32,db.transaction(()->db.takeCargo("A",false)).getFirst().n());
        assertTrue(db.balances("A").isEmpty());
        assertTrue(db.transaction(()->db.takeCargo("A",true)).isEmpty());
        db.transaction(()->{db.pickup(id,"A",32);return null;});
        progress(id,"A",Spec.Kind.DELIVER,32);
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->{db.pickup(id,"A",1);return null;}));
        db.transaction(()->{db.pickup(id,"B",32);return null;});
        progress(id,"B",Spec.Kind.DELIVER,32);
        assertEquals(List.of("IRON × 4"),db.balances("A"));
        assertEquals(List.of("IRON × 4"),db.balances("B"));
        assertEquals(List.of("STONE × 64"),db.balances("fund/village"));
    }

    @Test void personalRequestsAreHiddenFromOthersAndSpecialOnesPayExtra() throws Exception {
        var rules=new OrderStore.Rules(0,0,List.of(new OrderStore.Rank("Known",8,0),new OrderStore.Rank("Friend",16,0)),"EMERALD");
        var logs=new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",44,48);
        var rotation=new OrderRotation("system",1,List.of(new OrderRotation.Candidate("logs",logs,128)));
        var specialItems=List.of(new OrderRotation.SpecialItem("Залізо для майстерні","IRON_INGOT",16));
        var personal=new OrderRotation.Personal(86400,List.of(8,16),List.of(5,10),2,604800,"DIAMOND",List.of(0,1),40,specialItems);
        db.rules(rules);
        db.transaction(()->{db.seed("v-village","COBBLESTONE",200);return null;});
        assertTrue(new OrderEngine(rotation).personalOffers(db,"system","A",personal).isEmpty(),"system never offers personal quests");
        assertTrue(new OrderEngine(rotation).personalOffers(db,"village","A",personal).isEmpty(),"non v-* pool never offers personal quests");
        assertTrue(new OrderEngine(rotation).personalOffers(db,"v-village","A",personal).isEmpty());
        assertTrue(db.personal("v-village","A").isEmpty(),"a stranger gets nothing");

        deposit("admin","IRON",16);
        long id=db.transaction(()->{
            db.fund("admin","v-village","IRON",16);
            return db.publish("v-village",new Spec("Test",Spec.Kind.SUPPLY,"WOOD","","",16,"IRON",16,1));
        });
        deposit("A","WOOD",16);
        progress(id,"A",Spec.Kind.SUPPLY,16);
        assertTrue(new OrderEngine(rotation).personalOffers(db,"system","A",personal).isEmpty());
        var offers=new OrderEngine(rotation).personalOffers(db,"v-village","A",personal);
        assertEquals(2,offers.size());
        assertEquals("IRON_INGOT",offers.get(1).spec().itemKey(),"special request must not use cobblestone");
        assertEquals(16,offers.get(1).spec().goal());
        assertEquals(1,offers.get(1).spec().amount());
        assertTrue(db.personal("v-village","A").isEmpty());
        assertEquals(200,db.quantity(OrderStore.fund("v-village"),"COBBLESTONE"));
        db.transaction(()->{
            for(var offer:offers) assertNotNull(new OrderEngine(rotation).acceptPersonal(db,"v-village","A",personal,offer));
            assertNull(new OrderEngine(rotation).acceptPersonal(db,"v-village","A",personal,offers.getFirst()));
            assertEquals(32,db.personalBudget("v-village","COBBLESTONE",40));
            return null;
        });
        var own=db.personal("v-village","A");
        assertEquals(2,own.size());
        assertTrue(db.board(0,"v-village").isEmpty());
        var ordinary=own.get(0);var special=own.get(1);
        assertEquals(16,ordinary.spec().goal());
        assertEquals(48,ordinary.spec().amount());
        assertEquals(List.of("COBBLESTONE × 152","WOOD × 16"),db.balances("fund/v-village"));
        deposit("B","IRON_INGOT",16);
        assertThrows(IllegalArgumentException.class,()->progress(special.id(),"B",Spec.Kind.SUPPLY,16));

        deposit("A","IRON_INGOT",16);
        long before=db.reputation("v-village","A");
        progress(special.id(),"A",Spec.Kind.SUPPLY,16);
        assertEquals(before+32,db.reputation("v-village","A"));
        assertEquals(List.of("DIAMOND × 1","IRON × 16"),db.balances("A"));
        assertEquals(List.of("COBBLESTONE × 152","IRON_INGOT × 16","WOOD × 16"),db.balances("fund/v-village"));
        assertTrue(new OrderEngine(rotation).personalOffers(db,"v-village","A",personal).isEmpty());
        assertEquals(List.of(ordinary),db.personal("v-village","A"));
    }

    @Test void quickHandInQuoteChangesWithStockAndMatchesClosingRounding() throws Exception {
        long id=order(Spec.Kind.SUPPLY,"WOOD",4,3);
        deposit("A","WOOD",2);
        deposit("B","WOOD",2);
        var before=db.quoteHandIn(id,"A",3);
        assertEquals(new OrderStore.HandInQuote(3,2),before);
        progress(id,"B",Spec.Kind.SUPPLY,2);
        var revised=db.quoteHandIn(id,"A",3);
        assertEquals(new OrderStore.HandInQuote(2,2),revised);
        assertNotEquals(before,revised);
        progress(id,"A",Spec.Kind.SUPPLY,revised.quantity());
        assertEquals(revised.reward(),db.paid(id,"A"));
    }

    @Test void oldChunkPoolMovesIntoTheVillagePoolOnce() throws Exception {
        var stock=java.util.Map.of("COBBLESTONE",32);
        db.transaction(()->{db.registerSettlement("old");db.grantVillageStock("old",stock);return null;});
        long id=db.transaction(()->db.publish("old",new Spec("T",Spec.Kind.SUPPLY,"WOOD","","",16,"COBBLESTONE",16,1)));
        deposit("A","WOOD",8);
        progress(id,"A",Spec.Kind.SUPPLY,8);
        db.transaction(()->{db.adoptPool("old","village");db.adoptPool("old","village");return null;});
        assertEquals("village",db.order(id).pool());
        assertEquals(8,db.reputation("village","A"));
        assertEquals(List.of("COBBLESTONE × 16","WOOD × 8"),db.balances("fund/village"));
        assertTrue(db.balances("fund/old").isEmpty());
        assertFalse(db.transaction(()->db.grantVillageStock("village",stock)),"no second starter stock");
    }
    @org.junit.jupiter.api.Test void arrowFollowsTheWayThePlayerFaces() {
        // Yaw 0 looks south (+z); east (+x) is then on the left.
        org.junit.jupiter.api.Assertions.assertEquals('↑',Templates.Point.arrow(0,10,0));
        org.junit.jupiter.api.Assertions.assertEquals('←',Templates.Point.arrow(10,0,0));
        org.junit.jupiter.api.Assertions.assertEquals('→',Templates.Point.arrow(-10,0,0));
        org.junit.jupiter.api.Assertions.assertEquals('↓',Templates.Point.arrow(0,10,180));
        org.junit.jupiter.api.Assertions.assertEquals('↑',Templates.Point.arrow(10,0,-90));
    }

    @Test void poolSummariesListsSettlementsOrdersAndStock() throws Exception {
        db.transaction(() -> {
            db.registerSettlement("plains");
            db.seed("plains", "OAK_LOG", 5);
            db.seed("bank", "WHEAT", 12);
            db.seed("village", "IRON", 16);
            db.publish("village", new Spec("Public", Spec.Kind.SUPPLY, "WOOD", "", "", 16, "IRON", 8, 1));
            db.publishPersonal("village", "A", false, new Spec("Personal", Spec.Kind.SUPPLY, "WOOD", "", "", 8, "IRON", 8, 1));
            return null;
        });
        var summaries = db.poolSummaries("system");
        assertEquals(List.of("bank", "plains", "system", "village"), summaries.stream().map(OrderStore.PoolSummary::pool).toList());
        var bank = summaries.get(0);
        assertFalse(bank.settlement());
        assertEquals(0, bank.openOrders());
        assertEquals(List.of(new OrderStore.Balance("WHEAT", 12)), bank.stock());
        var plains = summaries.get(1);
        assertTrue(plains.settlement());
        assertEquals(0, plains.openOrders());
        assertEquals(List.of(new OrderStore.Balance("OAK_LOG", 5)), plains.stock());
        var system = summaries.get(2);
        assertFalse(system.settlement());
        assertTrue(system.stock().isEmpty());
        var village = summaries.get(3);
        assertFalse(village.settlement());
        assertEquals(1, village.openOrders());
        assertEquals(1, village.openPersonal());
        assertTrue(village.stock().isEmpty());
        assertEquals(2, db.openOrdersInPool("village").size());
        assertTrue(db.openOrdersInPool("plains").isEmpty());
    }

    @Test void activityOrdersDoNotConsumeItemDailyAllowance() throws Exception {
        db.rules(new OrderStore.Rules(20, 0, List.of(), "EMERALD"));
        long hunt = order(Spec.Kind.HUNT, "ZOMBIE", 10, 5);
        long fish = order(Spec.Kind.FISH, "COD", 10, 5);
        long explore = order(Spec.Kind.EXPLORE, "minecraft:plains", 2, 2);
        long supply = order(Spec.Kind.SUPPLY, "OAK_LOG", 20, 10);
        long itemHunt = order(Spec.Kind.HUNT, "ITEM:ROTTEN_FLESH", 10, 5);
        progress(hunt, "A", Spec.Kind.HUNT, 10);
        progress(fish, "A", Spec.Kind.FISH, 10);
        progress(explore, "A", Spec.Kind.EXPLORE, 1);
        assertEquals(20, db.allowance("village", "A"), "activity orders must not spend item allowance");
        assertEquals(82, db.reputation("village", "A"), "weighted reputation: 10*3 + 10*2 + 1*32 = 82");
        deposit("A", "OAK_LOG", 5);
        progress(supply, "A", Spec.Kind.SUPPLY, 5);
        assertEquals(15, db.allowance("village", "A"));
        deposit("A", "ROTTEN_FLESH", 4);
        progress(itemHunt, "A", Spec.Kind.HUNT, 4);
        assertEquals(11, db.allowance("village", "A"));
    }

    @Test void readHelperAndHasNoticesWorkWithoutWriteTransaction() throws Exception {
        long id = order(Spec.Kind.SUPPLY, "WOOD", 16, 8);
        assertFalse(db.read(() -> db.hasNotices("A")));
        deposit("A", "WOOD", 8);
        progress(id, "A", Spec.Kind.SUPPLY, 8);
        assertFalse(db.read(() -> db.hasNotices("A")));
        db.transaction(() -> { db.cancel(id); return null; });
        assertTrue(db.read(() -> db.hasNotices("A")));
        assertEquals(1, db.transaction(() -> db.takeNotices("A")).size());
        assertFalse(db.read(() -> db.hasNotices("A")));
    }

    @Test void haulAndExploreAntiShortcutRules() {
        assertTrue(OrderStore.breaksHaul("NETHER_PORTAL", true, 1));
        assertTrue(OrderStore.breaksHaul("END_PORTAL", true, 1));
        assertTrue(OrderStore.breaksHaul("END_GATEWAY", true, 1));
        assertTrue(OrderStore.breaksHaul("CHORUS_FRUIT", true, 1));
        assertTrue(OrderStore.breaksHaul("CONSUMABLE_EFFECT", true, 1));
        assertTrue(OrderStore.breaksHaul("ENDER_PEARL", true, 100));
        assertTrue(OrderStore.breaksHaul("COMMAND", false, 0));
        assertTrue(OrderStore.breaksHaul("COMMAND", true, 32 * 32));
        assertFalse(OrderStore.breaksHaul("PLUGIN", true, 5 * 5));

        assertFalse(OrderStore.hasWalkedEnough("adventure", 0, 64, 0, "adventure_nether", 500, 64, 500, 128));
        assertFalse(OrderStore.hasWalkedEnough("adventure", 0, 64, 0, "adventure", 100, 64, 0, 128));
        assertTrue(OrderStore.hasWalkedEnough("adventure", 0, 64, 0, "adventure", 128, 64, 0, 128));
    }

    @Test void rotationRatesPreventCircularArbitrage() {
        double loop = (44.0 / 16.0) * (16.0 / 32.0) * (15.0 / 24.0);
        assertTrue(loop < 1.0, "loop product must be < 1.0, got " + loop);
        assertTrue(loop * 1.15 < 1.0, "loop product even with max +15% bonus must be < 1.0");
    }

    @Test void deliveryPickupRespectsDestinationDailyAllowance() throws Exception {
        db.rules(new OrderStore.Rules(10, 0, List.of(), "EMERALD"));
        long id = order(Spec.Kind.DELIVER, "STONE", 64, 16);
        assertEquals(10, db.loadable(db.order(id), "A"));
        assertThrows(IllegalArgumentException.class, () -> db.transaction(() -> { db.pickup(id, "A", 11); return null; }));
        db.transaction(() -> { db.pickup(id, "A", 6); return null; });
        assertEquals(4, db.deliveryAllowance("village", "A"));
        assertThrows(IllegalArgumentException.class, () -> db.transaction(() -> { db.pickup(id, "A", 5); return null; }));
        db.transaction(() -> { db.pickup(id, "A", 4); return null; });
        assertEquals(0, db.deliveryAllowance("village", "A"));
    }

    @Test void reputationWeightsRewardActivitiesAndDiscourageCobbleFarming() throws Exception {
        long cobble = order(Spec.Kind.SUPPLY, "COBBLESTONE", 32, 8);
        long logs = order(Spec.Kind.SUPPLY, "OAK_LOG", 16, 8);
        long craft = order(Spec.Kind.CRAFT, "STONE_PICKAXE", 8, 8);
        long explore = order(Spec.Kind.EXPLORE, "minecraft:plains", 2, 2);
        long hunt = order(Spec.Kind.HUNT, "ZOMBIE", 12, 8);
        long fish = order(Spec.Kind.FISH, "COD", 16, 8);
        long deliver = order(Spec.Kind.DELIVER, "STONE", 10, 8);

        deposit("A", "COBBLESTONE", 32);
        progress(cobble, "A", Spec.Kind.SUPPLY, 32);
        assertEquals(16, db.reputation("village", "A"));

        deposit("A", "OAK_LOG", 16);
        progress(logs, "A", Spec.Kind.SUPPLY, 16);
        assertEquals(32, db.reputation("village", "A"));

        deposit("A", "STONE_PICKAXE", 8);
        progress(craft, "A", Spec.Kind.CRAFT, 8);
        assertEquals(64, db.reputation("village", "A"));

        progress(explore, "A", Spec.Kind.EXPLORE, 1);
        assertEquals(96, db.reputation("village", "A"));

        progress(hunt, "A", Spec.Kind.HUNT, 12);
        assertEquals(132, db.reputation("village", "A"));

        progress(fish, "A", Spec.Kind.FISH, 16);
        assertEquals(164, db.reputation("village", "A"));

        db.transaction(() -> { db.pickup(deliver, "A", 10); return null; });
        progress(deliver, "A", Spec.Kind.DELIVER, 10);
        assertEquals(184, db.reputation("village", "A"));
    }

    @Test void villageLabelDecodesDistinctCompassNames() {
        assertEquals("Село · Центр", OrderStore.villageLabel("v-ee50ffb0845742d5bffce18ef7650f98_-6_-6"));
        assertEquals("Село · Зх (-830, 80)", OrderStore.villageLabel("v-ee50ffb0845742d5bffce18ef7650f98_-1j_2"));
        assertEquals("Село · Пн (-50, -180)", OrderStore.villageLabel("v-ee50ffb0845742d5bffce18ef7650f98_-6_-e"));
        assertEquals("Сільські замовлення", OrderStore.villageLabel("v-bad"));
    }

    private static VillageLife life(List<VillageLife.Mood> seasons) {
        var raid=new VillageLife.Mood("Raid","walls",Map.of("COBBLESTONE",200));
        return new VillageLife(86400,seasons,0,List.of(),raid,3600,75,150,80,50,Map.of("OAK_LOG","logs"));
    }
    private static OrderRotation living(VillageLife life,OrderRotation.Candidate... candidates) {
        return new OrderRotation("system",1,List.of(candidates),new OrderRotation.Income(0,Map.of()),0,life);
    }

    @Test void urgentNeedGrowsTheBatchWithoutImprovingTheRate() throws Exception {
        var logs=new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",44,48);
        var rotation=living(life(List.of()),new OrderRotation.Candidate("logs",logs,128));
        db.transaction(()->{db.seed("system","COBBLESTONE",200);new OrderEngine(rotation).refill(db,rotation.pool());return null;});
        var card=db.board(0).getFirst();
        assertEquals(24,card.spec().goal());
        assertEquals(66,card.spec().amount());
        assertEquals(24,card.spec().hours());
        assertEquals(new OrderStore.Story("logs",true),db.stories(List.of(card)).get(card.id()));
    }

    @Test void aFilledStoreLowersThePriceAndASeasonRaisesItAgain() throws Exception {
        var logs=new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",44,48);
        var candidate=new OrderRotation.Candidate("logs",logs,128);
        db.transaction(()->{db.seed("system","COBBLESTONE",200);db.seed("system","OAK_LOG",128);return null;});
        db.transaction(()->{new OrderEngine(living(life(List.of()),candidate)).refill(db,"system");return null;});
        var full=db.board(0).getFirst();
        assertEquals(35,full.spec().amount());
        db.transaction(()->{db.cancel(full.id());return null;});
        var winter=new VillageLife.Mood("Winter","frost",Map.of("OAK_LOG",800));
        db.transaction(()->{new OrderEngine(living(life(List.of(winter)),candidate)).refill(db,"system");return null;});
        var cold=db.board(0).getFirst();
        assertEquals(66,cold.spec().amount());
        assertEquals("frost",db.stories(List.of(cold)).get(cold.id()).line());
    }

    @Test void raidReplacesUntouchedCardsAndPassesWithTime() throws Exception {
        var logs=new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"WHEAT",16,48);
        var stone=new Spec("Stone",Spec.Kind.SUPPLY,"COBBLESTONE","","",16,"WHEAT",16,48);
        var rotation=living(life(List.of()),new OrderRotation.Candidate("logs",logs,64),
            new OrderRotation.Candidate("stone",stone,64));
        db.transaction(()->{db.seed("system","WHEAT",100);db.seed("system","COBBLESTONE",32);new OrderEngine(rotation).refill(db,rotation.pool());return null;});
        assertEquals("OAK_LOG",db.board(0).getFirst().spec().target());
        db.transaction(()->{db.seed("system","OAK_LOG",32);new OrderEngine(rotation).afterRaid(db,"system");return null;});
        assertEquals("COBBLESTONE",db.board(0).getFirst().spec().target());
        assertTrue(db.raided("system"));
        reopen(start.plusSeconds(3600));
        assertFalse(db.raided("system"));
    }

    @Test void surplusIsUsedUpButNeverBelowDemand() throws Exception {
        db.transaction(()->{db.seed("system","WHEAT",100);db.consume("system","WHEAT",64,50);return null;});
        assertEquals(82,db.quantity(OrderStore.fund("system"),"WHEAT"));
        db.transaction(()->{db.consume("system","WHEAT",200,50);return null;});
        assertEquals(82,db.quantity(OrderStore.fund("system"),"WHEAT"));
    }

    private static OrderEngine adaptive(OrderRotation.Candidate... candidates) {
        return new OrderEngine(new OrderRotation("system",1,List.of(candidates)),
            new OrderEngine.Tuning(4,20,60,160,86400,2,3));
    }

    @Test void filledCardsGrowTheNextOneAndIgnoredOnesShrinkIt() throws Exception {
        var logs=new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",20,"COBBLESTONE",40,48);
        var engine=adaptive(new OrderRotation.Candidate("logs",logs,500));
        db.transaction(()->{db.seed("system","COBBLESTONE",500);engine.refill(db,"system");return null;});
        var first=db.board(0).getFirst();
        deposit("A","OAK_LOG",20);
        db.transaction(()->{db.contribute(first.id(),"A",Spec.Kind.SUPPLY,20);engine.refill(db,"system");return null;});
        var bigger=db.board(0).getFirst();
        assertEquals(24,bigger.spec().goal());
        assertEquals(48,bigger.spec().amount());
        db.transaction(()->{db.cancel(bigger.id());engine.refill(db,"system");return null;});
        assertEquals(20,db.board(0).getFirst().spec().goal());
        db.transaction(()->{db.cancel(db.board(0).getFirst().id());engine.refill(db,"system");return null;});
        assertEquals(16,db.board(0).getFirst().spec().goal());
    }

    @Test void moreWorkersOpenMoreCards() throws Exception {
        var logs=new Spec("Logs",Spec.Kind.SUPPLY,"OAK_LOG","","",32,"WHEAT",32,48);
        var stone=new Spec("Stone",Spec.Kind.SUPPLY,"COBBLESTONE","","",32,"WHEAT",32,48);
        var engine=adaptive(new OrderRotation.Candidate("logs",logs,64),new OrderRotation.Candidate("stone",stone,64));
        db.transaction(()->{db.seed("system","WHEAT",200);engine.refill(db,"system");return null;});
        assertEquals(1,db.board(0).size());
        var card=db.board(0).getFirst();
        for (var actor : List.of("A","B","C")) {
            deposit(actor,card.spec().target(),4);
            db.transaction(()->db.contribute(card.id(),actor,Spec.Kind.SUPPLY,4));
        }
        db.transaction(()->{engine.refill(db,"system");return null;});
        assertEquals(3,db.read(()->engine.observe(db,"system")).workers());
        assertEquals(2,db.board(0).size());
    }
}
