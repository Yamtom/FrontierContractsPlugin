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

class RegionalEconomyTest {
    private static final String FARM="v-farm", FORGE="v-forge";
    private static final RegionalEconomy.Need WHEAT=new RegionalEconomy.Need(
        "WHEAT",16,16,"COBBLESTONE",24,16,"Зерно для плавильників");
    private static final RegionalEconomy.Need IRON=new RegionalEconomy.Need(
        "IRON_INGOT",4,4,"WHEAT",10,6,"Залізо для серпів");
    private static final OrderRotation.Income NO_INCOME=new OrderRotation.Income(0,Map.of());
    private static final RegionalEconomy.Production PRODUCTION=new RegionalEconomy.Production(
        new OrderRotation.Recipe("forge","RAW_IRON",8,"IRON_INGOT",8),Map.of("WHEAT",4,"COAL",2),300,48,"");
    private static final RegionalEconomy PLAN=new RegionalEconomy(Map.of(
        VillageTrade.PLAINS,new RegionalEconomy.Profile(NO_INCOME,Map.of("WHEAT",32),List.of(IRON),null),
        VillageTrade.DESERT,new RegionalEconomy.Profile(NO_INCOME,Map.of("IRON_INGOT",4),List.of(WHEAT),PRODUCTION)),
        List.of(),4096,2,48);

