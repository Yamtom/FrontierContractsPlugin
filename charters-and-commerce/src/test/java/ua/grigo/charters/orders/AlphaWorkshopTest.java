package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class AlphaWorkshopTest {
    private static final String POOL="v-taiga", FUND=OrderStore.fund(POOL);
    private static final String LOG="SPRUCE_LOG", PLANK="SPRUCE_PLANKS", STONE="COBBLESTONE";
    private static final Instant START=Instant.parse("2026-12-22T12:00:00Z");
    private static final Spec BASE=new Spec("Хліб",Spec.Kind.SUPPLY,"BREAD","","",8,"WHEAT",4,48,
        false,"  Для\n  сільської\tпекарні  ");
    private static OrderRotation rotation(long seconds) {
        return new OrderRotation("system",2,List.of(new OrderRotation.Candidate("bread",BASE,64)),
            new OrderRotation.Income(0,Map.of()),0,seconds);
    }
    @TempDir Path dir;
    private OrderStore db;
    private final OrderRotation enabled=rotation(300);

    @BeforeEach void open() throws Exception { reopen(0); }
    @AfterEach void close() throws Exception { db.close(); }
    private void reopen(long seconds) throws Exception {
        if (db!=null) db.close();
        db=new OrderStore(dir.resolve("orders.db"),Clock.fixed(START.plusSeconds(seconds),ZoneOffset.UTC));
    }
    private void village(int stone,int logs) throws Exception {
        db.transaction(()->{
            db.registerVillageTrade(POOL,VillageTrade.TAIGA);
            if (stone>0) db.seed(POOL,STONE,stone);
            if (logs>0) db.seed(POOL,LOG,logs);
            return null;
        });
    }
    private void refresh(OrderRotation rotation) throws Exception {
        db.transaction(()->{db.expire();new OrderEngine(rotation).tick(db);return null;});
    }
    private void supply(long id,String player,int count) throws Exception {
        db.transaction(()->{
            String item=db.order(id).spec().itemKey();
            db.resolve(db.prepare(player,item,count),true);
            db.contribute(id,player,Spec.Kind.SUPPLY,count);
            return null;
        });
    }

    @Test void optionalReasonIsOneShortLineIncludingForScaledAndPersonalCards() throws Exception {
        assertEquals("",Spec.shortReason("  \n\t"));
        assertEquals("",Spec.shortReason(null));
        assertEquals("Для сільської пекарні",BASE.reason());
        assertEquals("а".repeat(46)+"🌲…",Spec.shortReason("а".repeat(46)+"🌲ще"));
        village(0,0);
        db.transaction(()->{db.seed(POOL,"WHEAT",2);return null;});
        refresh(enabled);
        var card=db.board(0,POOL).getFirst();
        assertEquals(4,card.spec().goal());
        assertEquals(BASE.reason(),card.spec().reason());
        supply(card.id(),"a",4);
        db.rules(new OrderStore.Rules(0,0,List.of(new OrderStore.Rank("Друг",1,0)),"EMERALD"));
        db.transaction(()->{db.seed(POOL,"WHEAT",20);return null;});
        var rules=new OrderRotation.Personal(3600,List.of(8),List.of(0),1,3600,"DIAMOND",List.of(1),50,
            List.of(new OrderRotation.SpecialItem("Скло","GLASS",8,"Вікна для школи")));
        var offers=new OrderEngine(enabled).personalOffers(db,POOL,"a",rules);
        assertEquals(BASE.reason(),offers.getFirst().spec().reason());
        assertEquals("Вікна для школи",offers.getLast().spec().reason());
        for (var offer:offers) db.transaction(()->new OrderEngine(enabled).acceptPersonal(db,POOL,"a",rules,offer));
        reopen(10);
        assertEquals(offers.stream().map(OrderEngine.Offer::spec).toList(),
            db.personal(POOL,"a").stream().map(OrderStore.Order::spec).toList());
    }

    @Test void versionThreeCardsKeepTheirProgressReserveAndEmptyReason() throws Exception {
        village(12,0);
        refresh(enabled);
        var card=db.board(0,POOL).getFirst();
        supply(card.id(),"a",1);
        db.close();
        try (var legacy=DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("orders.db"));
             var sql=legacy.createStatement()) {
            sql.execute("ALTER TABLE orders DROP COLUMN reason");
            sql.execute("DROP TABLE IF EXISTS workshop_notices");
            sql.execute("DROP TABLE IF EXISTS workshop_contributors");
            sql.execute("DROP TABLE workshop_batches");
            sql.execute("PRAGMA user_version=3");
        }
        reopen(1);
        assertEquals("",db.order(card.id()).spec().reason());
        assertEquals(1,db.order(card.id()).done());
        assertEquals(3,db.paid(card.id(),"a"));
        assertEquals(9,db.reservedRewards(POOL,STONE,false));
        supply(card.id(),"b",3);
        refresh(enabled);
        assertNotNull(db.pendingBatch(POOL));
        reopen(2);
        assertEquals(9,db.paid(card.id(),"b"));
    }

    @Test void twoHandInsStartOneBatchAndTheFinishedBoardsPayForTheNextNeed() throws Exception {
        village(12,0);
        refresh(enabled);
        var card=db.board(0,POOL).getFirst();
        assertEquals("Теслям потрібна деревина для дощок",card.spec().reason());
        assertEquals(new OrderStore.HandInQuote(2,6),db.quoteHandIn(card.id(),"a",2));
        supply(card.id(),"a",2);
        refresh(enabled);
        assertNull(db.pendingBatch(POOL));
        assertEquals(2,new OrderEngine(enabled).workshop(db,POOL).logs());
        assertEquals(4,db.projectedStock(POOL,LOG,0));
        supply(card.id(),"b",2);
        refresh(enabled);
        var batch=db.pendingBatch(POOL);
        assertEquals(START.getEpochSecond()+300,batch.readyAt());
        assertEquals(0,db.quantity(FUND,LOG));
        assertEquals(16,db.projectedStock(POOL,PLANK,0));
        assertTrue(db.wallet(FUND).isEmpty());
        reopen(299);
        refresh(rotation(1));
        assertEquals(batch,db.pendingBatch(POOL));
        assertTrue(db.board(0,POOL).isEmpty());
        assertEquals(0,db.quantity(FUND,PLANK));
        reopen(300);
        refresh(enabled);
        assertNull(db.pendingBatch(POOL));
        assertEquals(6,db.quantity("a",STONE));
        assertEquals(6,db.quantity("b",STONE));
        var next=db.board(0,POOL).getFirst();
        assertEquals(STONE,next.spec().target());
        assertEquals(16,next.spec().goal());
        assertEquals(PLANK,next.spec().reward());
        assertEquals(16,new OrderEngine(enabled).workshop(db,POOL).reserved());
        assertEquals(0,db.quantity(FUND,PLANK));
        reopen(301);
        refresh(enabled);
        assertEquals(List.of(next),db.board(0,POOL));
        supply(next.id(),"c",16);
        refresh(enabled);
        assertEquals(16,db.quantity("c",PLANK));
        assertEquals(LOG,db.board(0,POOL).getFirst().spec().target());
        assertEquals(4,db.quantity(FUND,STONE));
        assertEquals(0,db.quantity(FUND,PLANK));
        assertEquals(0,db.quantity("a",PLANK));
    }

    @Test void fullStoneStockLeavesOutputFreeAndStopsFurtherConsumption() throws Exception {
        village(48,12);
        refresh(enabled);
        var batch=db.pendingBatch(POOL);
        refresh(enabled);
        assertEquals(batch,db.pendingBatch(POOL));
        assertEquals(8,db.quantity(FUND,LOG));
        assertTrue(db.board(0,POOL).isEmpty());
        reopen(6000);
        refresh(enabled);
        refresh(enabled);
        assertEquals(16,db.quantity(FUND,PLANK));
        assertEquals(8,db.quantity(FUND,LOG));
        assertNull(db.pendingBatch(POOL));
        assertTrue(db.board(0,POOL).isEmpty());
    }

    @Test void reservedOutputDoesNotTriggerAnotherBatchOrBuy() throws Exception {
        village(16,8);
        refresh(enabled);
        reopen(300);
        refresh(enabled);
        refresh(enabled);
        assertEquals(16,db.reservedRewards(POOL,PLANK,false));
        assertEquals(4,db.quantity(FUND,LOG));
        assertNull(db.pendingBatch(POOL));
        assertEquals(1,db.board(0,POOL).size());
    }

    @Test void ordinaryOrdersLeaveASlotForTheNextWorkshopTrade() throws Exception {
        var rotation=new OrderRotation("system",2,List.of(
            new OrderRotation.Candidate("bread",BASE,64),
            new OrderRotation.Candidate("pie",new Spec("Пиріг",Spec.Kind.SUPPLY,"PUMPKIN_PIE","","",4,"WHEAT",4,48),32)));
        village(12,0);
        db.transaction(()->{db.seed(POOL,"WHEAT",20);return null;});
        refresh(rotation);
        var cards=db.board(0,POOL);
        assertEquals(2,cards.size());
        supply(cards.getFirst().id(),"a",4);
        refresh(rotation);
        assertEquals(List.of(cards.getLast()),db.board(0,POOL));
        reopen(300);
        refresh(rotation);
        assertEquals(cards.getLast(),db.board(0,POOL).getFirst());
        assertEquals(PLANK,db.board(0,POOL).getLast().spec().reward());
    }

    @Test void changedQuickOfferAndTwoContributorsUseTheSameRate() throws Exception {
        village(12,0);
        refresh(enabled);
        long id=db.board(0,POOL).getFirst().id();
        var quote=db.quoteHandIn(id,"a",4);
        assertEquals(new OrderStore.HandInQuote(4,12),quote);
        assertNotEquals(quote,db.quoteHandIn(id,"a",2));
        supply(id,"b",1);
        var updated=db.quoteHandIn(id,"a",4);
        assertEquals(new OrderStore.HandInQuote(3,9),updated);
        supply(id,"a",updated.quantity());
        assertEquals(updated.reward(),db.paid(id,"a"));
        assertEquals(3,db.paid(id,"b"));
        assertEquals(4,db.quantity(FUND,LOG));
    }

    @Test void repeatedStartsAndTwoBoardsCannotDebitTwice() throws Exception {
        village(0,8);
        db.transaction(()->{
            new OrderEngine(enabled).refill(db,POOL);
            new OrderEngine(enabled).introduceVillageTrade(db,POOL);
            db.startBatch(POOL,OrderRotation.CARPENTRY,90);
            return null;
        });
        var batch=new OrderEngine(enabled).workshop(db,POOL).batch();
        assertEquals(START.getEpochSecond()+300,batch.readyAt());
        reopen(20);
        assertEquals(batch,new OrderEngine(enabled).workshop(db,POOL).batch());
        assertEquals(batch,new OrderEngine(enabled).workshop(db,POOL).batch());
        assertEquals(4,db.quantity(FUND,LOG));
        assertEquals(16,db.projectedStock(POOL,PLANK,0));
    }

    @Test void processingIsRestrictedToTaigaAndDoesNotTakeEscrowOrIncomingLogs() throws Exception {
        village(32,4);
        db.transaction(()->{
            db.registerVillageTrade("v-desert",VillageTrade.DESERT);
            db.seed("v-desert",LOG,4);
            db.seed("system",LOG,4);
            db.publish(POOL,new Spec("Виплата",Spec.Kind.SUPPLY,"IRON_INGOT","","",1,LOG,4,12));
            db.publish(POOL,new Spec("Замовлено",Spec.Kind.SUPPLY,LOG,"","",3,STONE,3,12));
            return null;
        });
        refresh(enabled);
        assertEquals(4,db.quantity("fund/v-desert",LOG));
        assertEquals(4,db.quantity("fund/system",LOG));
        assertNull(new OrderEngine(enabled).workshop(db,"v-desert"));
        assertNull(new OrderEngine(enabled).workshop(db,"system"));
        assertNull(db.pendingBatch(POOL));
        var reduced=db.board(0,POOL).getLast();
        assertEquals(1,reduced.spec().goal());
        assertEquals(3,reduced.spec().amount());
        assertFalse(reduced.spec().reason().isBlank());
    }

    @Test void controlKeepsRawTradeAndDisablingRotationStillFinishesCommittedWork() throws Exception {
        village(0,4);
        var control=rotation(0);
        refresh(control);
        assertNull(new OrderEngine(control).workshop(db,POOL));
        var raw=db.board(0,POOL).getFirst();
        assertEquals(LOG,raw.spec().reward());
        assertNull(db.pendingBatch(POOL));
        db.transaction(()->{db.cancel(raw.id());return null;});
        refresh(enabled);
        assertNotNull(db.pendingBatch(POOL));
        reopen(301);
        refresh(new OrderRotation("",0,List.of()));
        assertEquals(16,db.quantity(FUND,PLANK));
        assertNull(db.pendingBatch(POOL));
    }

    @Test void transactionFailureRollsBackBothSidesOfStartAndCompletion() throws Exception {
        village(48,4);
        assertThrows(SQLException.class,()->db.transaction(()->{
            new OrderEngine(enabled).tick(db);
            assertNotNull(db.pendingBatch(POOL));
            throw new SQLException("after debit");
        }));
        assertEquals(4,db.quantity(FUND,LOG));
        assertNull(db.pendingBatch(POOL));
        refresh(enabled);
        reopen(300);
        assertThrows(SQLException.class,()->db.transaction(()->{
            new OrderEngine(enabled).tick(db);
            assertEquals(16,db.quantity(FUND,PLANK));
            throw new SQLException("after credit");
        }));
        assertEquals(0,db.quantity(FUND,PLANK));
        assertNotNull(db.pendingBatch(POOL));
        reopen(301);
        refresh(enabled);
        assertEquals(16,db.quantity(FUND,PLANK));
        assertNull(db.pendingBatch(POOL));
    }

    @Test void migratingTheBellPoolMovesTheSamePendingJobOnlyOnce() throws Exception {
        village(48,4);
        refresh(enabled);
        var job=db.pendingBatch(POOL);
        db.transaction(()->{db.adoptPool(POOL,"v-new");db.adoptPool(POOL,"v-new");return null;});
        assertNull(db.pendingBatch(POOL));
        assertEquals(job.id(),db.pendingBatch("v-new").id());
        reopen(300);
        refresh(enabled);
        assertEquals(16,db.quantity("fund/v-new",PLANK));
        assertEquals(0,db.quantity(FUND,PLANK));
    }

    @Test void workshopCompletionNotifiesBothLogSuppliersOnceEvenAfterRestart() throws Exception {
        village(12,0);
        refresh(enabled);
        var card=db.board(0,POOL).getFirst();
        supply(card.id(),"a",2);
        supply(card.id(),"b",2);
        refresh(enabled);
        var batch=db.pendingBatch(POOL);
        assertNotNull(batch);

        reopen(299);
        assertFalse(db.hasWorkshopNotices("a"));
        assertFalse(db.hasWorkshopNotices("b"));
        assertTrue(db.takeWorkshopNotices("a").isEmpty());
        assertTrue(db.takeWorkshopNotices("b").isEmpty());

        reopen(300);
        refresh(enabled);
        assertTrue(db.hasWorkshopNotices("a"));
        assertTrue(db.hasWorkshopNotices("b"));
        var expected=List.of(new OrderStore.WorkshopNotice(batch.id(),POOL,PLANK,16));
        assertEquals(expected,db.transaction(()->db.takeWorkshopNotices("a")));
        assertEquals(expected,db.transaction(()->db.takeWorkshopNotices("b")));
        assertFalse(db.hasWorkshopNotices("a"));
        assertFalse(db.hasWorkshopNotices("b"));

        reopen(301);
        refresh(enabled);
        assertTrue(db.transaction(()->db.takeWorkshopNotices("a")).isEmpty());
        assertTrue(db.transaction(()->db.takeWorkshopNotices("b")).isEmpty());

        // Player c completes the cobblestone->planks order (not logs) and must not get a workshop notice.
        var plankCard=db.board(0,POOL).getFirst();
        supply(plankCard.id(),"c",16);
        refresh(enabled);
        assertFalse(db.hasWorkshopNotices("c"));
        assertTrue(db.transaction(()->db.takeWorkshopNotices("c")).isEmpty());

        // Second independent batch funded only by player d notifies only d, not a or b.
        var logCard2=db.board(0,POOL).getFirst();
        supply(logCard2.id(),"d",4);
        refresh(enabled);
        var batch2=db.pendingBatch(POOL);
        assertNotNull(batch2);
        reopen(601);
        refresh(enabled);
        assertFalse(db.hasWorkshopNotices("a"));
        assertFalse(db.hasWorkshopNotices("b"));
        assertFalse(db.hasWorkshopNotices("c"));
        assertTrue(db.hasWorkshopNotices("d"));
        assertEquals(List.of(new OrderStore.WorkshopNotice(batch2.id(),POOL,PLANK,16)),
            db.transaction(()->db.takeWorkshopNotices("d")));
    }

    @Test void migratingPoolAndUnregisteredPoolPreserveWorkshopNoticesSafely() throws Exception {
        village(12,0);
        refresh(enabled);
        var card=db.board(0,POOL).getFirst();
        supply(card.id(),"a",4);
        refresh(enabled);
        var batch=db.pendingBatch(POOL);
        assertNotNull(batch);

        db.transaction(()->{db.adoptPool(POOL,"v-new");return null;});
        reopen(300);
        refresh(enabled);
        assertTrue(db.hasWorkshopNotices("a"));
        assertEquals(List.of(new OrderStore.WorkshopNotice(batch.id(),"v-new",PLANK,16)),
            db.transaction(()->db.takeWorkshopNotices("a")));

        // Unregistered pool must still accept SUPPLY contributions without FK violation.
        long customId=db.transaction(()->{
            db.seed("custom",STONE,4);
            return db.publish("custom",new Spec("Деревина",Spec.Kind.SUPPLY,LOG,"","",4,STONE,4,24));
        });
        supply(customId,"e",4);
        assertEquals("COMPLETED",db.order(customId).state());
        assertFalse(db.hasWorkshopNotices("e"));
    }

    @Test void headToHeadAbPlaytestProtocolConservesStockAndPreventsArbitrage() throws Exception {
        // Variant A (carpentry disabled) vs Variant B (carpentry enabled, 300s) under identical playtest setup.
        var rotA = rotation(0);
        var rotB = rotation(300);

        try (var dbA = new OrderStore(dir.resolve("playtest_a.db"), Clock.fixed(START, ZoneOffset.UTC))) {
            dbA.transaction(() -> {
                dbA.registerVillageTrade("v-taiga", VillageTrade.TAIGA);
                dbA.registerVillageTrade("v-desert", VillageTrade.DESERT);
                dbA.seed("v-taiga", STONE, 12);
                dbA.seed("v-desert", STONE, 12);
                new OrderEngine(rotA).tick(dbA);
                return null;
            });
            assertEquals(1, dbA.board(0, "v-taiga").size());
            assertEquals(1, dbA.board(0, "v-desert").size());
            var taigaBuyA = dbA.board(0, "v-taiga").getFirst();
            assertEquals(LOG, taigaBuyA.spec().target());
            assertEquals(4, taigaBuyA.spec().goal());
            assertEquals(12, taigaBuyA.spec().amount());

            dbA.transaction(() -> {
                dbA.resolve(dbA.prepare("a", LOG, 2), true);
                dbA.contribute(taigaBuyA.id(), "a", Spec.Kind.SUPPLY, 2);
                dbA.resolve(dbA.prepare("b", LOG, 2), true);
                dbA.contribute(taigaBuyA.id(), "b", Spec.Kind.SUPPLY, 2);
                new OrderEngine(rotA).tick(dbA);
                return null;
            });
            assertNull(dbA.pendingBatch("v-taiga"));
            assertEquals(0, dbA.completedBatchCount("v-taiga"));
            assertEquals(0, dbA.completedBatchCount("v-desert"));
            assertFalse(dbA.hasWorkshopNotices("a"));
            // Raw logs remain or back-fund raw exchange (stone -> logs), never planks.
            var nextA = dbA.board(0, "v-taiga").getFirst();
            assertEquals(STONE, nextA.spec().target());
            assertEquals(LOG, nextA.spec().reward());
            assertEquals(6, dbA.quantity("a", STONE));
            assertEquals(6, dbA.quantity("b", STONE));
        }

        // Variant B: exact same starting snapshot and hand-ins.
        db.transaction(() -> {
            db.registerVillageTrade("v-taiga", VillageTrade.TAIGA);
            db.registerVillageTrade("v-desert", VillageTrade.DESERT);
            db.seed("v-taiga", STONE, 12);
            db.seed("v-desert", STONE, 12);
            new OrderEngine(rotB).tick(db);
            return null;
        });
        var taigaBuyB = db.board(0, "v-taiga").getFirst();
        var desertBuyB = db.board(0, "v-desert").getFirst();
        assertEquals("CACTUS", desertBuyB.spec().target());
        assertEquals(8, desertBuyB.spec().goal());
        supply(taigaBuyB.id(), "a", 2);
        supply(taigaBuyB.id(), "b", 2);
        refresh(rotB);
        assertNotNull(db.pendingBatch("v-taiga"));
        assertNull(db.pendingBatch("v-desert"));
        assertEquals(0, db.quantity("fund/v-taiga", LOG));

        reopen(300);
        refresh(rotB);
        assertEquals(1, db.completedBatchCount("v-taiga"));
        assertEquals(0, db.completedBatchCount("v-desert"));
        assertTrue(db.hasWorkshopNotices("a"));
        assertTrue(db.hasWorkshopNotices("b"));
        var nextB = db.board(0, "v-taiga").getFirst();
        assertEquals(STONE, nextB.spec().target());
        assertEquals(16, nextB.spec().goal());
        assertEquals(PLANK, nextB.spec().reward());
        assertEquals(16, nextB.spec().amount());

        // Anti-arbitrage proof: 4 logs earned 12 stone (6+6), while 16 planks cost 16 stone (+4 extra stone needed),
        // and planks cannot satisfy SPRUCE_LOG orders.
        assertTrue(nextB.spec().goal() > taigaBuyB.spec().amount());
        assertNotEquals(LOG, nextB.spec().reward());
        db.transaction(() -> {
            // Pair pools their 6+6=12 earned stone plus 2+2=4 starting stone = 16 stone to buy the 16 planks.
            db.resolve(db.prepare("a", STONE, 2), true);
            db.contribute(nextB.id(), "a", Spec.Kind.SUPPLY, 8);
            db.resolve(db.prepare("b", STONE, 2), true);
            db.contribute(nextB.id(), "b", Spec.Kind.SUPPLY, 8);
            new OrderEngine(rotB).tick(db);
            return null;
        });
        assertEquals(8, db.quantity("a", PLANK));
        assertEquals(8, db.quantity("b", PLANK));
        // The 16 stone paid into the fund immediately finances the next 4-log purchase (12 stone reserved, 4 free).
        var cycle2 = db.board(0, "v-taiga").getFirst();
        assertEquals(LOG, cycle2.spec().target());
        assertEquals(4, cycle2.spec().goal());
        assertEquals(4, db.quantity("fund/v-taiga", STONE));
    }

    @Test void customCarpentryConfigAndLegacyReasonFallbackWork() throws Exception {
        assertEquals("Будівельникам бракує балок для мосту",
            OrderRotation.resolveReason(false, "", "Будівельникам бракує балок для мосту"));
        assertEquals("",
            OrderRotation.resolveReason(true, "", "Пекар готує хліб для села"));
        assertEquals("Каменярі чекають на вантаж біля мосту",
            OrderRotation.resolveReason(false, null, "Каменярі чекають на вантаж біля мосту"));
        assertEquals("Власна причина",
            OrderRotation.resolveReason(true, "Власна причина", "Стандартна причина"));

        var setup = OrderRotation.configuredCarpentry(true, 120, 2, 8, 10);
        assertEquals(120, setup.seconds());
        assertEquals(2, setup.recipe().consumed());
        assertEquals(8, setup.recipe().produced());
        assertEquals(10, setup.plankTrade().spec().goal());
        assertEquals(8, setup.plankTrade().spec().amount());

        var customRot = new OrderRotation("system", 2, List.of(new OrderRotation.Candidate("bread", BASE, 64)),
            new OrderRotation.Income(0, Map.of()), 0, setup.seconds(), OrderRotation.Upkeep.NONE,
            setup.recipe(), setup.plankTrade(), VillageLife.NONE);
        village(12, 0);
        refresh(customRot);
        var card = db.board(0, POOL).getFirst();
        assertEquals(2, card.spec().goal());
        assertEquals(6, card.spec().amount());
        supply(card.id(), "a", 2);
        refresh(customRot);
        assertEquals(START.getEpochSecond() + 120, db.pendingBatch(POOL).readyAt());
        reopen(120);
        refresh(customRot);
        var plankCard = db.board(0, POOL).getFirst();
        assertEquals(10, plankCard.spec().goal());
        assertEquals(8, plankCard.spec().amount());
        assertEquals(PLANK, plankCard.spec().reward());

        assertThrows(IllegalArgumentException.class, () -> OrderRotation.configuredCarpentry(true, 120, 0, 8, 10));
        assertThrows(IllegalArgumentException.class, () -> OrderRotation.configuredCarpentry(true, 0, 2, 8, 10));
        assertThrows(IllegalArgumentException.class, () -> OrderRotation.configuredCarpentry(true, 120, 2, 0, 10));
        assertThrows(IllegalArgumentException.class, () -> OrderRotation.configuredCarpentry(true, 120, 2, 8, 0));
        assertEquals(0, OrderRotation.configuredCarpentry(false, 0, 2, 8, 10).seconds());
    }

    @Test void workshopStatusIndicationCoversAllStatesAndActionBar() {
        assertEquals("менше хвилини", OrderRotation.formatDuration(0));
        assertEquals("менше хвилини", OrderRotation.formatDuration(59));
        assertEquals("5 хв", OrderRotation.formatDuration(300));
        assertEquals("1 год 5 хв", OrderRotation.formatDuration(3900));
        assertEquals("2 д 3 год", OrderRotation.formatDuration(2 * 86400 + 3 * 3600));

        var waitingEmpty = OrderRotation.describeWorkshop(new OrderRotation.Workshop(null, 0, 0, 0), 4, 1000);
        assertEquals(OrderRotation.WorkshopState.WAITING_LOGS, waitingEmpty.state());
        assertEquals("Очікує матеріалів", waitingEmpty.headline());
        assertEquals("Ялинові колоди: 0/4", waitingEmpty.detail());
        assertEquals("", waitingEmpty.actionBar());

        var waitingPartial = OrderRotation.describeWorkshop(new OrderRotation.Workshop(null, 2, 0, 0), 4, 1000);
        assertEquals(OrderRotation.WorkshopState.WAITING_LOGS, waitingPartial.state());
        assertEquals("Очікує матеріалів", waitingPartial.headline());
        assertEquals("Ялинові колоди: 2/4", waitingPartial.detail());
        assertEquals("", waitingPartial.actionBar());

        var preparing = OrderRotation.describeWorkshop(new OrderRotation.Workshop(null, 6, 0, 0), 4, 1000);
        assertEquals(OrderRotation.WorkshopState.PREPARING, preparing.state());
        assertEquals("Готується до роботи", preparing.headline());
        assertEquals("Ялинові колоди: 4/4", preparing.detail());
        assertEquals("Майстерня: запуск партії", preparing.actionBar());

        var workingShort = OrderRotation.describeWorkshop(
            new OrderRotation.Workshop(new OrderStore.Batch(1, POOL, PLANK, 16, 1030), 0, 0, 0),
            4, 1000);
        assertEquals(OrderRotation.WorkshopState.WORKING, workingShort.state());
        assertEquals("У роботі · менше хвилини", workingShort.headline());
        assertEquals("Очікуємо дощок: 16", workingShort.detail());
        assertEquals("Майстерня: менше хвилини", workingShort.actionBar());

        var workingPastDue = OrderRotation.describeWorkshop(
            new OrderRotation.Workshop(new OrderStore.Batch(1, POOL, PLANK, 16, 1030), 0, 0, 0),
            4, 1200);
        assertEquals("У роботі · менше хвилини", workingPastDue.headline());

        var working5m = OrderRotation.describeWorkshop(
            new OrderRotation.Workshop(new OrderStore.Batch(1, POOL, PLANK, 16, 1300), 0, 0, 0),
            4, 1000);
        assertEquals("У роботі · 5 хв", working5m.headline());
        assertEquals("Майстерня: 5 хв", working5m.actionBar());

        var workingLong = OrderRotation.describeWorkshop(
            new OrderRotation.Workshop(new OrderStore.Batch(1, POOL, PLANK, 16, 4900), 0, 0, 0),
            4, 1000);
        assertEquals("У роботі · 1 год 5 хв", workingLong.headline());
        assertEquals("Майстерня: 1 год 5 хв", workingLong.actionBar());

        var readyFree = OrderRotation.describeWorkshop(new OrderRotation.Workshop(null, 0, 16, 0), 4, 1000);
        assertEquals(OrderRotation.WorkshopState.READY, readyFree.state());
        assertEquals("Готово · ялинові дошки", readyFree.headline());
        assertEquals("Вільно: 16 · На оплату: 0", readyFree.detail());
        assertEquals("Майстерня: готово (16 дощок)", readyFree.actionBar());

        var readyReserved = OrderRotation.describeWorkshop(new OrderRotation.Workshop(null, 0, 4, 12), 4, 1000);
        assertEquals(OrderRotation.WorkshopState.READY, readyReserved.state());
        assertEquals("Готово · ялинові дошки", readyReserved.headline());
        assertEquals("Вільно: 4 · На оплату: 12", readyReserved.detail());
        assertEquals("Майстерня: готово (16 дощок)", readyReserved.actionBar());
    }
}
