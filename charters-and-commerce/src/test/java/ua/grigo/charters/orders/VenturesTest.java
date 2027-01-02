package ua.grigo.charters.orders;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** Expeditions, the trader's errands, what ranks bring and what stops a player from gaming any of it. */
class VenturesTest {
    private static final String POOL="v-near", FAR="v-far", A="player-a", B="player-b", TRADER="trader-1";
    private static final long HOUR=3600, DAY=24*HOUR;
    private static final List<OrderStore.Rank> RANKS=List.of(new OrderStore.Rank("R1",1,0),new OrderStore.Rank("R2",100,0),
        new OrderStore.Rank("R3",200,0),new OrderStore.Rank("R4",400,0));
    @TempDir Path dir;
    private OrderStore db;
    private Instant now=Instant.parse("2027-01-02T00:00:00Z");

    @BeforeEach void setup() throws Exception {
        reopen();
        db.transaction(()->{
            for (String pool:List.of(POOL,FAR)) {db.registerSettlement(pool);db.registerVillageTrade(pool,VillageTrade.PLAINS);}
            return null;
        });
    }
    @AfterEach void close() throws Exception { db.close(); }
    private OrderStore.Rules rules=new OrderStore.Rules(0,0,RANKS,"EMERALD");
    private void reopen() throws Exception {
        if (db!=null) db.close();
        db=new OrderStore(dir.resolve("orders.db"),Clock.fixed(now,ZoneOffset.UTC));
        db.rules(rules);
        db.trust(72*HOUR,24*HOUR);
    }
    private void later(long seconds) throws Exception { now=now.plusSeconds(seconds);reopen(); }
    private void deposit(String actor,String item,int n) throws Exception {
        var transfer=db.transaction(()->db.prepare(actor,item,n));
        db.transaction(()->{db.resolve(transfer,true);return null;});
    }
    private int give(long id,String actor,int n) throws Exception {
        var spec=db.order(id).spec();
        deposit(actor,spec.itemKey(),n);
        return db.transaction(()->db.contribute(id,actor,Spec.Kind.SUPPLY,n));
    }
    private long shared(String pool,String item,int goal) throws Exception {
        return db.transaction(()->{
            db.seed(pool,"EMERALD",1);
            return db.publish(pool,new Spec("Спільне",Spec.Kind.SUPPLY,item,"","",goal,"EMERALD",1,48));
        });
    }
    private long plenty(String pool,String item) throws Exception {
        return db.transaction(()->{
            db.seed(pool,"IRON",500);
            return db.publish(pool,new Spec("Багато",Spec.Kind.SUPPLY,item,"","",500,"IRON",500,48));
        });
    }
    /** As much reputation as asked for, from different goods so that no daily limit interferes. */
    private void trusted(String pool,String actor,int points) throws Exception { give(shared(pool,"FILLER_"+points,points),actor,points); }
    private long of(String actor,String item) throws Exception { return db.quantity(actor,item); }

    private static Ventures.Card card(String id,String target,int goal,int amount,boolean book,boolean dragon) {
        return new Ventures.Card(id,id,target,goal,"EMERALD",amount,72,32,book,dragon,"");
    }
    private final Ventures ventures=new Ventures(Map.of("SLIME_BALL",Ventures.Tier.JOURNEY,"QUARTZ",Ventures.Tier.EXPEDITION,
            "ECHO_SHARD",Ventures.Tier.LEGEND,"CHORUS_FRUIT",Ventures.Tier.LEGEND),
        new Ventures.Expeditions(48*HOUR,Map.of(Ventures.Tier.JOURNEY,1,Ventures.Tier.EXPEDITION,2,Ventures.Tier.LEGEND,4),List.of(
            card("slime","SLIME_BALL",16,8,false,false),card("quartz","QUARTZ",16,10,true,false),
            card("echo","ECHO_SHARD",2,6,false,false),card("chorus","CHORUS_FRUIT",8,6,false,true))),
        new Ventures.Courier(24*HOUR,160,List.of(card("errand-a","COAL",16,6,false,false),card("errand-b","PAPER",16,6,false,false))),
        Map.of(VillageTrade.PLAINS,List.of(new Book("minecraft:mending",1))));
    private final OrderEngine engine=new OrderEngine(new OrderRotation("shared",0,List.of()));