    private static final class Time extends Clock {
        long seconds=1_800_000_000;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochSecond(seconds); }
    }

    @TempDir Path dir;
    private final Time time=new Time();
    private OrderStore db;

    @BeforeEach void open() throws Exception { db=new OrderStore(dir.resolve("orders.db"),time); }
    @AfterEach void close() throws Exception { db.close(); }
    private void villages(String forgeWorld) throws Exception {
        db.transaction(()->{
            db.registerVillageTrade(FARM,VillageTrade.PLAINS);
            db.registerVillageTrade(FORGE,VillageTrade.DESERT);
            db.saveVillageBell(FARM,"world",0,64,0,true);
            db.saveVillageBell(FORGE,forgeWorld,128,64,0,true);
            db.seed(FARM,"WHEAT",128);
            db.seed(FORGE,"COBBLESTONE",128);
            db.seed(FORGE,"COAL",8);
            db.seed(FORGE,"RAW_IRON",24);
            return null;
        });
    }

    private OrderEngine engine() {
        return engine(new OrderRotation.Upkeep(3600,100,0));
    }

    private OrderEngine engine(OrderRotation.Upkeep upkeep) {
        var plan=new OrderRotation("system",2,List.of(new OrderRotation.Candidate("stone",
            new Spec("Бруківка",Spec.Kind.SUPPLY,"COBBLESTONE","","",16,"OAK_LOG",4,48),64)),
            NO_INCOME,86400,0,upkeep);
        return new OrderEngine(plan,OrderEngine.Tuning.NONE,Project.NONE,
            OrderStore.StorageCap.UNLIMITED,OrderEngine.Pace.ALWAYS,PLAN);
    }
    private void tick(OrderEngine engine) throws Exception {
        db.transaction(()->{db.expire();engine.tick(db);return null;});
    }
    private long stock(String pool,String item) throws Exception {
        return db.quantity(OrderStore.fund(pool),item);
    }
    private long owned(String pool,String item) throws Exception {
        return stock(pool,item)+db.reservedRewards(pool,item,false);
    }
    private OrderStore.Order route(String receiver,String item) throws Exception {
        return db.openOrdersInPool(receiver).stream()
            .filter(o->o.spec().kind()==Spec.Kind.DELIVER && o.spec().target().equals(item)).findFirst().orElseThrow();
    }
    private void deliver(OrderStore.Order order,int n) throws Exception {
        db.transaction(()->{db.pickup(order.id(),"carrier",n);db.contribute(order.id(),"carrier",Spec.Kind.DELIVER,n);return null;});
    }

    @Test void twoVillagesAutomaticallyTradeFoodForIronAndRepeatAfterUse() throws Exception {
        villages("world");
        var engine=engine();
        tick(engine);
        var food=route(FORGE,"WHEAT");
        assertEquals(FARM,db.routeSource(food.id()));
        assertEquals(112,owned(FARM,"WHEAT"));
        assertEquals(0,stock(FORGE,"WHEAT"));
        assertTrue(db.board(0,FARM).stream().anyMatch(o->o.id()==food.id()));
        assertEquals(16,db.projectedStock(FORGE,"WHEAT",0));
        deliver(food,16);
        assertEquals(16,stock(FORGE,"WHEAT"));
        assertEquals(16,db.paid(food.id(),"carrier"));
        tick(engine);
        assertEquals(12,stock(FORGE,"WHEAT"));
        assertEquals(6,stock(FORGE,"COAL"));
        assertEquals(16,stock(FORGE,"RAW_IRON"));
        assertNotNull(db.pendingBatch(FORGE));

        time.seconds+=300;
        tick(engine);
        var iron=route(FARM,"IRON_INGOT");
        assertEquals(FORGE,db.routeSource(iron.id()));
        assertEquals(4,stock(FORGE,"IRON_INGOT"));
        deliver(iron,4);
        assertEquals(4,stock(FARM,"IRON_INGOT"));
        time.seconds+=3600;
        tick(engine);
        assertEquals(0,stock(FARM,"IRON_INGOT"));
        tick(engine);
        assertNotEquals(iron.id(),route(FARM,"IRON_INGOT").id());
        assertNotEquals(food.id(),route(FORGE,"WHEAT").id());
    }

    @Test void expiryReturnsOnlyUndeliveredCargoAndPaysAcceptedShareAfterRestart() throws Exception {
        villages("world");
        var engine=engine(OrderRotation.Upkeep.NONE);
        tick(engine);
        var food=route(FORGE,"WHEAT");
        deliver(food,8);
        db.transaction(()->{db.pickup(food.id(),"second",8);return null;});
        assertEquals(120,db.projectedStock(FARM,"WHEAT",0)+db.reservedRewards(FARM,"WHEAT",false));
        close();
        open();
        time.seconds=food.end();
        db.transaction(()->{db.expire();db.expire();return null;});
        assertEquals("EXPIRED",db.order(food.id()).state());
        assertEquals(120,owned(FARM,"WHEAT"));
        assertEquals(8,stock(FORGE,"WHEAT"));
        assertEquals(120,owned(FORGE,"COBBLESTONE"));
        assertEquals(8,db.paid(food.id(),"carrier"));
        assertEquals(0,db.paid(food.id(),"second"));
        assertEquals(0,db.carried(food.id(),"second"));
    }

    @Test void crossWorldSupplierLeavesFallbackAndSameWorldCanReplaceUntouchedCard() throws Exception {
        villages("other");
        var engine=engine(OrderRotation.Upkeep.NONE);
        tick(engine);
        long fallback=db.lastRotationOrder(FORGE,WHEAT.fallback().id());
        assertTrue(fallback>0);
        assertEquals(0,db.activeRoutes(FORGE));
        assertEquals(128,owned(FARM,"WHEAT"));
        db.transaction(()->{db.saveVillageBell(FORGE,"world",128,64,0,true);return null;});
        tick(engine);
        assertEquals("CANCELLED",db.order(fallback).state());
        assertEquals(FARM,db.routeSource(route(FORGE,"WHEAT").id()));
    }

    @Test void publicationReservesCapacityAndRollsBackBothFundsOnFailure() throws Exception {
        villages("world");
        var sample=new Spec("Рейс",Spec.Kind.DELIVER,"WHEAT","world\n0\n64\n0\n12",
            "world\n128\n64\n0\n12",16,"COBBLESTONE",16,48);
        assertThrows(IllegalArgumentException.class,
            ()->db.transaction(()->db.publishRoute(FARM,FORGE,sample,8)));
        assertEquals(128,stock(FARM,"WHEAT"));
        assertEquals(128,stock(FORGE,"COBBLESTONE"));
        db.transaction(()->db.publishRoute(FARM,FORGE,sample,16));
        assertEquals(0,db.room(FORGE,"WHEAT",16).free());
        assertEquals(0,db.room(FARM,"WHEAT",128).free());
        assertThrows(IllegalArgumentException.class,
            ()->db.transaction(()->db.publishRoute(FARM,FORGE,sample,16)));
        assertEquals(112,stock(FARM,"WHEAT"));
        assertEquals(112,stock(FORGE,"COBBLESTONE"));
    }

    @Test void forgeRolePersistsAndAnExplicitProfileTakesPriority() throws Exception {
        villages("world");
        var auto=new RegionalEconomy(PLAN.profiles(),List.of(),4096,2,48,2,Map.of());
        assertEquals(VillageTrade.PLAINS,auto.trade(db,FARM));
        db.transaction(()->{db.registerForge(FARM);db.registerForge(FARM);return null;});
        close();
        open();
        assertEquals(VillageTrade.DESERT,auto.trade(db,FARM));
        assertEquals(VillageTrade.PLAINS,db.villageTrade(FARM));
        var override=new RegionalEconomy(PLAN.profiles(),List.of(),4096,2,48,2,Map.of(FARM,VillageTrade.PLAINS));
        assertEquals(VillageTrade.PLAINS,override.trade(db,FARM));
    }

    @Test void remainingDeficitDoesNotOpenASecondSimultaneousRouteForTheSameItem() throws Exception {
        villages("world");
        var bulk=new RegionalEconomy.Need("WHEAT",96,16,"COBBLESTONE",24,16,"Зерно для плавильників");
        db.transaction(()->{
            PLAN.dispatch(db,FORGE,List.of(bulk),List.of(),item->0);
            PLAN.dispatch(db,FORGE,List.of(bulk),List.of(),item->0);
            return null;
        });
        assertEquals(1,db.activeRoutes(FORGE));
        assertEquals(64,route(FORGE,"WHEAT").spec().goal());
    }
}
