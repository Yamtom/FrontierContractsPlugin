package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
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
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class ServicesTest {
    private static final long DAY=86400, HALF_HOUR=1800;
    private static final String POOL="v-plains", FUND=OrderStore.fund(POOL);
    private static final Book MENDING=new Book("minecraft:mending",1), SHARP=new Book("minecraft:sharpness",5);
    private static final Map<String,Integer> MATERIALS=Map.of("PAPER",3,"LEATHER",1,"LAPIS_LAZULI",8);
    private static final Services.Good BREAD=new Services.Good("bread","Хліб",Map.of("WHEAT",24),1,"BREAD",8,HALF_HOUR);
    private static final Services.Good PICKAXE=new Services.Good("pickaxe","Кирка",Map.of("IRON_INGOT",3),2,"IRON_PICKAXE",1,HALF_HOUR);
    private static final Services SERVICES=services(2,3,2);
    private static final OrderRotation ROTATION=new OrderRotation("system",2,List.of(
        new OrderRotation.Candidate("logs",new Spec("Колоди",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",44,48),128),
        new OrderRotation.Candidate("wheat",new Spec("Пшениця",Spec.Kind.SUPPLY,"WHEAT","","",24,"OAK_LOG",15,48),64),
        new OrderRotation.Candidate("stone",new Spec("Бруківка",Spec.Kind.SUPPLY,"COBBLESTONE","","",32,"WHEAT",16,48),128)),
        new OrderRotation.Income(0,Map.of()),0,0,new OrderRotation.Upkeep(DAY,25,50));

    /** Ordering from afar would let one player use up the daily quota of every village without leaving home. */
    @Test void theScribeWorksOnTheSpotUnlessTheServerSaysOtherwise() throws Exception {
        assertTrue(SERVICES.scriptorium().onSite());
        assertTrue(Files.readString(Path.of("src/main/resources/config.yml")).contains("\n      on-site: true "));
    }

    private static Services services(int slots,int copies,int daily) {
        return new Services(50,new Services.Scriptorium(slots,copies,daily,HALF_HOUR,4,2,MATERIALS,16,7*DAY),List.of(BREAD,PICKAXE));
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

    @BeforeEach void open() throws Exception {
        reopen();
        db.transaction(()->{db.registerVillageTrade(POOL,VillageTrade.PLAINS);return null;});
    }
    @AfterEach void close() throws Exception { db.close(); }
    private void reopen() throws Exception {
        if (db!=null) db.close();
        db=new OrderStore(dir.resolve("orders.db"),time);
    }
    private void give(String player,String item,int n) throws Exception {
        db.transaction(()->{db.resolve(db.prepare(player,item,n),true);return null;});
    }
    /** Materials for this many books, the emeralds and the samples themselves. */
    private void equip(String player,int books,int emeralds,Book... samples) throws Exception {
        for (var part:MATERIALS.entrySet()) give(player,part.getKey(),part.getValue()*books);
        if (emeralds>0) give(player,Services.EMERALD,emeralds);
        for (var sample:samples) give(player,sample.key(),1);
    }
    private boolean sample(String player,Book book) throws Exception {
        return db.transaction(()->SERVICES.giveSample(db,POOL,player,"Nick-"+player,book,cost(book)));
    }
    private static int cost(Book book) { return book.equals(MENDING)?4:1; }
    private long copy(Services services,String player,Book book,int cost) throws Exception {
        return db.transaction(()->services.orderCopy(db,POOL,player,book,cost));
    }
    private long good(String player,Services.Good good) throws Exception {
        return db.transaction(()->SERVICES.orderGood(db,new OrderEngine(ROTATION),POOL,player,good));
    }
    private void finish() throws Exception {
        db.transaction(()->{db.finishTranscriptions();db.finishServices();return null;});
    }
    private List<OrderStore.Finished> collect(String player) throws Exception {
        return db.transaction(()->db.claimFinishedWork(player));
    }
    private static void refused(String part,org.junit.jupiter.api.function.Executable action) {
        var error=assertThrows(IllegalArgumentException.class,action);
        assertTrue(error.getMessage().contains(part),error.getMessage());
    }

    @Test void theKeyKeepsTheEnchantmentTheLevelAndTheCopyMark() {
        for (var book:List.of(MENDING,SHARP.asCopy(),new Book("nova_structures:gravity/pull-2.x",3))) {
            assertTrue(Book.is(book.key()));
            assertEquals(book,Book.parse(book.key()));
        }
        assertNotEquals(MENDING.key(),MENDING.asCopy().key());
        assertFalse(Book.is("ENCHANTED_BOOK"));
        assertThrows(IllegalArgumentException.class,()->new Book("a|b",1));
        assertThrows(IllegalArgumentException.class,()->new Book("minecraft:mending",0));
    }

    /** Dungeons and Taverns ships its own power, multishot and piercing next to the vanilla ones. */
    @Test void datapackEnchantmentsWithVanillaNamesAreSeparateBooks() throws Exception {
        var vanilla=new Book("minecraft:power",3);
        var datapack=new Book("nova_structures:power",3);
        assertNotEquals(vanilla.key(),datapack.key());
        equip("finder",2,0,vanilla,datapack);
        assertTrue(sample("finder",vanilla));
        assertTrue(sample("finder",datapack),"the datapack book is a discovery of its own");
        equip("buyer",1,100);
        copy(SERVICES,"buyer",datapack,1);
        assertEquals(3,db.catalogEntry(POOL,vanilla).copiesLeft(),"the vanilla entry keeps every copy");
        assertEquals(2,db.catalogEntry(POOL,datapack).copiesLeft());
        time.now+=HALF_HOUR;
        finish();
        collect("buyer");
        assertEquals(1,db.quantity("buyer",datapack.asCopy().key()));
        assertEquals(0,db.quantity("buyer",vanilla.asCopy().key()));
    }

    @Test void oneFindServesTheWholeCommunityAndEveryBookArrivesOnce() throws Exception {
        equip("finder",1,0,MENDING);
        assertTrue(sample("finder",MENDING));
        assertTrue(db.wallet("finder").isEmpty(),"the sample and its materials are gone");
        assertEquals(new OrderStore.CatalogEntry(MENDING,"Nick-finder",3),db.catalog(POOL).getFirst());

        equip("friend",1,12);
        long order=copy(SERVICES,"friend",MENDING,4);
        assertTrue(db.wallet("friend").isEmpty(),"4 + 2 × 4 × 1 emeralds are taken at once");
        assertEquals(12,db.burned(POOL,0));
        assertEquals(2,db.catalog(POOL).getFirst().copiesLeft(),"the finder's own copy does not count");

        time.now+=HALF_HOUR-1;
        reopen();
        finish();
        assertTrue(db.wallet("friend").isEmpty());
        assertFalse(db.hasFinishedWork("friend"));
        assertTrue(collect("friend").isEmpty());
        time.now++;
        assertThrows(SQLException.class,()->db.transaction(()->{
            db.finishTranscriptions();
            db.claimFinishedWork("friend");
            assertEquals(1,db.quantity("friend",MENDING.asCopy().key()));
            throw new SQLException("after the credit");
        }));
        assertTrue(db.wallet("friend").isEmpty());
        var copy=MENDING.asCopy().key();
        for (int round=0;round<3;round++) {
            reopen();
            finish();
            finish();
            assertTrue(db.hasFinishedWork("friend"),"the copy waits until its owner is back");
            assertTrue(db.wallet("friend").isEmpty());
        }
        assertEquals(List.of(new OrderStore.Finished(order,POOL,true,copy,1)),collect("friend"));
        assertEquals(1,collect("finder").size());
        for (int round=0;round<3;round++) {
            reopen();
            finish();
            assertFalse(db.hasFinishedWork("friend"));
            assertTrue(collect("friend").isEmpty());
        }
        for (String player:List.of("finder","friend"))
            assertEquals(List.of(new OrderStore.Balance(copy,1)),db.wallet(player));
        var summary=db.journalSummary(POOL);
        assertEquals(12,summary.sinkItems());
        assertEquals(2,summary.claimedTranscriptions());
        assertEquals(1+2*12,summary.transcriptionCosts(),"the sample and the materials of both copies");
    }

    @Test void aRefusedOrderTakesNothingAndLeavesNoRecord() throws Exception {
        equip("finder",1,0,MENDING);
        sample("finder",MENDING);
        equip("poor",1,11);
        var before=db.balances("poor");
        int records=db.latestJournal("",100).size();
        refused("бракує",()->copy(SERVICES,"poor",MENDING,4));
        refused("зразок",()->copy(SERVICES,"poor",SHARP,1));
        refused("бракує",()->sample("poor",SHARP));
        refused("поселенні",()->db.transaction(()->SERVICES.orderCopy(db,"nowhere","poor",MENDING,4)));
        refused("Копія",()->sample("poor",MENDING.asCopy()));
        assertEquals(before,db.balances("poor"));
        assertEquals(records,db.latestJournal("",100).size());
        assertTrue(db.pendingWork(POOL,"poor").isEmpty());
        assertEquals(1,db.catalog(POOL).size());
        assertEquals(0,db.burned("",0));
    }

    @Test void quotasSlotsAndNewSamplesHoldBackMassCopying() throws Exception {
        equip("a",20,500,MENDING,MENDING,SHARP,new Book("minecraft:thorns",3));
        sample("a",MENDING);
        refused("Залишилося копій: 3",()->sample("a",MENDING));
        refused("вже переписують",()->copy(SERVICES,"a",MENDING,4));
        time.now+=HALF_HOUR;
        finish();
        copy(SERVICES,"a",MENDING,4);
        refused("вже переписують",()->copy(SERVICES,"a",MENDING,4));
        time.now+=HALF_HOUR;
        finish();
        copy(SERVICES,"a",MENDING,4);
        time.now+=HALF_HOUR;
        finish();
        refused("Сьогодні",()->copy(SERVICES,"a",MENDING,4));
        assertEquals(1,db.booksInUse(POOL));
        sample("a",SHARP);
        refused("немає місця",()->sample("a",new Book("minecraft:thorns",3)));
        time.now+=DAY;
        copy(SERVICES,"a",MENDING,4);
        assertEquals(0,db.catalogEntry(POOL,MENDING).copiesLeft());
        refused("новий зразок",()->copy(SERVICES,"a",MENDING,4));
        assertEquals(1,db.booksInUse(POOL),"a book without copies frees its place");
        assertEquals(SHARP,db.catalog(POOL).getFirst().book(),"books that can be copied come first");

        long reputation=db.reputation(POOL,"a");
        assertFalse(sample("a",MENDING));
        assertEquals(3,db.catalogEntry(POOL,MENDING).copiesLeft());
        assertEquals(reputation,db.reputation(POOL,"a"),"only the discovery is rewarded");
        assertEquals(0,db.quantity("a",MENDING.key()));
        assertTrue(journal(POOL).contains("TRANSCRIPTION_COST #0 a "+MENDING.key()+" -1 sample:minecraft:mending#1 "+time.now));
    }

    @Test void aNeglectedBookGivesUpItsPlaceButPaidCopiesArrive() throws Exception {
        var thorns=new Book("minecraft:thorns",3);
        equip("a",20,500,MENDING,SHARP,thorns,thorns,MENDING);
        sample("a",MENDING);
        sample("a",SHARP);
        time.now+=6*DAY;
        copy(SERVICES,"b",equipped("b",MENDING),4);
        refused("немає місця",()->sample("a",thorns));
        time.now+=DAY;
        var before=db.balances("a");
        assertEquals(new Services.Sample(true,SHARP),SERVICES.checkSample(db,POOL,thorns),"Mending was ordered yesterday");
        assertEquals(SHARP,db.idleBook(POOL,0),"the one forgotten for longest goes first");
        assertEquals(before,db.balances("a"));
        sample("a",thorns);
        assertEquals(0,db.catalogEntry(POOL,SHARP).copiesLeft());
        assertEquals(2,db.catalogEntry(POOL,MENDING).copiesLeft());
        assertEquals(2,db.booksInUse(POOL));
        time.now+=8*DAY;
        copy(SERVICES,"b",equipped("b",thorns),1);
        sample("a",equipped("a",SHARP));
        assertEquals(0,db.catalogEntry(POOL,MENDING).copiesLeft());
        assertEquals(3,db.catalogEntry(POOL,SHARP).copiesLeft(),"a new sample starts afresh");
        finish();
        collect("b");
        assertEquals(1,db.quantity("b",MENDING.asCopy().key()));
        assertFalse(sample("a",thornsRanOut(thorns)));
    }
    @Test void aClockOnceSetAheadDoesNotMakeAPopularBookNeglected() throws Exception {
        equip("a",20,500,MENDING,SHARP);
        sample("a",MENDING);
        sample("a",SHARP);
        time.now+=365*DAY;
        copy(SERVICES,"b",equipped("b",MENDING),1);
        time.now-=365*DAY;
        time.now+=8*DAY;
        finish();
        assertEquals(MENDING,db.idleBook(POOL,7*DAY),"the order from the wrong clock does not count");
        copy(SERVICES,"b",equipped("b",MENDING),1);
        assertEquals(SHARP,db.idleBook(POOL,7*DAY));
        time.now+=DAY;
        copy(SERVICES,"b",equipped("b",SHARP),1);
        assertNull(db.idleBook(POOL,7*DAY));
    }
    @Test void aSampleDatedByAWrongClockDoesNotProtectItsBook() throws Exception {
        time.now+=365*DAY;
        sample("a",equipped("a",MENDING));
        time.now-=365*DAY;
        assertEquals(MENDING,db.idleBook(POOL,7*DAY));
    }
    private Book equipped(String player,Book book) throws Exception {
        equip(player,1,50,book);
        return book;
    }
    private Book thornsRanOut(Book book) throws Exception {
        for (int i=0;i<2;i++) {
            time.now+=DAY;
            finish();
            copy(SERVICES,"b",equipped("b",book),1);
        }
        assertEquals(0,db.catalogEntry(POOL,book).copiesLeft());
        return book;
    }

    @Test void discoveryRaisesReputationAndBringsTheRankGiftOnce() throws Exception {
        db.rules(new OrderStore.Rules(128,64,List.of(new OrderStore.Rank("Знайомий",64,2),new OrderStore.Rank("Друг",256,5)),"EMERALD"));
        equip("a",2,0,MENDING,SHARP);
        sample("a",MENDING);
        assertEquals(64,db.reputation(POOL,"a"));
        assertEquals("Знайомий",db.standing(POOL,"a").rank().name());
        assertEquals(192,db.allowance(POOL,"a"),"the sample does not use up the daily limit");
        assertEquals(2,db.quantity("a","EMERALD"));
        sample("a",SHARP);
        assertEquals(64+80,db.reputation(POOL,"a"),"level V of a common enchantment");
        assertEquals(2,db.quantity("a","EMERALD"));
        assertEquals(0,db.reputation("v-other","a"));
    }

    @Test void theCommunitySellsOnlyItsSurplus() throws Exception {
        db.transaction(()->{db.seed(POOL,"WHEAT",55);db.seed(POOL,"IRON_INGOT",3);return null;});
        give("a","EMERALD",10);
        refused("бракує запасів",()->good("a",BREAD));
        db.transaction(()->{db.seed(POOL,"WHEAT",1);return null;});
        good("a",BREAD);
        good("a",PICKAXE);
        assertEquals(32,db.quantity(FUND,"WHEAT"),"half of the goal of 64 stays");
        assertEquals(0,db.quantity(FUND,"IRON_INGOT"),"an item without a goal may be sold out");
        assertEquals(7,db.quantity("a","EMERALD"));
        db.transaction(()->{db.seed(POOL,"WHEAT",24);return null;});
        refused("вже виконують",()->good("a",BREAD));
        assertTrue(db.consumed(POOL).isEmpty(),"the community's own use is listed apart from paid work");
        assertEquals(0,db.reputation(POOL,"a"));
        time.now+=HALF_HOUR;
        finish();
        collect("a");
        assertEquals(List.of("BREAD × 8","EMERALD × 7","IRON_PICKAXE × 1"),db.balances("a"));
        assertEquals(3,db.burned("",0));
        assertEquals(0,db.burned("",time.now));
        assertEquals(0,db.burned("v-other",0));
    }

    @Test void deferredMerchantStockIsSharedAndSurvivesRestart() throws Exception {
        var offer=new MerchantOrder("merchant/test/0",Map.of("EMERALD",2,"WHEAT",3),"BREAD",4);
        for (String buyer:List.of("a","b","c")) give(buyer,"EMERALD",2);
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->db.startMerchantOrder(POOL,"c",offer)));
        assertEquals(2,db.quantity("c","EMERALD"));
        for (String buyer:List.of("a","b","c")) give(buyer,"WHEAT",3);
        db.transaction(()->db.startMerchantOrder(POOL,"a",offer));
        db.transaction(()->db.startMerchantOrder(POOL,"b",offer));
        reopen();
        refused("Запас відкладених угод вичерпано",()->db.transaction(()->db.startMerchantOrder(POOL,"c",offer)));
        assertEquals(2,db.quantity("c","EMERALD"));
        assertEquals(3,db.quantity("c","WHEAT"));
        assertTrue(collect("a").isEmpty());
        time.now+=MerchantOrder.WAIT;
        finish();
        assertEquals(1,collect("a").size());
        assertEquals(4,db.quantity("a","BREAD"));
        assertTrue(collect("a").isEmpty());
        assertEquals(0,db.quantity("c","BREAD"));
        time.now+=MerchantOrder.WINDOW-MerchantOrder.WAIT;
        db.transaction(()->db.startMerchantOrder(POOL,"c",offer));
        assertEquals(0,db.quantity("c","EMERALD"));
    }

    @Test void villageLightingReservesRewardAndCannotReuseOneLocation() throws Exception {
        var lighting=new Lighting(2,6,24,2,24);
        var contract=lighting.contract("world\n0\n64\n0\n24");
        db.transaction(()->{db.seed(POOL,"EMERALD",2);return null;});
        long order=db.transaction(()->db.publishLighting(POOL,contract));
        assertEquals(order,db.transaction(()->db.publishLighting(POOL,contract)));
        assertEquals(0,db.quantity(FUND,"EMERALD"));
        assertEquals(1,db.transaction(()->db.light(order,"a","world",1,64,1,lighting.spacing())));
        reopen();
        assertEquals(0,db.transaction(()->db.light(order,"b","world",1,65,1,lighting.spacing())));
        assertEquals(0,db.transaction(()->db.light(order,"b","world",6,64,1,lighting.spacing())));
        assertEquals(1,db.transaction(()->db.light(order,"b","world",7,64,1,lighting.spacing())));
        assertEquals("COMPLETED",db.lightingOrder(POOL).state());
        assertEquals(1,db.quantity("a","EMERALD"));
        assertEquals(1,db.quantity("b","EMERALD"));
        assertEquals(order,db.transaction(()->db.publishLighting(POOL,contract)));
    }

    @Test void projectEstimateUsesBaseMaterialValuesAndRejectsMissingPrices() {
        var stage=new Project.Stage("Підмурок",Map.of("COBBLESTONE",16,"OAK_LOG",4));
        assertEquals(28,new ItemValues(Map.of("COBBLESTONE",1,"OAK_LOG",3)).estimate(List.of(stage)));
        assertEquals(-1,new ItemValues(Map.of("COBBLESTONE",1)).estimate(List.of(stage)));
    }

    @Test void theJournalNamesEveryMovement() throws Exception {
        db.transaction(()->{db.seed(POOL,"IRON_INGOT",3);return null;});
        give("a","EMERALD",2);
        long job=good("a",PICKAXE);
        time.now+=HALF_HOUR;
        finish();
        collect("a");
        assertEquals(List.of(
            "SERVICE_CREDIT #"+job+" a IRON_PICKAXE 1 service_complete "+time.now,
            "SINK #"+job+" a EMERALD -2 service_fee:pickaxe "+(time.now-HALF_HOUR),
            "SERVICE_DEBIT #"+job+"  IRON_INGOT -3 pickaxe "+(time.now-HALF_HOUR)),journal(POOL));
        assertEquals(1,db.latestJournal("",1).size());
        assertTrue(journal("v-other").isEmpty());

        equip("a",2,12,MENDING);
        sample("a",MENDING);
        equip("b",1,12);
        long copy=copy(SERVICES,"b",MENDING,4);
        time.now+=HALF_HOUR;
        finish();
        collect("b");
        assertEquals("TRANSCRIPTION_CREDIT #"+copy+" b "+MENDING.asCopy().key()+" 1 minecraft:mending#1 "+time.now,journal(POOL).getFirst());
        assertTrue(journal(POOL).contains("SINK #"+copy+" b EMERALD -12 transcription_fee:minecraft:mending#1 "+(time.now-HALF_HOUR)));
        assertTrue(journal(POOL).stream().anyMatch(row->row.startsWith("TRANSCRIPTION_COST") && row.contains(" a "+MENDING.key()+" -1 ")),
            "the sample itself is on record");
    }

    private List<String> journal(String pool) throws Exception {
        return db.latestJournal(pool,100).stream().map(e->e.kind()+" #"+e.refId()+" "+e.actor()+" "+e.item()+" "+e.delta()+" "+e.reason()+" "+e.utc()).toList();
    }

    @Test void aWrongClockDoesNotHoldPaidWorkOrTheQuota() throws Exception {
        equip("a",3,50,MENDING);
        sample("a",MENDING);
        time.now+=HALF_HOUR;
        finish();
        time.now+=365*DAY;
        copy(services(2,3,1),"a",MENDING,4);
        db.transaction(()->{db.seed(POOL,"IRON_INGOT",3);return null;});
        good("a",PICKAXE);
        time.now-=365*DAY;
        finish();
        assertEquals(3,collect("a").size());
        assertEquals(1,db.quantity("a","IRON_PICKAXE"));
        assertEquals(2,db.quantity("a",MENDING.asCopy().key()));
        copy(services(2,3,1),"a",MENDING,4);
    }

    @Test void movingToTheNewPoolKeepsCatalogOrdersAndJournal() throws Exception {
        equip("a",2,12,MENDING);
        sample("a",MENDING);
        equip("b",1,12);
        copy(SERVICES,"b",MENDING,4);
        db.transaction(()->{db.seed(POOL,"IRON_INGOT",3);return null;});
        give("b","EMERALD",2);
        good("b",PICKAXE);
        db.transaction(()->{db.registerSettlement("v-new");return null;});
        assertTrue(db.pendingWork("v-new","b").isEmpty(),"work of one settlement does not hold orders in another");
        var pending=db.pendingWork(POOL,"b");
        assertEquals(java.util.Set.of(MENDING.key(),"pickaxe"),pending.keySet());
        db.transaction(()->SERVICES.giveSample(db,"v-new","a","Later",give(db,"a",MENDING),4));
        int journal=journal(POOL).size()+journal("v-new").size();
        db.transaction(()->{db.adoptPool(POOL,"v-new");db.adoptPool(POOL,"v-new");return null;});
        assertEquals(List.of(new OrderStore.CatalogEntry(MENDING,"Nick-a",5)),db.catalog("v-new"));
        assertTrue(db.catalog(POOL).isEmpty());
        assertEquals(journal,journal("v-new").size());
        assertEquals(pending,db.pendingWork("v-new","b"));
        assertTrue(db.pendingWork(POOL,"b").isEmpty());
        time.now+=HALF_HOUR;
        finish();
        collect("b");
        assertEquals(1,db.quantity("b",MENDING.asCopy().key()));
        assertEquals(1,db.quantity("b","IRON_PICKAXE"));
    }
    private static Book give(OrderStore db,String player,Book book) throws SQLException {
        db.resolve(db.prepare(player,book.key(),1),true);
        return book;
    }

    @Test void aVersion5JournalKeepsItsEntriesAndAcceptsTheNewOnes() throws Exception {
        db.transaction(()->{
            db.seed(POOL,"WHEAT",40);
            db.consume(POOL,Map.of("WHEAT",16));
            db.recordSink("granary-1",POOL,"","WHEAT",8,"granary");
            return null;
        });
        var before=db.journalEntries(POOL,null);
        assertEquals(2,before.size());
        db.close();
        var file=dir.resolve("orders.db");
        try (var link=DriverManager.getConnection("jdbc:sqlite:"+file); var s=link.createStatement()) {
            s.execute("DROP VIEW settlement_catalog");
            for (String table:List.of("settlement_samples","service_jobs")) s.execute("DROP TABLE "+table);
            s.execute("DROP INDEX transcription_book");
            s.execute("DROP INDEX economy_journal_pool");
            s.execute("DROP INDEX economy_journal_kind");
            s.execute("ALTER TABLE economy_journal RENAME TO current");
            s.execute("""
                CREATE TABLE economy_journal(
                    id INTEGER PRIMARY KEY, idempotency_key TEXT UNIQUE, pool TEXT NOT NULL, actor TEXT NOT NULL DEFAULT '',
                    kind TEXT NOT NULL CHECK(kind IN ('SINK','CONSUMPTION','WORKSHOP_DEBIT','WORKSHOP_CREDIT','TRANSCRIPTION_COST','PROJECT_CONSUME')),
                    ref_id INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL, delta INTEGER NOT NULL CHECK(delta<>0),
                    reason TEXT NOT NULL DEFAULT '', utc INTEGER NOT NULL)
                """);
            s.execute("INSERT INTO economy_journal SELECT * FROM current");
            s.execute("DROP TABLE current");
            s.execute("CREATE INDEX economy_journal_pool ON economy_journal(pool,utc,id)");
            s.execute("CREATE INDEX economy_journal_kind ON economy_journal(kind,utc)");
            s.execute("PRAGMA user_version=5");
        }
        db=new OrderStore(file,time);
        reopen();
        assertEquals(before,db.journalEntries(POOL,null));
        assertFalse(db.transaction(()->db.recordSink("granary-1",POOL,"","WHEAT",8,"granary")),"its keys still work");
        equip("a",1,2,MENDING);
        assertTrue(sample("a",MENDING));
        db.transaction(()->{db.seed(POOL,"IRON_INGOT",3);return null;});
        good("a",PICKAXE);
        time.now+=HALF_HOUR;
        finish();
        assertEquals(2,collect("a").size());
        assertEquals(8,count(file,"PRAGMA user_version"));
        assertEquals(0,count(file,"SELECT count(*) FROM pragma_foreign_key_check"));
        assertEquals(0,count(file,"SELECT count(*) FROM sqlite_master WHERE name LIKE '%_v5'"));
        assertEquals(2,count(file,"SELECT count(*) FROM sqlite_master WHERE type='index' AND tbl_name='economy_journal' AND sql IS NOT NULL"));
        assertThrows(SQLException.class,()->{
            try (var link=DriverManager.getConnection("jdbc:sqlite:"+file); var s=link.createStatement()) {
                s.execute("INSERT INTO economy_journal(pool,kind,item,delta,utc) VALUES('x','LOST','WHEAT',1,1)");
            }
        });
    }

    /** Whatever players order, the journal explains every item that appeared or disappeared. */
    @Test void randomPlayBalancesTheJournal() throws Exception {
        long burned=0, copies=0;
        for (int seed=0;seed<4;seed++) {
            var random=new Random(seed);
            var file=dir.resolve("random"+seed+".db");
            var given=new TreeMap<String,Long>();
            db.close();
            db=new OrderStore(file,time);
            for (String pool:List.of(POOL,"v-desert")) db.transaction(()->{
                db.registerVillageTrade(pool,pool.equals(POOL)?VillageTrade.PLAINS:VillageTrade.DESERT);
                for (String item:List.of("WHEAT","COBBLESTONE","OAK_LOG","IRON_INGOT")) {
                    int n=1+random.nextInt(150);
                    db.seed(pool,item,n);
                    given.merge(item,(long)n,Long::sum);
                }
                return null;
            });
            for (int step=0;step<90;step++) {
                time.now+=random.nextInt(6)==0?DAY:random.nextInt(2000);
                db.transaction(()->{db.expire();db.finishTranscriptions();db.finishServices();new OrderEngine(ROTATION).tick(db);return null;});
                String player="p"+random.nextInt(3), pool=random.nextBoolean()?POOL:"v-desert";
                var book=random.nextBoolean()?MENDING:SHARP;
                if (random.nextBoolean()) collect(player);
                var gift=new ArrayList<>(MATERIALS.keySet());
                gift.addAll(List.of("EMERALD","EMERALD",book.key()));
                String item=gift.get(random.nextInt(gift.size()));
                int n=Book.is(item)?1:1+random.nextInt(24);
                give(player,item,n);
                given.merge(item,(long)n,Long::sum);
                try {
                    db.transaction(()->switch (random.nextInt(4)) {
                        case 0 -> SERVICES.giveSample(db,pool,player,player,book,4);
                        case 1 -> SERVICES.orderCopy(db,pool,player,book,4);
                        case 2 -> SERVICES.orderGood(db,new OrderEngine(ROTATION),pool,player,BREAD);
                        default -> SERVICES.orderGood(db,new OrderEngine(ROTATION),pool,player,PICKAXE);
                    });
                } catch (IllegalArgumentException refused) { /* the balance below proves nothing was taken */ }
                if (random.nextInt(12)==0) {db.close();db=new OrderStore(file,time);}
                var expected=new TreeMap<>(given);
                for (var entry:db.latestJournal("",10000)) expected.merge(entry.item(),entry.delta(),Long::sum);
                expected.values().removeIf(left->left==0);
                assertEquals(expected,everything(file),"seed "+seed+", step "+step);
            }
            assertEquals(0,count(file,"""
                SELECT count(*) FROM transcription_jobs j
                WHERE NOT EXISTS(SELECT 1 FROM economy_journal e WHERE e.kind='TRANSCRIPTION_COST' AND e.ref_id=j.job_id)
                    OR (SELECT count(*) FROM economy_journal e WHERE e.kind='SINK' AND e.ref_id=j.job_id AND e.reason LIKE 'transcription_fee:%')
                        <>(j.job_id NOT IN (SELECT job_id FROM settlement_samples WHERE job_id IS NOT NULL))
                    OR (SELECT count(*) FROM economy_journal e WHERE e.kind='TRANSCRIPTION_CREDIT' AND e.ref_id=j.job_id)<>(j.claimed_at IS NOT NULL)
                """),"every copy has its price and its delivery in the journal");
            assertEquals(0,count(file,"""
                SELECT count(*) FROM service_jobs j
                WHERE NOT EXISTS(SELECT 1 FROM economy_journal e WHERE e.kind='SERVICE_DEBIT' AND e.ref_id=j.job_id)
                    OR (SELECT count(*) FROM economy_journal e WHERE e.kind='SINK' AND e.ref_id=j.job_id AND e.reason LIKE 'service_fee:%')<>1
                    OR (SELECT count(*) FROM economy_journal e WHERE e.kind='SERVICE_CREDIT' AND e.ref_id=j.job_id)<>(j.claimed_at IS NOT NULL)
                """),"and so has every service");
            burned+=db.burned("",0);
            copies+=count(file,"SELECT count(*) FROM transcription_jobs WHERE job_id NOT IN (SELECT job_id FROM settlement_samples WHERE job_id IS NOT NULL)");
        }
        assertTrue(burned>0 && copies>5,"burned "+burned+", copies "+copies);
    }
    @Test void scriptoriumCardDescribesAllFourStatesAndQuotaLimit() {
        var rules=SERVICES.scriptorium();
        long now=1000L;
        var entry=new OrderStore.CatalogEntry(MENDING,"Nick-finder",3);

        var avail=rules.describeCard(entry,null,4,0,now);
        assertEquals(Services.ScriptoriumState.AVAILABLE,avail.state());
        assertEquals(3,avail.copiesLeft());
        assertEquals(0,avail.remainingSeconds());
        assertEquals(12,avail.price().get(Services.EMERALD));
        assertEquals(3,avail.price().get("PAPER"));
        assertEquals(1,avail.price().get("LEATHER"));
        assertEquals(8,avail.price().get("LAPIS_LAZULI"));
        assertEquals(HALF_HOUR,avail.workSeconds());
        assertEquals("Nick-finder",avail.discoverer());
        assertFalse(avail.quotaReached());

        var capped=rules.describeCard(entry,null,4,rules.dailyCopies(),now);
        assertEquals(Services.ScriptoriumState.AVAILABLE,capped.state());
        assertTrue(capped.quotaReached());

        var transcribing=rules.describeCard(entry,now+420,4,0,now);
        assertEquals(Services.ScriptoriumState.TRANSCRIBING,transcribing.state());
        assertEquals(420,transcribing.remainingSeconds());
        assertTrue(transcribing.price().isEmpty());
        assertEquals("Nick-finder",transcribing.discoverer());

        var ready=rules.describeCard(entry,now,4,0,now);
        assertEquals(Services.ScriptoriumState.READY,ready.state());
        assertEquals(0,ready.remainingSeconds());
        assertTrue(ready.price().isEmpty());

        var empty=new OrderStore.CatalogEntry(SHARP,"Nick-old",0);
        var needsSample=rules.describeCard(empty,null,1,0,now);
        assertEquals(Services.ScriptoriumState.NEEDS_SAMPLE,needsSample.state());
        assertEquals(0,needsSample.copiesLeft());
        assertTrue(needsSample.price().isEmpty());
        assertEquals("Nick-old",needsSample.discoverer());
    }

    @Test void scriptoriumBadgeCountsOnlyBookWorkAndTracksReadyVsActive() {
        var rules=SERVICES.scriptorium();
        long now=2000L;

        var emptyBadge=rules.describeBadge(0,Map.of(),now);
        assertEquals(0,emptyBadge.usedSlots());
        assertEquals(rules.slots(),emptyBadge.maxSlots());
        assertEquals(0,emptyBadge.activeForPlayer());
        assertEquals(0,emptyBadge.readyForPlayer());
        assertEquals(0,emptyBadge.soonestRemainingSeconds());

        var pending=Map.of(
            MENDING.key(),now+300,
            SHARP.key(),now-10,
            "bread",now+60
        );
        var badge=rules.describeBadge(2,pending,now);
        assertEquals(2,badge.usedSlots());
        assertEquals(rules.slots(),badge.maxSlots());
        assertEquals(1,badge.activeForPlayer());
        assertEquals(1,badge.readyForPlayer());
        assertEquals(300,badge.soonestRemainingSeconds());
        assertNull(badge.specialtyTitle());
    }

    private static Services specializedServices(boolean strict) {
        var spec=new Services.Specialization(strict,75,150,75,125,50,Map.of(
            VillageTrade.PLAINS,new Services.Specialty("Школа господарів і ремесла","Інструменти, лагодження",
                Set.of("minecraft:mending","minecraft:efficiency")),
            VillageTrade.DESERT,new Services.Specialty("Школа жару й піщаної варти","Мечі, вогонь",
                Set.of("minecraft:sharpness","minecraft:fire_aspect"))
        ));
        return new Services(50,new Services.Scriptorium(4,8,4,HALF_HOUR,4,2,MATERIALS,16,7*DAY,spec),List.of(BREAD,PICKAXE));
    }

    @Test void specialtyDiscountsPriceSpeedsUpAndGrantsMoreCopies() throws Exception {
        var spec=specializedServices(false);
        var rules=spec.scriptorium();
        var datapack=new Book("nova_structures:gravity",1);

        assertEquals(Services.SpecialtyFit.SPECIALTY,rules.fit(VillageTrade.PLAINS,MENDING));
        assertEquals(Services.SpecialtyFit.OFF_SPECIALTY,rules.fit(VillageTrade.PLAINS,SHARP));
        assertEquals(Services.SpecialtyFit.NEUTRAL,rules.fit(VillageTrade.PLAINS,datapack));

        equip("finder",3,0,MENDING,SHARP,datapack);
        assertTrue(db.transaction(()->spec.giveSample(db,POOL,"finder","Nick-finder",MENDING,4)));
        assertTrue(db.transaction(()->spec.giveSample(db,POOL,"finder","Nick-finder",SHARP,1)));
        assertTrue(db.transaction(()->spec.giveSample(db,POOL,"finder","Nick-finder",datapack,2)));

        assertEquals(12,db.catalogEntry(POOL,MENDING).copiesLeft(),"specialty grants 150% of 8 copies");
        assertEquals(4,db.catalogEntry(POOL,SHARP).copiesLeft(),"off-specialty grants 50% of 8 copies");
        assertEquals(8,db.catalogEntry(POOL,datapack).copiesLeft(),"datapack enchant stays neutral at 8 copies");

        assertEquals(9,rules.emeralds(MENDING,4,VillageTrade.PLAINS),"75% of 12 emeralds");
        assertEquals(18,rules.emeralds(SHARP,1,VillageTrade.PLAINS),"125% of 14 emeralds (Sharpness V) -> rounded 18");
        assertEquals(8,rules.emeralds(datapack,2,VillageTrade.PLAINS),"neutral stays at base 8 emeralds");
        assertEquals(1350,rules.secondsFor(VillageTrade.PLAINS,MENDING),"75% of 30 minutes");
        assertEquals(HALF_HOUR,rules.secondsFor(VillageTrade.PLAINS,SHARP));
        assertEquals(HALF_HOUR,rules.secondsFor(VillageTrade.PLAINS,datapack));

        equip("buyer",3,9+18+8);
        db.transaction(()->spec.orderCopy(db,POOL,"buyer",MENDING,4));
        db.transaction(()->spec.orderCopy(db,POOL,"buyer",SHARP,1));
        db.transaction(()->spec.orderCopy(db,POOL,"buyer",datapack,2));
        assertEquals(0,db.quantity("buyer",Services.EMERALD));
        var pending=db.pendingWork(POOL,"buyer");
        assertEquals(time.now+1350,pending.get(MENDING.key()));
        assertEquals(time.now+HALF_HOUR,pending.get(SHARP.key()));
        assertEquals(time.now+HALF_HOUR,pending.get(datapack.key()));
    }

    @Test void strictSpecializationRefusesOffSpecialtyWithRecommendation() throws Exception {
        var spec=specializedServices(true);
        equip("finder",1,0,SHARP);
        var before=db.balances("finder");
        int journalBefore=db.latestJournal("",100).size();

        var err=assertThrows(IllegalArgumentException.class,
            ()->db.transaction(()->spec.giveSample(db,POOL,"finder","Nick-finder",SHARP,1)));
        assertTrue(err.getMessage().contains("Пустеля"),err.getMessage());
        assertEquals(before,db.balances("finder"));
        assertEquals(journalBefore,db.latestJournal("",100).size());
        assertTrue(db.catalog(POOL).isEmpty());
    }

    @Test void scriptoriumCardAndBadgeIncludeSpecialization() {
        var rules=specializedServices(false).scriptorium();
        long now=2000L;

        var mendingCard=rules.describeCard(new OrderStore.CatalogEntry(MENDING,"Nick",12),null,4,0,now,VillageTrade.PLAINS);
        assertEquals(Services.SpecialtyFit.SPECIALTY,mendingCard.fit());
        assertEquals(9,mendingCard.price().get(Services.EMERALD));
        assertEquals(1350,mendingCard.workSeconds());

        var sharpCard=rules.describeCard(new OrderStore.CatalogEntry(SHARP,"Nick",4),null,1,0,now,VillageTrade.PLAINS);
        assertEquals(Services.SpecialtyFit.OFF_SPECIALTY,sharpCard.fit());
        assertEquals(18,sharpCard.price().get(Services.EMERALD));
        assertEquals(HALF_HOUR,sharpCard.workSeconds());

        var badge=rules.describeBadge(2,Map.of(),now,VillageTrade.PLAINS);
        assertEquals("Школа господарів і ремесла",badge.specialtyTitle());
        assertNull(rules.describeBadge(2,Map.of(),now,null).specialtyTitle());
    }

    @Test void defaultConfigDeclaresAllFiveBiomeSpecializations() throws Exception {
        String text=Files.readString(Path.of("src/main/resources/config.yml"));
        assertTrue(text.contains("specialization:"));
        assertTrue(text.contains("strict: false"));
        assertTrue(text.contains("specialty-emerald-percent: 75"));
        assertTrue(text.contains("specialty-copies-percent: 150"));
        assertTrue(text.contains("specialty-time-percent: 75"));
        assertTrue(text.contains("off-specialty-emerald-percent: 125"));
        assertTrue(text.contains("off-specialty-copies-percent: 50"));
        for (var trade:VillageTrade.values()) {
            assertTrue(text.contains("          "+trade.name()+":"),"missing biome "+trade.name());
        }
        for (String enchant:List.of("minecraft:mending","minecraft:infinity","minecraft:sharpness",
                "minecraft:density","minecraft:protection")) {
            assertTrue(text.contains("- "+enchant),"missing enchant "+enchant);
        }
        // Also double-check the actual Services.Specialization helper with the 5 biomes
        var empty=Services.Specialization.NONE;
        assertFalse(empty.active());
        assertEquals(Services.SpecialtyFit.NEUTRAL,empty.fit(VillageTrade.PLAINS,MENDING));
    }

    @Test void specializationQuotaAndWalletDeliverySurviveReopen() throws Exception {
        var specialization=new Services.Specialization(false,75,150,75,125,50,Map.of(
            VillageTrade.PLAINS,new Services.Specialty("Школа господарів і ремесла","Інструменти, лагодження",
                Set.of("minecraft:mending","minecraft:efficiency")),
            VillageTrade.DESERT,new Services.Specialty("Школа жару й піщаної варти","Мечі, вогонь",
                Set.of("minecraft:sharpness","minecraft:fire_aspect"))
        ));
        var spec=new Services(50,new Services.Scriptorium(4,8,2,HALF_HOUR,4,2,MATERIALS,16,7*DAY,specialization),List.of(BREAD,PICKAXE));
        var efficiency=new Book("minecraft:efficiency",5);
        String desert="v-desert";
        db.transaction(()->{db.registerVillageTrade(desert,VillageTrade.DESERT);return null;});

        equip("finder",4,0,MENDING,SHARP,efficiency,SHARP);
        assertTrue(db.transaction(()->spec.giveSample(db,POOL,"finder","Nick-finder",MENDING,4)));
        assertTrue(db.transaction(()->spec.giveSample(db,POOL,"finder","Nick-finder",SHARP,1)));
        assertTrue(db.transaction(()->spec.giveSample(db,POOL,"finder","Nick-finder",efficiency,1)));
        assertTrue(db.transaction(()->spec.giveSample(db,desert,"finder","Nick-finder",SHARP,1)));

        assertEquals(12,db.catalogEntry(POOL,MENDING).copiesLeft());
        assertEquals(4,db.catalogEntry(POOL,SHARP).copiesLeft());
        assertEquals(12,db.catalogEntry(desert,SHARP).copiesLeft());

        equip("buyer",4,9+18+11+11);
        long plainsMending=db.transaction(()->spec.orderCopy(db,POOL,"buyer",MENDING,4));
        long plainsSharp=db.transaction(()->spec.orderCopy(db,POOL,"buyer",SHARP,1));
        refused("Сьогодні",()->db.transaction(()->spec.orderCopy(db,POOL,"buyer",efficiency,1)));
        long desertSharp=db.transaction(()->spec.orderCopy(db,desert,"buyer",SHARP,1));

        assertEquals(27,db.burned(POOL,0),"9 + 18 emeralds burned in PLAINS");
        assertEquals(11,db.burned(desert,0),"11 emeralds burned in DESERT");

        reopen();
        time.now+=1350;
        finish();
        var readyEarly=collect("buyer");
        assertEquals(2,readyEarly.size(),"both specialty copies finish at 1350s");
        assertEquals(Set.of(plainsMending,desertSharp),
            readyEarly.stream().map(OrderStore.Finished::id).collect(java.util.stream.Collectors.toSet()));
        assertEquals(1,db.quantity("buyer",MENDING.asCopy().key()));
        assertEquals(1,db.quantity("buyer",SHARP.asCopy().key()));

        reopen();
        time.now+=450;
        finish();
        var readyLate=collect("buyer");
        assertEquals(List.of(new OrderStore.Finished(plainsSharp,POOL,true,SHARP.asCopy().key(),1)),readyLate);
        assertTrue(collect("buyer").isEmpty());
        assertEquals(1,db.quantity("buyer",MENDING.asCopy().key()));
        assertEquals(2,db.quantity("buyer",SHARP.asCopy().key()));
        assertEquals(27,db.burned(POOL,0));
        assertEquals(11,db.burned(desert,0));
    }

    @Test void sevenDayMultiplayerAntiInflationSafeguardsHold() throws Exception {
        String desert="v-desert-anti-infl";
        db.transaction(()->{db.registerVillageTrade(desert,VillageTrade.DESERT);return null;});
        var spec=new Services.Specialization(false,75,150,75,125,50,Map.of(
            VillageTrade.PLAINS,new Services.Specialty("Школа господарів","Інструменти",Set.of("minecraft:mending","minecraft:efficiency")),
            VillageTrade.DESERT,new Services.Specialty("Школа жару","Мечі",Set.of("minecraft:sharpness"))));
        var s=new Services(50,new Services.Scriptorium(2,8,2,HALF_HOUR,4,2,MATERIALS,8,7*DAY,spec,true),List.of(BREAD,PICKAXE));
        Book eff=new Book("minecraft:efficiency",5), unb=new Book("minecraft:unbreaking",3);

        // 1. Рідкість, рівень і біомна спеціалізація
        assertEquals(9,s.scriptorium().emeralds(MENDING,4,VillageTrade.PLAINS));   // 12 * 0.75
        assertEquals(15,s.scriptorium().emeralds(MENDING,4,VillageTrade.DESERT));  // 12 * 1.25
        assertEquals(12,s.scriptorium().copiesFor(VillageTrade.PLAINS,MENDING));   // 8 * 1.5
        assertEquals(4,s.scriptorium().copiesFor(VillageTrade.DESERT,MENDING));    // 8 * 0.5
        assertTrue(s.scriptorium().emeralds(eff,5,VillageTrade.PLAINS)>s.scriptorium().emeralds(MENDING,1,VillageTrade.PLAINS));

        // 2. Здаємо 2 книги в Лугоград (слоти заповнені: 2/2) і 1 у пустелі
        equip("p1",2,0,MENDING,eff);
        equip("p2",1,0,SHARP);
        assertTrue(db.transaction(()->s.giveSample(db,POOL,"p1","P1",MENDING,4)));
        assertTrue(db.transaction(()->s.giveSample(db,POOL,"p1","P1",eff,1)));
        assertTrue(db.transaction(()->s.giveSample(db,desert,"p2","P2",SHARP,1)));

        // Копія зі Скрипторію не може бути зразком
        refused("Копія",()->db.transaction(()->s.giveSample(db,POOL,"p1","P1",MENDING.asCopy(),4)));

        // 3. Ліміт слотів каталогу (2/2): 3-я книга одразу відхиляється до спливу idle-days
        equip("p3",1,0,unb);
        refused("немає місця",()->db.transaction(()->s.giveSample(db,POOL,"p3","P3",unb,1)));

        // 4. Добова квота 2/село/гравець + списання смарагдів у SINK
        equip("p2",4,100);
        equip("p3",4,100);
        db.transaction(()->s.orderCopy(db,POOL,"p2",MENDING,4));
        db.transaction(()->s.orderCopy(db,POOL,"p2",eff,1));
        time.now+=HALF_HOUR;
        finish();
        // 2 платні копії в POOL + 1 безкоштовна копія першовідкривача SHARP у desert
        assertEquals(3,collect("p2").size());
        refused("більше копій",()->db.transaction(()->s.orderCopy(db,POOL,"p2",MENDING,4)));

        // Через 7 діб невикористана книга може поступитися місцем, але спершу перевіряємо 7-денний потік
        time.now+=DAY;

        // SHARP у пустелі є профільним (12 копій)
        long desertCopies=db.catalogEntry(desert,SHARP).copiesLeft();
        assertEquals(12,desertCopies);
        equip("p1",2,100);
        for (int day=0;day<2;day++) {
            time.now+=DAY;
            db.transaction(()->s.orderCopy(db,desert,"p1",SHARP,1));
            time.now+=HALF_HOUR;
            finish();
            collect("p1");
        }
        // Кожен платний запис зафіксовано як SINK
        assertTrue(db.burned(POOL,0)>0);
        assertTrue(db.burned(desert,0)>0);

        // Через 7+ діб без замовлень unb витісняє найстарішу невикористану книгу в POOL
        time.now+=8*DAY;
        assertTrue(db.transaction(()->s.giveSample(db,POOL,"p3","P3",unb,1)));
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
                UNION ALL SELECT reward,amount-coalesce((SELECT sum(n) FROM payouts WHERE order_id=orders.id),0)
                    FROM orders WHERE state='OPEN'
                """)) {
            while (rows.next()) result.merge(rows.getString(1),rows.getLong(2),Long::sum);
        }
        result.values().removeIf(n->n==0);
        return result;
    }
}
