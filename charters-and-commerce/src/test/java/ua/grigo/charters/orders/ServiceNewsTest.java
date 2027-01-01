package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** Players learn that a service stopped or goes on, and why, once and only if it concerns them. */
class ServiceNewsTest {
    private static final long DAY=86400, SETTLE=900;
    private static final String POOL="v-plains", FUND=OrderStore.fund(POOL);
    private static final Book MENDING=new Book("minecraft:mending",1);
    private static final Services.Good BREAD=new Services.Good("bread","Хліб",Map.of("WHEAT",24),1,"BREAD",8,1800,
        new Services.Voice("Пекар розпалив піч",Map.of("WHEAT","Пекар погасив піч: зерна немає")));
    private static final Services.Good PICKAXE=new Services.Good("pickaxe","Кирка",Map.of("IRON_INGOT",3),2,"IRON_PICKAXE",1,1800);
    private static final Services.Scriptorium DESK=new Services.Scriptorium(4,1,4,1800,0,0,Map.of(),16,7*DAY);
    private static final Services SERVICES=services(List.of(BREAD),null);
    private static final String STOPPED="bread lacks WHEAT", GOES_ON="bread works";

    private static Services services(List<Services.Good> goods,Services.Scriptorium desk) {
        return new Services(50,desk,goods,new Services.News(SETTLE,7*DAY));
    }
    /** Half of the goal of 64 stays with the settlement, so bread needs 56 wheat. Festivities double the goal. */
    private static OrderEngine engine(VillageLife life) { return engine(life,OrderEngine.Pace.ALWAYS); }
    private static OrderEngine engine(VillageLife life,OrderEngine.Pace pace) {
        return new OrderEngine(new OrderRotation("system",2,List.of(
            new OrderRotation.Candidate("wheat",new Spec("Пшениця",Spec.Kind.SUPPLY,"WHEAT","","",24,"OAK_LOG",15,48),64)),
            new OrderRotation.Income(0,Map.of()),0,0,new OrderRotation.Upkeep(30*DAY,25,50),
            OrderRotation.CARPENTRY,OrderRotation.plankTradeFor(OrderRotation.CARPENTRY,16),life),
            OrderEngine.Tuning.NONE,Project.NONE,OrderStore.StorageCap.UNLIMITED,pace);
    }
    private static final OrderEngine ENGINE=engine(VillageLife.NONE);
    private static final OrderEngine FEAST=engine(new VillageLife(DAY,List.of(
        new VillageLife.Mood("Свято","Село пече на свято",Map.of("WHEAT",200))),0,List.of(),null,0,0,100,100));