    private List<Ventures.Offer> expeditions(String pool,String actor) throws Exception {
        return db.read(()->ventures.expeditions(db,pool,actor,false));
    }
    private long setOut(String pool,String actor,Ventures.Tier tier) throws Exception {
        var offer=expeditions(pool,actor).stream().filter(o->o.tier()==tier).findFirst().orElseThrow();
        return db.transaction(()->ventures.accept(db,pool,actor,false,offer));
    }
    private Ventures.Errand errand(String pool,String actor,String trader) throws Exception {
        return db.read(()->ventures.errand(db,engine,pool,actor,trader));
    }
    private Long carry(String pool,String actor,String trader) throws Exception {
        var offer=errand(pool,actor,trader).offer();
        assertNotNull(offer);
        return db.transaction(()->ventures.acceptErrand(db,engine,pool,actor,trader,offer));
    }

    @Test void expeditionsOpenWithRankAndNeverTouchTheFund() throws Exception {
        assertEquals(List.of(),expeditions(POOL,A),"a stranger is not sent anywhere");
        trusted(POOL,A,1);
        assertEquals(List.of(Ventures.Tier.JOURNEY),expeditions(POOL,A).stream().map(Ventures.Offer::tier).toList());
        trusted(POOL,A,100);
        assertEquals(List.of(Ventures.Tier.JOURNEY,Ventures.Tier.EXPEDITION),expeditions(POOL,A).stream().map(Ventures.Offer::tier).toList());
        assertEquals(Map.entry(Ventures.Tier.LEGEND,4),ventures.nextTier(2));
        long before=db.quantity(OrderStore.fund(POOL),"EMERALD"), points=db.standing(POOL,A).items();
        long id=setOut(POOL,A,Ventures.Tier.EXPEDITION);
        assertEquals(RequestKind.EXPEDITION,db.kind(id));
        assertEquals(before,db.quantity(OrderStore.fund(POOL),"EMERALD"),"the reward is not taken from the fund");
        assertFalse(db.board(0,POOL).stream().anyMatch(o->o.id()==id),"nobody else sees it");
        give(id,A,16);
        assertEquals("COMPLETED",db.order(id).state());
        assertEquals(10,of(A,"EMERALD")-2,"two emeralds came from the shared cards");
        assertEquals(1,of(A,new Book("minecraft:mending",1,true).key()),"the book of the local school");
        assertEquals(points+16+32,db.standing(POOL,A).items(),"one point for every item and the bonus for finishing");
        assertEquals(0,db.quantity(OrderStore.fund(POOL),"QUARTZ"),"nothing fills the storehouse");
    }
    @Test void oneExpeditionAtATimeInTheWholeWorld() throws Exception {
        trusted(POOL,A,1);trusted(FAR,A,2);
        var stale=expeditions(FAR,A).getFirst();
        long id=setOut(POOL,A,Ventures.Tier.JOURNEY);
        assertEquals(List.of(),expeditions(FAR,A));
        assertNull(db.transaction(()->ventures.accept(db,FAR,A,false,stale)),"an open screen does not get around it");
        give(id,A,16);
        assertEquals(List.of(),expeditions(FAR,A),"the pause counts from setting out");
        later(48*HOUR);
        assertEquals(1,expeditions(FAR,A).size());
    }
    @Test void onlyTheFallenDragonOpensTheEnd() throws Exception {
        trusted(POOL,A,400);
        var closed=new HashSet<String>(); var open=new HashSet<String>();
        for (int day=0;day<4;day++) {
            for (var offer:expeditions(POOL,A)) closed.add(offer.terms().card());
            for (var offer:db.read(()->ventures.expeditions(db,POOL,A,true))) open.add(offer.terms().card());
            later(DAY);
        }
        assertEquals(Set.of("slime","quartz","echo"),closed);
        assertEquals(Set.of("slime","quartz","echo","chorus"),open);
    }
    @Test void expeditionsAndErrandsLeaveTheDailyLimitAlone() throws Exception {
        trusted(POOL,A,1);
        rules=new OrderStore.Rules(16,0,RANKS,"EMERALD");reopen();
        long id=setOut(POOL,A,Ventures.Tier.JOURNEY);
        int left=db.allowance(POOL,A);
        assertEquals(16,give(id,A,16));
        assertEquals(left,db.allowance(POOL,A));
        assertThrows(IllegalArgumentException.class,()->give(shared(POOL,"COAL",64),A,left+1));
    }
    @Test void aMissedDeadlineCostsTrustEvenWithNothingBrought() throws Exception {
        trusted(POOL,A,1);trusted(FAR,A,2);
        db.transaction(()->db.takeNotices(A));
        long id=setOut(POOL,A,Ventures.Tier.JOURNEY);
        later(72*HOUR+1);
        db.transaction(()->{db.expire();return null;});
        assertEquals("EXPIRED",db.order(id).state());
        var notice=db.transaction(()->db.takeNotices(A)).getFirst();
        assertEquals(id,notice.order().id());
        assertEquals(72*HOUR,notice.pause());
        assertEquals(List.of(),expeditions(POOL,A));
        assertEquals(1,expeditions(FAR,A).size(),"another settlement knows nothing of it");
        assertTrue(errand(POOL,A,TRADER).refusal().startsWith("Село ще пам’ятає"));
        later(72*HOUR);
        assertEquals(1,expeditions(POOL,A).size());
    }
    @Test void aReturnedRequestPausesForLess() throws Exception {
        trusted(POOL,A,1);
        long id=setOut(POOL,A,Ventures.Tier.JOURNEY);
        give(id,A,4);
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->{db.decline(id,B);return null;}),"only its owner");
        long paid=of(A,"EMERALD");
        db.transaction(()->{db.decline(id,A);return null;});
        assertEquals("CANCELLED",db.order(id).state());
        assertEquals(paid,of(A,"EMERALD"),"what was brought stays paid for");
        assertEquals(24*HOUR,db.trustPause(POOL,A));
        assertEquals(0,db.quantity(OrderStore.fund(POOL),"EMERALD"),"a minted reward does not become a present to the fund");
        db.transaction(()->{db.registerSettlement("v-new");return null;});
    }
    @Test void oneTraderGivesOneErrandAndTheVillageKeepsTheGoods() throws Exception {
        long id=carry(POOL,A,TRADER);
        var order=db.order(id);
        assertTrue(order.urgent());
        assertEquals(RequestKind.COURIER,db.kind(id));
        assertTrue(errand(FAR,B,TRADER).refusal().startsWith("Цей торговець уже"));
        assertTrue(errand(POOL,B,"trader-2").refusal().startsWith("Термінове замовлення"));
        assertTrue(errand(FAR,A,"trader-2").refusal().startsWith("Спершу заверши"));
        give(id,A,16);
        assertEquals(6,of(A,"EMERALD"));
        assertEquals(16,db.quantity(OrderStore.fund(POOL),order.spec().itemKey()),"the nearest village gets what was asked for");
        assertTrue(errand(FAR,A,"trader-2").refusal().startsWith("Торговці вже довірили"));
        assertNotNull(errand(FAR,B,"trader-2").offer(),"another player is free to take one");
        later(DAY);
        assertNotNull(errand(FAR,A,"trader-2").offer());
    }
    @Test void aTraderAsksForNothingTheVillageMakesOrCannotStore() throws Exception {
        var full=new OrderEngine(new OrderRotation("shared",0,List.of()),OrderEngine.Tuning.NONE,Project.NONE,
            new OrderStore.StorageCap(0,Map.of("COAL",8,"PAPER",8)));
        assertEquals("Комори цього села повні, термінового замовлення немає.",
            db.read(()->ventures.errand(db,full,POOL,A,TRADER)).refusal());
        var half=new OrderEngine(new OrderRotation("shared",0,List.of()),OrderEngine.Tuning.NONE,Project.NONE,
            new OrderStore.StorageCap(0,Map.of("COAL",8)));
        for (int i=0;i<8;i++) {
            String trader="t"+i;
            assertEquals("PAPER",db.read(()->ventures.errand(db,half,POOL,A,trader)).offer().spec().target());
        }
        assertTrue(engine.localGoods(db,POOL).contains(VillageTrade.PLAINS.catalog().getFirst().spec().itemKey()));
        assertNotNull(errand(null,A,TRADER).refusal());
    }

    @Test void oneMaterialBringsOnlySoMuchReputationADay() throws Exception {
        rules=new OrderStore.Rules(0,0,RANKS,"EMERALD",64,List.of());reopen();
        give(plenty(POOL,"WHEAT"),A,200);
        assertEquals(64,db.standing(POOL,A).items());
        give(plenty(POOL,"WHEAT"),A,50);
        assertEquals(64,db.standing(POOL,A).items(),"another card for the same goods is the same goods");
        give(plenty(POOL,"COAL"),A,40);
        assertEquals(104,db.standing(POOL,A).items());
        give(plenty(FAR,"WHEAT"),A,10);
        assertEquals(10,db.standing(FAR,A).items(),"every settlement counts on its own");
        later(DAY);
        give(plenty(POOL,"WHEAT"),A,30);
        assertEquals(134,db.standing(POOL,A).items());
    }
    @Test void aDeliveryCountsDoubleAndSoDoesItsLimit() throws Exception {
        rules=new OrderStore.Rules(0,0,RANKS,"EMERALD",64,List.of());reopen();
        long id=db.transaction(()->{
            db.seed(POOL,"WHEAT",100);db.seed(POOL,"IRON",100);
            return db.publish(POOL,new Spec("Рейс",Spec.Kind.DELIVER,"WHEAT","","",100,"IRON",100,48));
        });
        for (int n:new int[]{30,70}) {
            db.transaction(()->{db.pickup(id,A,n);return null;});
            db.transaction(()->db.contribute(id,A,Spec.Kind.DELIVER,n));
            assertEquals(Math.min(128,n==30?60:200),db.standing(POOL,A).items());
        }
    }
    @Test void theNewReputationRuleTakesNothingAway() throws Exception {
        give(plenty(POOL,"WHEAT"),A,300);
        // The same file as an older version would have left it: the rule arrives the next day.
        later(DAY);
        try (var sql=java.sql.DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("orders.db"));var s=sql.createStatement()) {
            s.executeUpdate("DELETE FROM rule_starts");
        }
        rules=new OrderStore.Rules(0,0,RANKS,"EMERALD",64,List.of());reopen();
        assertEquals(300,db.standing(POOL,A).items());
        give(plenty(POOL,"WHEAT"),A,300);
        assertEquals(364,db.standing(POOL,A).items());
    }
    @Test void personalRequestsAreNotHeldBackByTheLimitForOneMaterial() throws Exception {
        rules=new OrderStore.Rules(0,0,RANKS,"EMERALD",16,List.of());reopen();
        long id=db.transaction(()->db.publishPersonal(POOL,A,true,new Spec("Прохання",Spec.Kind.SUPPLY,"COAL","","",40,"DIAMOND",1,24)));
        give(id,A,40);
        assertEquals(80,db.standing(POOL,A).items());
    }

    @Test void theLocalExchangeLosesSomethingBothWays() throws Exception {
        var catalogs=new ArrayList<List<OrderRotation.Candidate>>();
        for (var trade:VillageTrade.values()) catalogs.add(trade.catalog());
        int goods=0;
        for (var row:rows("biome-trades")) {
            goods++;
            catalogs.add(BiomeCatalog.candidatesFor(VillageTrade.PLAINS,0,new BiomeCatalog.Entry(row.get("label"),row.get("item"),
                Integer.parseInt(row.get("quantity")),row.get("payment"),Integer.parseInt(row.get("price")),"",true,0)));
        }
        assertEquals(40,goods);
        for (var catalog:catalogs) {
            var buy=catalog.getFirst().spec(); var sell=catalog.getLast().spec();
            assertEquals(buy.itemKey(),sell.reward());
            assertEquals(buy.reward(),sell.itemKey());
            // One whole turn: the goods for the payment, and the payment for the goods again.
            double back=(double)buy.amount()/buy.goal()*sell.amount()/sell.goal();
            assertTrue(back<=0.75,buy.title()+" returns "+back);
        }
    }

    @Test void ranksMakeServicesCheaperButNeverFree() throws Exception {
        rules=new OrderStore.Rules(0,0,RANKS,"EMERALD",0,List.of(0,10,20));reopen();
        assertEquals(0,db.discount(POOL,A));
        trusted(POOL,A,1);assertEquals(0,db.discount(POOL,A));
        trusted(POOL,A,100);assertEquals(10,db.discount(POOL,A));
        trusted(POOL,A,300);
        assertEquals(20,db.discount(POOL,A),"the last entry serves all later ranks");
        assertEquals(20,Services.off(db,POOL,A,HaulConfig.NONE));
        assertEquals(1,Services.discounted(1,50));
        assertEquals(1,Services.discounted(2,80));
        assertEquals(Map.of("EMERALD",8,"PAPER",3),Services.discounted(Map.of("EMERALD",10,"PAPER",3),20));
        assertEquals(new Services.Contract(19,""),new Services.Contract(24,"").cheaper(20));
        assertEquals(new Services.Watch(6,4,DAY),new Services.Watch(8,4,DAY).cheaper(20));
    }
    @Test void theTrustedShopSellsForARankAndThenRests() throws Exception {
        rules=new OrderStore.Rules(0,0,RANKS,"EMERALD",0,List.of(0,50));reopen();
        var services=Services.NONE;
        var ware=new TrustShop.Ware(new Services.Good("trust-totem","Тотем",Map.of(),20,"TOTEM_OF_UNDYING",1,HOUR),2,48*HOUR);
        var shop=new TrustShop(List.of(ware),new TrustShop.Manuscripts(3,16,3,HOUR,48*HOUR,ventures.books()));
        deposit(A,"EMERALD",64);
        trusted(POOL,A,1);
        var refused=assertThrows(IllegalArgumentException.class,()->db.transaction(()->TrustShop.order(db,engine,services,POOL,A,ware,HaulConfig.NONE)));
        assertTrue(refused.getMessage().contains("«R2»"),refused.getMessage());
        trusted(POOL,A,100);
        long before=of(A,"EMERALD");
        db.transaction(()->TrustShop.order(db,engine,services,POOL,A,ware,HaulConfig.NONE));
        assertEquals(before-10,of(A,"EMERALD"),"half price at this rank");
        later(HOUR);
        db.transaction(()->{db.finishServices();return db.claimFinishedWork(A);});
        assertEquals(1,of(A,"TOTEM_OF_UNDYING"));
        assertThrows(IllegalArgumentException.class,()->db.transaction(()->TrustShop.order(db,engine,services,POOL,A,ware,HaulConfig.NONE)));
        later(47*HOUR);
        db.transaction(()->TrustShop.order(db,engine,services,POOL,A,ware,HaulConfig.NONE));
        var offered=shop.offered(VillageTrade.PLAINS,book->4);
        assertEquals(2,offered.size());
        assertEquals(16+3*4,offered.getLast().good().emeralds());
        assertEquals(1,shop.offered(VillageTrade.DESERT,book->4).size(),"only the books of its own school");
    }

    @Test void theLargeOrderAppearsOnceTheFundMayPayForIt() throws Exception {
        var wood=new OrderRotation.Candidate("wood",new Spec("Деревина",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",16,48),192);
        var board=new OrderEngine(new OrderRotation("shared",0,List.of(wood)));
        trusted(POOL,A,250);
        db.transaction(()->{db.seed(POOL,"COBBLESTONE",220);db.seed(POOL,"OAK_LOG",100);return null;});
        var trust=new OrderRotation.Personal.Trust(0,0,List.of(40,50,70),Ventures.NONE);
        var before=new OrderRotation.Personal(DAY,List.of(32,64,128),List.of(0),99,DAY,"DIAMOND",List.of(0),40,List.of());
        var after=new OrderRotation.Personal(DAY,List.of(32,64,128),List.of(0),99,DAY,"DIAMOND",List.of(0),40,List.of(),trust);
        assertTrue(db.read(()->board.personalOffers(db,POOL,A,before)).getFirst().spec().goal()<128);
        assertEquals(128,db.read(()->board.personalOffers(db,POOL,A,after)).getFirst().spec().goal());
        // With prices known, the fund pays with what it has plenty of when the usual material is short.
        var priced=new OrderEngine(new OrderRotation("shared",0,List.of(wood)),OrderEngine.Tuning.NONE,Project.NONE,OrderStore.StorageCap.UNLIMITED,
            OrderEngine.Pace.ALWAYS,RegionalEconomy.NONE,new BiomeCatalog(Map.of()),SurplusMarket.NONE,MaterialGroups.DEFAULT,
            new ItemValues(Map.of("OAK_LOG",3,"WHEAT",2,"COBBLESTONE",1)),EndgameConfig.NONE);
        db.transaction(()->{db.registerSettlement("v-poor");
            db.seed("v-poor","COBBLESTONE",30);db.seed("v-poor","WHEAT",300);return null;});
        trusted("v-poor",A,251);
        assertEquals(List.of(128,"WHEAT",192),db.read(()->priced.personalOffers(db,"v-poor",A,after)).stream()
            .flatMap(o->java.util.stream.Stream.<Object>of(o.spec().goal(),o.spec().reward(),o.spec().amount())).toList());
        int goal=256; var steps=new ArrayList<Integer>();
        while (goal>=8) {steps.add(goal);goal=OrderEngine.smaller(goal);}
        assertEquals(List.of(256,192,128,96,64,48,32,24,16,12,8),steps);
    }
    @Test void oldPlayersCannotCollectTheEldersRequestsAcrossTheWorld() throws Exception {
        var wood=new OrderRotation.Candidate("wood",new Spec("Деревина",Spec.Kind.SUPPLY,"OAK_LOG","","",16,"COBBLESTONE",16,48),192);
        var board=new OrderEngine(new OrderRotation("shared",0,List.of(wood)));
        trusted(POOL,A,400);trusted(FAR,A,401);
        var rules=new OrderRotation.Personal(DAY,List.of(32),List.of(0),2,7*DAY,"DIAMOND",List.of(0,1),40,
            List.of(new OrderRotation.SpecialItem("Залізо","IRON_INGOT",16,"")),new OrderRotation.Personal.Trust(1,4,List.of(),ventures));
        var offer=db.read(()->board.personalOffers(db,POOL,A,rules)).stream().filter(OrderEngine.Offer::special).findFirst().orElseThrow();
        assertEquals(new Book("minecraft:mending",1,true).key(),offer.terms().bonus());
        long id=db.transaction(()->board.acceptPersonal(db,POOL,A,rules,offer));
        assertTrue(db.isSpecial(id));
        assertFalse(db.read(()->board.personalOffers(db,FAR,A,rules)).stream().anyMatch(OrderEngine.Offer::special));
        give(id,A,offer.spec().goal());
        assertEquals(1,of(A,offer.terms().bonus()));
    }

    // ---- what the plugin ships with

    /** Every one-line map under a key of the shipped config. Bukkit's reader is not on the test class path. */
    private static List<Map<String,String>> rows(String section) throws Exception {
        String text=Files.readString(Path.of("src/main/resources/config.yml")).replace("\r\n","\n");
        int from=text.indexOf("\n  "+section+":\n");
        assertTrue(from>=0,section);
        var end=Pattern.compile("\n  [a-z]").matcher(text);
        String body=text.substring(from+1,end.find(from+4)?end.start():text.length());
        var result=new ArrayList<Map<String,String>>();
        for (String line:body.split("\n")) {
            String trimmed=line.trim();
            if (!trimmed.startsWith("- {")) continue;
            // A comma outside quotes would cut a title short and nobody would be told.
            for (String part:trimmed.substring(3,trimmed.lastIndexOf('}')).replaceAll("\"[^\"]*\"","text").split(", "))
                assertTrue(part.contains(": "),trimmed);
            var row=new HashMap<String,String>();
            var field=Pattern.compile("([a-z]+): (?:\"([^\"]*)\"|([^,}]+))").matcher(trimmed);
            while (field.find()) row.putIfAbsent(field.group(1),field.group(2)!=null?field.group(2):field.group(3).trim());
            result.add(row);
        }
        return result;
    }
    private static Map<String,Integer> values() throws Exception {
        String text=Files.readString(Path.of("src/main/resources/config.yml")).replace("\r\n","\n");
        String body=text.substring(text.indexOf("\n  values:"),text.indexOf("\n  material-groups:"));
        var result=new HashMap<String,Integer>();
        var line=Pattern.compile("\n    ([A-Z_]+): (\\d+)").matcher(body);
        while (line.find()) assertNull(result.put(line.group(1),Integer.valueOf(line.group(2))),line.group(1)+" twice");
        return result;
    }
    @Test void everyShippedCardHasAPriceAReasonAndAFairReward() throws Exception {
        var values=values();
        for (var entry:Map.of("expeditions",160,"courier",180).entrySet()) {
            var ids=new HashSet<String>(); var rows=rows(entry.getKey());
            assertTrue(rows.size()>=32,entry.getKey()+" "+rows.size());
            for (var row:rows) {
                String name=entry.getKey()+"/"+row.get("id");
                assertTrue(ids.add(row.get("id")),name);
                int goal=Integer.parseInt(row.get("goal")), amount=Integer.parseInt(row.get("amount"));
                String reward=row.getOrDefault("reward","EMERALD");
                assertNotNull(values.get(row.get("target")),name+" has no price");
                assertEquals(amount,Ventures.fairReward(new ItemValues(values),row.get("target"),goal,reward,amount,entry.getValue()),name);
                assertTrue(amount*values.get(reward)>=values.get(row.get("target"))*goal,name+" pays less than the goods are worth");
                assertEquals(row.get("reason"),Spec.shortReason(row.get("reason")),name);
                assertFalse(row.get("reason").isBlank(),name);
            }
        }
    }
    @Test void everyShippedRequestOfTheElderHasItsOwnReason() throws Exception {
        var values=values(); var rows=rows("personal");
        assertEquals(40,rows.size());
        assertEquals(40,rows.stream().map(row->row.get("reason")).distinct().count());
        for (var row:rows) {
            assertEquals(row.get("reason"),Spec.shortReason(row.get("reason")));
            assertTrue(values.containsKey(row.get("target")),row.get("target"));
            assertTrue(Integer.parseInt(row.get("goal"))*OrderRotation.Personal.MOST_SCALE<=256,row.get("title"));
        }
    }
    /** Buying something from a village and handing it straight to a trader must not print emeralds. */
    @Test void nothingAVillageSellsIsAskedForByTraders() throws Exception {
        String text=Files.readString(Path.of("src/main/resources/config.yml")).replace("\r\n","\n");
        var sold=new HashSet<String>();
        var output=Pattern.compile("output: ([A-Z_]+)").matcher(text.substring(text.indexOf("\n  services:"),text.indexOf("\n  values:")));
        while (output.find()) sold.add(output.group(1));
        assertTrue(sold.contains("BREAD"));
        for (var row:rows("courier")) assertFalse(sold.contains(row.get("target")),row.get("id"));
        var values=values();
        String shop=text.substring(text.indexOf("\n  trust-shop:"));
        for (var row:rows("expeditions")) {
            var ware=Pattern.compile("emeralds: (\\d+), output: "+row.get("target")+", amount: (\\d+)").matcher(shop);
            if (!ware.find()) continue;
            double cheapest=Services.discounted(Integer.parseInt(ware.group(1)),25)*16.0/Integer.parseInt(ware.group(2));
            double paid=Double.parseDouble(row.get("amount"))*values.get(row.getOrDefault("reward","EMERALD"))/Integer.parseInt(row.get("goal"));
            assertTrue(paid<cheapest,row.get("id")+": "+paid+" for what costs "+cheapest);
        }
    }
}
