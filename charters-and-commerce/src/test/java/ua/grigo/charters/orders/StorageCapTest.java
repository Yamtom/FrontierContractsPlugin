package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** Whatever players do and in whatever order, a settlement does not end up with more than its store holds. */
class StorageCapTest {
    private static final long DAY=86400;
    private static final String POOL="v-cap", FUND=OrderStore.fund(POOL);
    private static final List<OrderRotation.Candidate> CATALOG=List.of(
        new OrderRotation.Candidate("logs",new Spec("Колоди",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",44,48),128),
        new OrderRotation.Candidate("wheat",new Spec("Пшениця",Spec.Kind.SUPPLY,"WHEAT","","",24,"OAK_LOG",15,48),64),
        new OrderRotation.Candidate("stone",new Spec("Бруківка",Spec.Kind.SUPPLY,"COBBLESTONE","","",32,"WHEAT",16,48),128));
    /** The shipped limits. */
    private static final OrderStore.StorageCap CAP=new OrderStore.StorageCap(512,
        Map.of("COBBLESTONE",512,"OAK_LOG",384,"WHEAT",384,"SPRUCE_LOG",256,"SPRUCE_PLANKS",256));
    /** A winter in which every raid doubles the demand once more. */
    private static final VillageLife HARD=new VillageLife(7*DAY,List.of(new VillageLife.Mood("Зима","",Map.of("OAK_LOG",200,"WHEAT",130))),
        0,List.of(),new VillageLife.Mood("Після нальоту","",Map.of("COBBLESTONE",200,"OAK_LOG",200,"WHEAT",140)),2*DAY,75,150,80);
    private static final OrderRotation.Income NO_INCOME=new OrderRotation.Income(0,Map.of());
    private static final OrderRotation.Upkeep DAILY=new OrderRotation.Upkeep(DAY,25,50);
    private static final OrderRotation.Personal PERSONAL=new OrderRotation.Personal(DAY,List.of(32,64,128),List.of(5,10,15),2,7*DAY,
        "DIAMOND",List.of(0,1,2),40,List.of(new OrderRotation.SpecialItem("Залізо","IRON_INGOT",16,""),new OrderRotation.SpecialItem("Хліб","BREAD",48,"")));

    private static final class Time extends Clock {
        long now=Instant.parse("2026-12-30T12:00:00Z").getEpochSecond();
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return Instant.ofEpochSecond(now); }
    }

    @TempDir Path dir;
    private final Time time=new Time();
    private OrderStore db;

    @BeforeEach void open() throws Exception {
        db=new OrderStore(dir.resolve("orders.db"),time);
        db.rules(new OrderStore.Rules(0,0,List.of(new OrderStore.Rank("Знайомий",1,0),new OrderStore.Rank("Друг",2,0),new OrderStore.Rank("Шанований",3,0)),"EMERALD"));
    }
    @AfterEach void close() throws Exception { db.close(); }

    private static OrderEngine engine(VillageLife life,OrderRotation.Income income,OrderRotation.Upkeep upkeep,Project project,OrderStore.StorageCap cap) {
        return new OrderEngine(new OrderRotation("system",2,CATALOG,income,0,300,upkeep,OrderRotation.CARPENTRY,
            OrderRotation.plankTradeFor(OrderRotation.CARPENTRY,16),life),OrderEngine.Tuning.NONE,project,cap);
    }
    private static OrderEngine engine(VillageLife life) { return engine(life,NO_INCOME,OrderRotation.Upkeep.NONE,Project.NONE,CAP); }
    private void village(VillageTrade trade,Map<String,Integer> stock) throws Exception {
        change(()->{
            if (trade==null) db.registerSettlement(POOL); else db.registerVillageTrade(POOL,trade);
            for (var entry:stock.entrySet()) db.seed(POOL,entry.getKey(),entry.getValue());
            return null;
        });
    }
    private <T> T change(OrderStore.Work<T> work) throws Exception { return db.transaction(work); }
    private void tick(OrderEngine engine) throws Exception { change(()->{db.expire();engine.tick(db);return null;}); }
    private void give(String actor,String item,int n) throws Exception { change(()->{db.resolve(db.prepare(actor,item,n),true);return null;}); }
    private void donate(OrderEngine engine,String item,int n) throws Exception {
        give("farm",item,n);
        change(()->{db.fund("farm",POOL,item,n,engine.storageLimit(db,POOL,item));return null;});
    }
    private void refuse(OrderEngine engine,String item,int n,String why) throws Exception {
        give("farm",item,n);
        long before=db.quantity("farm",item), stock=db.quantity(FUND,item);
        var error=assertThrows(IllegalArgumentException.class,()->change(()->{db.fund("farm",POOL,item,n,engine.storageLimit(db,POOL,item));return null;}));
        assertTrue(error.getMessage().contains(why),error.getMessage());
        assertEquals(before,db.quantity("farm",item));
        assertEquals(stock,db.quantity(FUND,item));
    }
    private void fill(OrderStore.Order card,String actor) throws Exception {
        int n=card.spec().goal()-card.done();
        give(actor,card.spec().itemKey(),n);
        change(()->db.contribute(card.id(),actor,Spec.Kind.SUPPLY,n));
    }
    /** One accepted contribution makes a player known here. */
    private void befriend(String actor) throws Exception {
        long id=change(()->db.publish(POOL,new Spec("Знайомство",Spec.Kind.SUPPLY,"DIRT","","",64,"STICK",64,1)));
        fill(db.order(id),actor);
    }

    @Test void anAcceptedRequestKeepsItsRoom() throws Exception {
        village(null,Map.of("COBBLESTONE",300,"OAK_LOG",128,"WHEAT",60,"STICK",64));
        befriend("friend");
        var engine=engine(VillageLife.NONE);
        long id=change(()->db.publishPersonal(POOL,"friend",false,new Spec("Особисте",Spec.Kind.SUPPLY,"COBBLESTONE","","",128,"WHEAT",60,24)));
        assertEquals(new OrderStore.Room(512,300,128),engine.room(db,POOL,"COBBLESTONE"));
        refuse(engine,"COBBLESTONE",212,"щонайбільше 84 (зараз 300/512, під замовлення зайнято 128)");
        donate(engine,"COBBLESTONE",84);
        refuse(engine,"COBBLESTONE",1,"зараз 384/512, а решту місця зайнято відкритими замовленнями (128)");
        fill(db.order(id),"friend");
        assertEquals(512,db.quantity(FUND,"COBBLESTONE"));
        refuse(engine,"COBBLESTONE",1,"вже заповнений (512/512)");
    }

    @Test void aReservedPaymentKeepsItsRoomUntilItIsEarned() throws Exception {
        village(null,Map.of("COBBLESTONE",512));
        var engine=engine(VillageLife.NONE);
        tick(engine);
        var logs=db.board(0,POOL).getFirst();
        assertEquals("OAK_LOG",logs.spec().itemKey());
        assertEquals(512-44,db.quantity(FUND,"COBBLESTONE"));
        refuse(engine,"COBBLESTONE",44,"решту місця зайнято");
        time.now=logs.end();
        change(()->{db.expire();return null;});
        assertEquals(512,db.quantity(FUND,"COBBLESTONE"),"an expired card brings the stock back to the limit, not over it");
        tick(engine);
        fill(db.board(0,POOL).getFirst(),"a");
        assertEquals(44,engine.room(db,POOL,"COBBLESTONE").free(),"an earned payment makes room");
    }

    @Test void aRunningBatchKeepsItsRoom() throws Exception {
        village(VillageTrade.TAIGA,Map.of("SPRUCE_LOG",4));
        var engine=engine(VillageLife.NONE);
        tick(engine);
        assertNotNull(db.pendingBatch(POOL));
        refuse(engine,"SPRUCE_PLANKS",256,"щонайбільше 240");
        donate(engine,"SPRUCE_PLANKS",240);
        time.now+=300;
        change(()->{db.finishBatches();return null;});
        assertEquals(256,db.quantity(FUND,"SPRUCE_PLANKS"));
    }

    @Test void aRaidDoesNotAskForMoreThanTheStoreHolds() throws Exception {
        village(null,Map.of("COBBLESTONE",400,"OAK_LOG",368,"WHEAT",384));
        var engine=engine(HARD);
        change(()->{engine.afterRaid(db,POOL);return null;});
        assertEquals(384,engine.goals(db,POOL).get("OAK_LOG"),"twice the usual 256 would not fit");
        for (int i=0;i<40;i++) {
            for (var card:db.board(0,POOL)) fill(card,"a");
            tick(engine);
            assertTrue(db.quantity(FUND,"OAK_LOG")<=384,"logs "+db.quantity(FUND,"OAK_LOG"));
        }
    }

    @Test void urgencyDoesNotDependOnTheLimit() throws Exception {
        village(null,Map.of("COBBLESTONE",400,"OAK_LOG",120,"WHEAT",384));
        change(()->{db.raid(POOL,2*DAY);return null;});
        var logs=engine(HARD).observe(db,POOL).candidates().stream().filter(a->a.candidate().id().equals("logs")).findFirst().orElseThrow();
        assertEquals(512,logs.demand());
        assertEquals(384-120,logs.missing(),"only what fits");
        assertTrue(logs.need().urgent(),"but three quarters of the need are still missing");
    }

    @Test void incomeStopsAtTheLimitWithAndWithoutUpkeep() throws Exception {
        village(null,Map.of());
        var income=new OrderRotation.Income(DAY,Map.of("COBBLESTONE",new OrderRotation.Stock(16,64)));
        for (var upkeep:List.of(OrderRotation.Upkeep.NONE,DAILY)) {
            var engine=engine(VillageLife.NONE,income,upkeep,Project.NONE,new OrderStore.StorageCap(0,Map.of("COBBLESTONE",20)));
            for (int day=0;day<6;day++) {
                time.now+=DAY;
                tick(engine);
                assertTrue(db.quantity(FUND,"COBBLESTONE")+db.reservedRewards(POOL,"COBBLESTONE",false)<=20);
            }
        }
        var free=engine(VillageLife.NONE,income,OrderRotation.Upkeep.NONE,Project.NONE,OrderStore.StorageCap.UNLIMITED);
        for (int day=0;day<6;day++) { time.now+=DAY; tick(free); }
        assertTrue(db.quantity(FUND,"COBBLESTONE")+db.reservedRewards(POOL,"COBBLESTONE",false)>20,"without a limit the income goes on");
    }

    @Test void theElderAsksForSomethingThatStillFits() throws Exception {
        village(null,Map.of("STICK",64,"IRON_INGOT",512));
        befriend("friend");
        var engine=engine(VillageLife.NONE);
        assertEquals("BREAD",special(engine),"iron is full, so the next thing on the list");
        change(()->{db.seed(POOL,"BREAD",512);return null;});
        assertEquals("IRON_INGOT",special(engine),"other people's gifts do not cost the player the request");
    }
    private String special(OrderEngine engine) throws Exception {
        return engine.personalOffers(db,POOL,"friend",PERSONAL).stream().filter(OrderEngine.Offer::special).findFirst().orElseThrow().spec().itemKey();
    }

    /** Half of a goal of 2000 is above the limit, and the settlement once lived on without ever asking for anything. */
    @Test void aGoalAboveTheLimitDoesNotFreezeTheSettlement() throws Exception {
        village(null,Map.of("COBBLESTONE",1500,"OAK_LOG",1500,"WHEAT",1500));
        var large=CATALOG.stream().map(c->new OrderRotation.Candidate(c.id(),c.spec(),2000)).toList();
        var engine=new OrderEngine(new OrderRotation("system",2,large,NO_INCOME,0,300,DAILY),OrderEngine.Tuning.NONE,Project.NONE,CAP);
        int cards=0;
        for (int day=0;day<60;day++) {
            tick(engine);
            for (var card:db.board(0,POOL)) { fill(card,"a"); cards++; }
            time.now+=DAY;
        }
        assertTrue(cards>40,cards+" cards");
        for (var item:List.of("COBBLESTONE","OAK_LOG","WHEAT")) {
            var room=engine.room(db,POOL,item);
            assertTrue(room.stock()+room.taken()<=room.limit(),item+" "+room);
        }
    }

    @Test void theAdministratorsOrderHasToFitToo() throws Exception {
        village(null,Map.of("OAK_LOG",300,"IRON_INGOT",48,"STONE",512));
        var engine=engine(VillageLife.NONE);
        var wood=new Spec("Деревина",Spec.Kind.SUPPLY,"OAK_LOG","","",128,"IRON_INGOT",16,168);
        var error=assertThrows(IllegalArgumentException.class,()->change(()->engine.publish(db,POOL,wood)));
        assertEquals("Замовлення просить 128. У склад вміститься ще щонайбільше 84 (зараз 300/384).",error.getMessage());
        assertEquals(48,db.quantity(FUND,"IRON_INGOT"),"nothing was reserved");
        assertTrue(db.board(0,POOL).isEmpty());
        long id=change(()->engine.publish(db,POOL,wood.resized("Деревина",84,"IRON_INGOT",16,168)));
        fill(db.order(id),"a");
        assertEquals(384,db.quantity(FUND,"OAK_LOG"));
        var tools=new Spec("Кирки",Spec.Kind.CRAFT,"IRON_PICKAXE","","",4,"IRON_INGOT",16,168);
        change(()->engine.publish(db,POOL,tools));
        var haul=new Spec("Камінь",Spec.Kind.DELIVER,"STONE","world,0,64,0","world,200,64,0",64,"IRON_INGOT",16,1);
        change(()->engine.publish(db,POOL,haul));
        assertEquals(new OrderStore.Room(512,448,64),engine.room(db,POOL,"STONE"),"cargo from a full store takes no more room");
        time.now+=3600;
        assertEquals(0,engine.room(db,POOL,"STONE").free(),"the term is over, but the cargo has not come back yet");
        change(()->{db.expire();return null;});
        assertEquals(512,db.quantity(FUND,"STONE"));
    }

    @Test void theWorkshopHasRoomForItsBatches() throws Exception {
        village(VillageTrade.TAIGA,Map.of("SPRUCE_LOG",64));
        var big=new OrderRotation.Recipe("spruce_planks","SPRUCE_LOG",64,"SPRUCE_PLANKS",256);
        var engine=new OrderEngine(new OrderRotation("system",2,CATALOG,NO_INCOME,0,300,OrderRotation.Upkeep.NONE,big,
            OrderRotation.plankTradeFor(big,16),VillageLife.NONE),OrderEngine.Tuning.NONE,Project.NONE,CAP);
        assertEquals(512,engine.storageLimit(db,POOL,"SPRUCE_PLANKS"));
        assertEquals(256,engine.storageLimit(db,POOL,"SPRUCE_LOG"));
        donate(engine,"SPRUCE_PLANKS",255);
        tick(engine);
        assertNotNull(db.pendingBatch(POOL));
        refuse(engine,"SPRUCE_PLANKS",2,"щонайбільше 1");
        time.now+=300;
        change(()->{db.finishBatches();return null;});
        assertEquals(1,engine.room(db,POOL,"SPRUCE_PLANKS").free());
        assertEquals(511,db.quantity(FUND,"SPRUCE_PLANKS")+db.reservedRewards(POOL,"SPRUCE_PLANKS",false),"with what the exchange card pays");
    }

    @Test void localPurchasesStopAtTheLimitAndGoOnWhenThereIsRoom() throws Exception {
        village(VillageTrade.PLAINS,Map.of("COBBLESTONE",300,"OAK_LOG",128,"WHEAT",64));
        var engine=engine(VillageLife.NONE,NO_INCOME,DAILY,Project.NONE,new OrderStore.StorageCap(16,Map.of("COBBLESTONE",512,"OAK_LOG",384,"WHEAT",384)));
        int bought=0;
        for (int day=0;day<12;day++) {
            for (int i=0;i<4;i++) {
                tick(engine);
                for (var card:db.board(0,POOL)) if (db.regionalOrder(card.id())) {
                    if (card.spec().itemKey().equals("CARROT")) bought+=card.spec().goal();
                    fill(card,"a");
                }
                assertTrue(db.quantity(FUND,"CARROT")<=16,"carrots "+db.quantity(FUND,"CARROT"));
            }
            time.now+=DAY;
        }
        assertTrue(bought>16,"the village goes on buying what it uses up: "+bought);
    }

    @Test void onlyASettlementWithAnUnfinishedStorehouseCanExpand() throws Exception {
        village(null,Map.of("WHEAT",100));
        change(()->{db.seed("system","WHEAT",10);return null;});
        var project=new Project("Амбар",50,List.of(new Project.Stage("Підмурок",Map.of("COBBLESTONE",32))));
        var engine=engine(VillageLife.NONE,NO_INCOME,OrderRotation.Upkeep.NONE,project,CAP);
        tick(engine);
        assertFalse(engine.canExpand(db,"system"),"the shared fund builds nothing");
        assertTrue(engine.canExpand(db,POOL));
        assertFalse(engine.expanded(db,POOL));
        for (var card:db.board(0,POOL)) if (card.spec().title().startsWith("Амбар")) fill(card,"a");
        tick(engine);
        assertTrue(engine.expanded(db,POOL));
        assertFalse(engine.canExpand(db,POOL));
        assertEquals(576,engine.storageLimit(db,POOL,"WHEAT"));
        assertFalse(engine(VillageLife.NONE).canExpand(db,POOL),"nor without a project");
    }

    @Test void noOrderOfEventsLiftsTheStockOverTheLimit() throws Exception {
        village(null,Map.of("COBBLESTONE",100,"OAK_LOG",80,"WHEAT",60,"STICK",192));
        for (var who:List.of("p0","p1","p2")) befriend(who);
        var small=new OrderStore.StorageCap(200,Map.of("OAK_LOG",150,"WHEAT",120));
        var engine=engine(HARD,new OrderRotation.Income(DAY,Map.of("WHEAT",new OrderRotation.Stock(8,500))),DAILY,Project.NONE,small);
        var plain=new OrderRotation.Personal(DAY,List.of(32,64,128),List.of(5,10,15),4,0,"DIAMOND",List.of(),40,List.of());
        var random=new Random(7);
        var items=List.of("COBBLESTONE","OAK_LOG","WHEAT");
        int refused=0, donated=0, full=0;
        for (int step=0;step<900;step++) {
            time.now+=random.nextInt(4*3600);
            String who="p"+random.nextInt(3), item=items.get(random.nextInt(3));
            tick(engine);
            switch (random.nextInt(6)) {
                case 0,1 -> {
                    int n=1+random.nextInt(60);
                    give("farm",item,n);
                    try {
                        change(()->{db.fund("farm",POOL,item,n,engine.storageLimit(db,POOL,item));return null;});
                        donated+=n;
                    } catch (IllegalArgumentException tooMuch) { refused++; }
                }
                case 2 -> { for (var offer:engine.personalOffers(db,POOL,who,plain)) change(()->engine.acceptPersonal(db,POOL,who,plain,offer)); }
                case 3 -> { for (var card:db.personal(POOL,who)) fill(card,who); }
                case 4 -> { var board=db.board(0,POOL); if (!board.isEmpty()) fill(board.get(random.nextInt(board.size())),who); }
                default -> { if (random.nextInt(4)==0) change(()->{engine.afterRaid(db,POOL);return null;}); }
            }
            for (var each:items) {
                var room=engine.room(db,POOL,each);
                assertTrue(room.stock()+room.taken()<=room.limit(),"step "+step+" "+each+" "+room);
                if (room.free()==0) full++;
            }
        }
        assertTrue(refused>50 && donated>1000 && full>50,"the limit was really tried: "+refused+" refusals, "+donated+" given, "+full+" times full");
    }
}