    private static final class Time extends Clock {
        long now=Instant.parse("2026-12-31T12:00:00Z").getEpochSecond();
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return Instant.ofEpochSecond(now); }
    }

    @TempDir Path dir;
    private final Time time=new Time();
    private OrderStore db;

    @BeforeEach void open() throws Exception {
        db=new OrderStore(dir.resolve("orders.db"),time);
        db.transaction(()->{db.registerVillageTrade(POOL,VillageTrade.PLAINS);return null;});
        worked("worker");
        time.now+=60;
    }
    @AfterEach void close() throws Exception { db.close(); }

    private void worked(String player) throws Exception {
        db.transaction(()->{
            db.seed(POOL,"OAK_LOG",16);
            long order=db.publish(POOL,new Spec("Глина",Spec.Kind.SUPPLY,"CLAY_BALL","","",1,"OAK_LOG",1,48));
            db.resolve(db.prepare(player,"CLAY_BALL",1),true);
            db.contribute(order,player,Spec.Kind.SUPPLY,1);
            return null;
        });
    }
    /** Sets the stock behind the plugin's back, so that no reason is recorded. */
    private void stock(String item,int n) throws Exception {
        try (var other=DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("orders.db"));
             var set=other.prepareStatement("INSERT OR REPLACE INTO balance VALUES(?,?,?)")) {
            set.setString(1,FUND);
            set.setString(2,item);
            set.setInt(3,n);
            set.executeUpdate();
        }
    }
    private void watch(Services services,OrderEngine engine) throws Exception {
        db.transaction(()->{services.watch(db,engine,"system");return null;});
    }
    /** The change is seen, lasts long enough and is seen again. */
    private void settle(Services services,OrderEngine engine) throws Exception {
        watch(services,engine);
        time.now+=SETTLE;
        watch(services,engine);
    }
    private void settle() throws Exception { settle(SERVICES,ENGINE); }
    private List<String> heard(String player) throws Exception { return heard(player,SERVICES,ENGINE); }
    private List<String> heard(String player,Services services,OrderEngine engine) throws Exception {
        boolean announced=db.hasServiceNews(player);
        var news=db.transaction(()->services.takeNews(db,engine,player));
        assertEquals(!news.isEmpty(),announced,"the cheap check agrees with the news");
        assertFalse(db.hasServiceNews(player),"nothing is told twice");
        return news.stream().map(n->n.service()+(n.works() ? " works" : " lacks "+n.lacking())
            +(n.why().isEmpty() ? "" : " because "+n.why())).toList();
    }
    private void works() throws Exception { stock("WHEAT",56);watch(SERVICES,ENGINE); }

    @Test void aPauseAndTheReturnAreToldOnceToThoseConcerned() throws Exception {
        works();
        stock("WHEAT",55);
        settle();
        assertEquals(List.of(STOPPED),heard("worker"));
        assertEquals(List.of(),heard("worker"));
        assertEquals(List.of(),heard("stranger"));
        time.now+=DAY;
        watch(SERVICES,ENGINE);
        assertEquals(List.of(),heard("worker"),"a pause that goes on is not news");
        stock("WHEAT",56);
        settle();
        assertEquals(List.of(GOES_ON),heard("worker"));
        assertEquals(List.of(),heard("worker"));
    }

    @Test void aShortDipIsNobodysBusiness() throws Exception {
        works();
        stock("WHEAT",0);
        watch(SERVICES,ENGINE);
        time.now+=SETTLE-1;
        watch(SERVICES,ENGINE);
        assertEquals(List.of(),heard("worker"));
        stock("WHEAT",56);
        settle();
        assertEquals(List.of(),heard("worker"));
        // The time of an earlier dip does not count towards the next one.
        stock("WHEAT",0);
        watch(SERVICES,ENGINE);
        assertEquals(List.of(),heard("worker"));
    }

    @Test void theFirstLookOnlyRemembers() throws Exception {
        settle();
        time.now+=DAY;
        watch(SERVICES,ENGINE);
        assertEquals(List.of(),heard("worker"),"an update must not flood the chat with old shortages");
    }

    @Test void aServiceKnownBeforeTheUpdateIsNotAFirstStart() throws Exception {
        stock("WHEAT",56);
        db.transaction(()->{
            db.resolve(db.prepare("buyer","EMERALD",1),true);
            return SERVICES.orderGood(db,ENGINE,POOL,"buyer",BREAD);
        });
        watch(SERVICES,ENGINE);
        stock("WHEAT",56);
        settle();
        assertEquals(List.of(),heard("buyer"),"nobody was told that it had stopped");
        assertEquals(List.of(),heard("worker"));
    }

    @Test void theVeryFirstStartIsToldToEverybodyConcerned() throws Exception {
        watch(SERVICES,ENGINE);
        stock("WHEAT",56);
        settle();
        assertEquals(List.of(GOES_ON),heard("worker"));
        assertEquals(List.of(),heard("stranger"));
        stock("WHEAT",0);
        settle();
        worked("newcomer");
        stock("WHEAT",56);
        settle();
        assertEquals(List.of(),heard("newcomer"),"a return is not a start");
    }

    @Test void onlyThoseWhoHeardOfThePauseHearOfTheReturn() throws Exception {
        works();
        stock("WHEAT",0);
        settle();
        worked("newcomer");
        stock("WHEAT",56);
        settle();
        assertEquals(List.of(),heard("worker"),"it stopped and went on while the player was away");
        assertEquals(List.of(),heard("newcomer"));
        stock("WHEAT",0);
        settle();
        assertEquals(List.of(STOPPED),heard("worker"));
        assertEquals(List.of(STOPPED),heard("newcomer"));
        stock("WHEAT",56);
        settle();
        stock("WHEAT",0);
        settle();
        assertEquals(List.of(),heard("worker"),"for this player it never went on");
    }

    @Test void nothingFalseIsToldWhileAChangeSettles() throws Exception {
        works();
        stock("WHEAT",0);
        settle();
        stock("WHEAT",56);
        watch(SERVICES,ENGINE);
        assertEquals(List.of(),heard("worker"),"bread is on sale again at this very moment");
        stock("WHEAT",0);
        watch(SERVICES,ENGINE);
        assertEquals(List.of(STOPPED),heard("worker"));
    }

    @Test void aSettlementAtRestStillTellsWhatHappened() throws Exception {
        var engine=engine(VillageLife.NONE,new OrderEngine.Pace(SETTLE,DAY));
        works();
        stock("WHEAT",0);
        db.transaction(()->{engine.tick(db);SERVICES.watch(db,engine,"system");return null;});
        time.now+=SETTLE;
        db.transaction(()->{engine.tick(db);SERVICES.watch(db,engine,"system");return null;});
        assertTrue(engine.rests(POOL));
        assertEquals(List.of(STOPPED),heard("worker"));
        assertEquals(Set.of(),db.unsettledServices(),"once it is told, the settlement may rest in peace");
    }

    /** The list of all orders looks at every resting settlement and puts off its next check. */
    @Test void theListOfAllOrdersDoesNotHideAChange() throws Exception {
        var engine=engine(life(CALM,FEAST_DAY),new OrderEngine.Pace(SETTLE,DAY));
        db.transaction(()->{engine.tick(db);return null;});
        time.now+=SETTLE;
        db.transaction(()->{engine.tick(db);return null;});
        assertTrue(engine.rests(POOL));
        // Enough on an ordinary day even if the settlement pays for an order with wheat, but not for the feast.
        stock("WHEAT",80);
        watch(SERVICES,ENGINE);
        time.now+=DAY-SETTLE;
        db.transaction(()->{SERVICES.catchUp(db,engine,"system");return null;});
        time.now+=SETTLE;
        db.transaction(()->{engine.tick(db);SERVICES.watch(db,engine,"system");return null;});
        assertTrue(engine.rests(POOL));
        assertEquals(List.of(STOPPED+" because Село пече на свято"),heard("worker",SERVICES,engine));
    }

    @Test void aMoodThatPassedWhileTheSettlementRestedIsNotTold() throws Exception {
        var engine=engine(life(FEAST_DAY,CALM));
        works();
        settle(SERVICES,engine);
        assertTrue(db.hasServiceNews("worker"));
        time.now+=DAY;
        assertEquals(List.of(),db.transaction(()->SERVICES.takeNews(db,engine,"worker")),"bread is on sale at this moment");
        assertFalse(db.hasServiceNews("worker"));
        settle(SERVICES,engine);
        assertEquals(List.of(),heard("worker",SERVICES,engine));
    }

    @Test void theReasonFollowsTheMood() throws Exception {
        var engine=engine(life(FEAST_DAY,new VillageLife.Mood("Мороз","Піч горить день і ніч",Map.of("WHEAT",180))));
        works();
        settle(SERVICES,engine);
        time.now+=DAY;
        watch(SERVICES,engine);
        assertEquals(List.of(STOPPED+" because Піч горить день і ніч"),heard("worker",SERVICES,engine),"the feast is over");
        stock("WHEAT",40);
        watch(SERVICES,engine);
        assertEquals("",db.serviceStates(POOL).get("bread").why(),"it would be short without the frost too");
    }

    @Test void theSharedFundHasNoServices() throws Exception {
        db.transaction(()->{db.registerSettlement("system");return null;});
        watch(SERVICES,ENGINE);
        assertEquals(Map.of(),db.serviceStates("system"));
        assertEquals(1,db.serviceStates(POOL).size());
    }

    private static final VillageLife.Mood CALM=new VillageLife.Mood("Будні","",Map.of());
    private static final VillageLife.Mood FEAST_DAY=new VillageLife.Mood("Свято","Село пече на свято",Map.of("WHEAT",200));
    private VillageLife life(VillageLife.Mood today,VillageLife.Mood tomorrow) {
        var days=new VillageLife.Mood[2];
        int first=(int)(time.now/DAY%2);
        days[first]=today;
        days[1-first]=tomorrow;
        return new VillageLife(DAY,List.of(days),0,List.of(),null,0,0,100,100);
    }

    @Test void onlyRecentWorkCounts() throws Exception {
        works();
        // This pause ends before the player hears of it, and the next one comes when the work is long forgotten.
        stock("WHEAT",0);
        settle();
        stock("WHEAT",56);
        settle();
        time.now+=7*DAY;
        stock("WHEAT",0);
        settle();
        assertEquals(List.of(),heard("worker"));
    }

    @Test void theBuyerOfTheServiceIsConcerned() throws Exception {
        works();
        db.transaction(()->{
            db.resolve(db.prepare("buyer","EMERALD",1),true);
            return SERVICES.orderGood(db,ENGINE,POOL,"buyer",BREAD);
        });
        settle();
        assertEquals(List.of(STOPPED),heard("buyer"),"sold out by the order itself, so there is nothing to explain");
    }

    @Test void theCauseIsNamedOnlyWhenItExplainsTheShortage() throws Exception {
        works();
        db.transaction(()->{db.consume(POOL,Map.of("WHEAT",1));return null;});
        settle();
        assertEquals(List.of(STOPPED+" because Громада витратила запас на щоденні потреби"),heard("worker"));
        // The day passes, but what happened then is still the reason of this very pause.
        time.now+=2*DAY;
        watch(SERVICES,ENGINE);
        assertEquals("Громада витратила запас на щоденні потреби",db.serviceStates(POOL).get("bread").why());
        assertEquals("",SERVICES.conditions(db,ENGINE,POOL).get("bread").why(),"nothing was used up lately");
        stock("WHEAT",40);
        db.transaction(()->{db.consume(POOL,Map.of("WHEAT",1));return null;});
        assertEquals("",SERVICES.conditions(db,ENGINE,POOL).get("bread").why(),"it would be short without the daily needs too");
    }

    @Test void theMoodOfTheSettlementIsACause() throws Exception {
        works();
        settle(SERVICES,FEAST);
        assertEquals(List.of(STOPPED+" because Село пече на свято"),heard("worker",SERVICES,FEAST));
        stock("WHEAT",55);
        assertEquals("",SERVICES.conditions(db,FEAST,POOL).get("bread").why(),"short even without the feast");
    }

    @Test void theScreenWarnsBeforeTheStop() throws Exception {
        stock("WHEAT",80);
        assertEquals(new Services.Condition(Services.State.WORKING,"","",false),SERVICES.conditions(db,ENGINE,POOL).get("bread"));
        stock("WHEAT",79);
        assertEquals(new Services.Condition(Services.State.LAST,"","",false),SERVICES.conditions(db,ENGINE,POOL).get("bread"));
        stock("WHEAT",55);
        assertEquals(new Services.Condition(Services.State.PAUSED,"WHEAT","",false),SERVICES.conditions(db,ENGINE,POOL).get("bread"));
    }

    @Test void theRefusalSpeaksInTheSameWords() throws Exception {
        for (var good:List.of(BREAD,PICKAXE)) {
            var error=assertThrows(IllegalArgumentException.class,()->SERVICES.checkGood(db,ENGINE,POOL,"worker",good));
            assertEquals((good==BREAD ? "Пекар погасив піч: зерна немає" : "Громаді бракує запасів для цього")
                +". Допоможе пожертва.",error.getMessage());
        }
    }

    /** The advice must not send players to look for an order that does not exist. */
    @Test void anOrderIsAdvisedOnlyWhenTheBoardAsksForTheItem() throws Exception {
        works();
        var spec=new Spec("Пшениця",Spec.Kind.SUPPLY,"WHEAT","","",8,"OAK_LOG",1,1);
        db.transaction(()->{db.seed("v-other","OAK_LOG",16);return db.publish("v-other",spec);});
        settleAt(0);
        assertFalse(SERVICES.conditions(db,ENGINE,POOL).get("bread").wanted(),"another settlement asks for it");
        assertFalse(db.transaction(()->SERVICES.takeNews(db,ENGINE,"worker")).getFirst().wanted());
        settleAt(56);
        heard("worker");
        settleAt(0);
        db.transaction(()->{db.seed(POOL,"OAK_LOG",16);return db.publish(POOL,spec);});
        assertTrue(SERVICES.conditions(db,ENGINE,POOL).get("bread").wanted());
        var error=assertThrows(IllegalArgumentException.class,()->SERVICES.checkGood(db,ENGINE,POOL,"worker",BREAD));
        assertTrue(error.getMessage().endsWith(" Допоможе пожертва або замовлення на дошці."),error.getMessage());
        assertTrue(db.transaction(()->SERVICES.takeNews(db,ENGINE,"worker")).getFirst().wanted());
        time.now+=3600;
        assertFalse(SERVICES.conditions(db,ENGINE,POOL).get("bread").wanted(),"the order has expired");
    }
    private void settleAt(int wheat) throws Exception { stock("WHEAT",wheat);settle(); }

    @Test void aBookThatRanOutStopsAndANewSampleBringsItBack() throws Exception {
        var services=services(List.of(),DESK);
        db.transaction(()->{
            db.resolve(db.prepare("finder",MENDING.key(),1),true);
            return services.giveSample(db,POOL,"finder","Nick",MENDING,1);
        });
        watch(services,ENGINE);
        db.transaction(()->services.orderCopy(db,POOL,"reader",MENDING,1));
        assertTrue(db.serviceKnown(POOL,MENDING.key()));
        settle(services,ENGINE);
        String stopped=MENDING.key()+" lacks "+MENDING.key();
        assertEquals(List.of(stopped),heard("reader",services,ENGINE));
        assertEquals(List.of(stopped),heard("finder",services,ENGINE));
        assertEquals(List.of(),heard("worker",services,ENGINE),"orders of the board have nothing to do with books");
        db.transaction(()->{
            db.resolve(db.prepare("helper",MENDING.key(),1),true);
            return services.giveSample(db,POOL,"helper","Nick2",MENDING,1);
        });
        settle(services,ENGINE);
        assertEquals(List.of(MENDING.key()+" works"),heard("reader",services,ENGINE));
        assertEquals(List.of(),heard("helper",services,ENGINE));
    }

    @Test void everythingSurvivesARestart() throws Exception {
        works();
        stock("WHEAT",0);
        watch(SERVICES,ENGINE);
        reopen();
        time.now+=SETTLE;
        watch(SERVICES,ENGINE);
        reopen();
        assertEquals(List.of(STOPPED),heard("worker"));
        reopen();
        watch(SERVICES,ENGINE);
        assertEquals(List.of(),heard("worker"));
    }
    private void reopen() throws Exception {
        db.close();
        db=new OrderStore(dir.resolve("orders.db"),time);
    }

    @Test void aServiceThatIsGoneTakesItsNewsAlong() throws Exception {
        works();
        stock("WHEAT",0);
        settle();
        assertTrue(db.hasServiceNews("worker"));
        watch(services(List.of(),null),ENGINE);
        assertEquals(List.of(),heard("worker"));
        assertEquals(Map.of(),db.serviceStates(POOL));
    }

    @Test void aSettlementThatMovedStartsAnew() throws Exception {
        works();
        stock("WHEAT",0);
        settle();
        db.transaction(()->{db.adoptPool(POOL,"v-new");return null;});
        assertEquals(List.of(),db.settlements().stream().filter(POOL::equals).toList());
        assertEquals(Map.of(),db.serviceStates(POOL));
        assertEquals(List.of(),heard("worker"));
        db.transaction(()->{db.registerSettlement(POOL);return null;});
        settle();
        assertEquals(List.of(),heard("worker"),"nothing is left of the old place");
    }

    @Test void aWrongClockDoesNotSilenceTheServiceForLong() throws Exception {
        works();
        stock("WHEAT",0);
        time.now+=365*DAY;
        watch(SERVICES,ENGINE);
        time.now-=365*DAY;
        settle();
        assertEquals(List.of(STOPPED),heard("worker"));
    }

    @Test void withoutTheNewsNothingIsWritten() throws Exception {
        var quiet=new Services(50,null,List.of(BREAD));
        stock("WHEAT",56);
        watch(quiet,ENGINE);
        assertEquals(Map.of(),db.serviceStates(POOL));
    }

    /** The words shipped with the plugin: every material has its own, and no hidden number slips out. */
    @Test void theShippedWordsNameEveryMaterialAndNoNumbers() throws Exception {
        String config=Files.readString(Path.of("src/main/resources/config.yml")).replace("\r\n","\n");
        String goods=config.substring(config.indexOf("\n    goods:"),config.indexOf("\n  delivery:"));
        var text=Pattern.compile("\"([^\"]*)\"");
        int services=0;
        for (String good:goods.split("\n        title: ")) {
            var stock=Pattern.compile("stock: \\{(.*)}").matcher(good);
            if (!stock.find()) continue;
            services++;
            String lacking=good.substring(good.indexOf("lacking: "));
            for (String part:stock.group(1).split(", ")) assertTrue(lacking.contains(part.split(":")[0]+": \""),good);
            assertTrue(good.contains("working: \""),good);
            var words=text.matcher(good);
            while (words.find()) {
                assertTrue(words.group(1).length()<=64 && !words.group(1).endsWith("."),words.group(1));
                assertFalse(words.group(1).matches(".*[0-9%].*"),words.group(1));
            }
        }
        assertEquals(6,services);
    }
}
