package ua.grigo.charters.orders;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Sign;
import org.bukkit.block.Bell;
import org.bukkit.block.TileState;
import org.bukkit.block.data.type.HangingSign;
import org.bukkit.block.data.type.WallHangingSign;
import org.bukkit.block.data.type.WallSign;
import org.bukkit.block.sign.Side;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.entity.memory.MemoryKey;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.event.raid.RaidFinishEvent;
import io.papermc.paper.event.player.PlayerTradeEvent;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.BoundingBox;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import java.time.*;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;

public final class OrdersModule implements Listener, CommandExecutor, TabCompleter {
    private final JavaPlugin plugin;

    public OrdersModule(JavaPlugin plugin) {
        this.plugin = plugin;
    }
    private final ExecutorService writer=Executors.newSingleThreadExecutor(r->new Thread(r,"orders-sqlite"));
    private OrderStore store;
    private Map<String,Spec> templates;
    private OrderRotation rotation;
    private OrderEngine engine;
    private RegionalEconomy regionalEconomy;
    private Project project;
    private ProjectSiteHistory projectHistory;
    private OrderRotation.Personal personal;
    private Services services;
    private MerchantOrder.Rules merchants=MerchantOrder.DEFAULT;
    private Ventures ventures=Ventures.NONE;
    private TrustShop trustShop=TrustShop.NONE;
    /** The last trader each player was told about, so that trading does not repeat the hint. */
    private final Map<UUID,UUID> hinted=new HashMap<>();
    private Lighting lighting;
    private ItemValues itemValues;
    private MaterialGroups materialGroups=MaterialGroups.DEFAULT;
    private BiomeCatalog biomeCatalog=BiomeCatalog.DEFAULT;
    private SurplusMarket surplusMarket=SurplusMarket.NONE;
    private HaulConfig haulConfig=HaulConfig.NONE;
    private EndgameConfig endgameConfig=EndgameConfig.NONE;
    private VillageVoices villageVoices=VillageVoices.DEFAULT;
    private volatile Map<String,Long> activeWatch=Map.of();
    private final Map<UUID,OrderStore.Order> tracking=new HashMap<>();
    private final Set<UUID> transfers=new HashSet<>();
    private final Set<UUID> failedSaves=new HashSet<>();
    private final Set<UUID> surveying=new HashSet<>();
    private final Map<UUID,Location> surveyStart=new HashMap<>();
    private final Set<UUID> walked=new HashSet<>();
    private record CachedPool(String pool, long untilMs) {}
    private final Map<Location,CachedPool> bellPools=new HashMap<>();
    private record MerchantBoard(String pool,Location position) {}
    private final Map<UUID,MerchantBoard> merchantBoards=new HashMap<>();
    private volatile List<String> knownPools=List.of("system");
    private final Map<String,String> villageNames=new java.util.concurrent.ConcurrentHashMap<>();
    /** Longer than Paper takes to save a changed chunk; also the pause after a failure. */
    private static final long BUILDING_PAUSE=600_000;
    /** Projects whose building is being put up right now. */
    private final Set<Long> building=new HashSet<>();
    /** Projects whose building went up since the start. */
    private final Set<Long> built=new HashSet<>();
    /** Projects whose building was lost in a crash and no longer fits where it was meant to be. */
    private final Set<Long> lostPlots=new HashSet<>();
    /** When the plugin may look at a project's building again on its own. */
    private final Map<Long,Long> leaveUntil=new HashMap<>();
    /** Projects already reported as having no known bell. */
    private final Set<Long> withoutBell=new HashSet<>();
    private final Map<String,Long> watchGolemRespawnAfter=new ConcurrentHashMap<>();
    private SparkRecorder spark;
    /** Villages whose bell has no room for the golem. */
    private final Set<String> crowdedBells=new HashSet<>();
    private final Map<String,OrderStore.BellPos> villageBells=new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String,String> villageBiomes=new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<String> pendingBellScans=ConcurrentHashMap.newKeySet();
    private final Set<String> resolvedOrCheckedBells=ConcurrentHashMap.newKeySet();
    private final Set<String> pendingBiomeScans=ConcurrentHashMap.newKeySet();
    private final Set<String> checkedBiomes=ConcurrentHashMap.newKeySet();
    private volatile int lastLoggedBlueMapVillages=-1;
    private volatile Map<String,Integer> enchantmentAnvilCosts=Map.of();
    private volatile String lastAdminToken=null;
    /** Cargo of the tracked delivery, refreshed with the guidance line. */
    private final Map<UUID,Integer> carried=new HashMap<>();
    private NamespacedKey receipt, selected, boardKey, boardPoolKey, boardPanelKey, surveyKey, plaqueKey, plaqueKindKey, watchGolemKey;

    public void enable() throws ClassNotFoundException, java.sql.SQLException {
        itemValues=Templates.itemValues(plugin.getConfig());
        materialGroups=Templates.materialGroups(plugin.getConfig());
        biomeCatalog=Templates.biomeCatalog(plugin.getConfig());
        surplusMarket=Templates.surplusMarket(plugin.getConfig());
        haulConfig=Templates.haulConfig(plugin.getConfig());
        endgameConfig=Templates.endgameConfig(plugin.getConfig());
        villageVoices=Templates.villageVoices(plugin.getConfig());
        lighting=Templates.lighting(plugin.getConfig());
        templates=Templates.load(plugin.getConfig());
        rotation=Templates.rotation(plugin.getConfig(),templates);
        project=Templates.project(plugin.getConfig(),rotation,materialGroups);
        regionalEconomy=Templates.regionalEconomy(plugin.getConfig());
        engine=new OrderEngine(rotation,Templates.tuning(plugin.getConfig()),project,Templates.storage(plugin.getConfig()),
            Templates.pace(plugin.getConfig()),regionalEconomy,biomeCatalog,surplusMarket,materialGroups,itemValues,endgameConfig);
        ventures=Templates.ventures(plugin.getConfig(),itemValues);
        trustShop=Templates.trustShop(plugin.getConfig(),ventures);
        personal=Templates.personal(plugin.getConfig(),ventures);
        services=Templates.services(plugin.getConfig());
        merchants=Templates.merchants(plugin.getConfig());
        Class.forName("org.sqlite.JDBC");
        store=new OrderStore(plugin.getDataFolder().toPath().resolve("orders.db"),Clock.systemUTC());
        store.rules(Templates.reputation(plugin.getConfig()));
        store.trust(Bounds.whole(plugin.getConfig().get("orders.personal.fail-hours"),"orders.personal.fail-hours",0,2160)*3600L,
            Bounds.whole(plugin.getConfig().get("orders.personal.decline-hours"),"orders.personal.decline-hours",0,2160)*3600L);
        store.delivery(plugin.getConfig().getInt("orders.delivery.minutes"),
            Math.clamp(plugin.getConfig().getInt("orders.delivery.max-load-percent"),1,100));
        activeWatch=store.transaction(()->{
            store.rewritePlaques();
            store.reopenContracts();
            var duties=refreshOrders();
            for (String pool:store.settlements()) {
                if (BlueMapVillages.decodePool(pool)==null) continue;
                String existing=store.villageName(pool);
                if (existing==null || existing.isBlank()) {
                    var trade=store.villageTrade(pool);
                    store.ensureVillageName(pool,new VillageNames.Context(
                        trade!=null?trade:VillageTrade.PLAINS,
                        VillageNames.Terrain.OPEN,
                        VillageNames.Landmark.NONE));
                }
            }
            return duties;
        });
        villageNames.putAll(store.allVillageNames());
        villageBells.putAll(store.allVillageBells());
        villageBiomes.putAll(store.allVillageBiomes());
        // These keys also occur in playerdata and signs created by the first preview.
        receipt=NamespacedKey.fromString("chartersorders:inventory_receipt");
        selected=NamespacedKey.fromString("chartersorders:selected");
        boardKey=NamespacedKey.fromString("chartersorders:board");
        boardPoolKey=NamespacedKey.fromString("chartersorders:board_pool");
        boardPanelKey=NamespacedKey.fromString("chartersorders:board_panel");
        surveyKey=NamespacedKey.fromString("chartersorders:survey_start");
        plaqueKey=NamespacedKey.fromString("chartersorders:project_plaque");
        plaqueKindKey=NamespacedKey.fromString("chartersorders:project_plaque_kind");
        watchGolemKey=NamespacedKey.fromString("chartersorders:watch_golem");
        var cmd=Objects.requireNonNull(plugin.getCommand("orders"));
        cmd.setExecutor(this);
        cmd.setTabCompleter(this);
        plugin.getServer().getPluginManager().registerEvents(this,plugin);
        projectHistory=new ProjectSiteHistory(plugin);
        plugin.getServer().getPluginManager().registerEvents(projectHistory,plugin);
        for(Player p:Bukkit.getOnlinePlayers()) restore(p);
        plugin.getServer().getScheduler().runTaskTimer(plugin,()->{
            submit(this::refreshOrders,duties->{activeWatch=duties;syncWatchGolems();},this::logFailure);
            submitRead(store::stalePlaques,plaques->plaques.forEach(this::writePlaque),this::logFailure);
            if (project.enabled()) {
                submitRead(store::completedUnplacedProjects,this::placeCompletedProjects,this::logFailure);
            }
            submit(store::expireCargo,loads->loads.forEach(load->{
                var uuid=UUID.fromString(load.actor());
                carried.remove(uuid);
                var owner=Bukkit.getPlayer(uuid);
                if (owner!=null) owner.sendMessage(Component.text(load.village()
                    ? "Строк перевезення минув. Вантаж знову доступний на старті: "
                    : "Строк перевезення минув. Вантаж повернуто на «Мій рахунок»: ")
                    .append(itemCount(Templates.material(load.item()),load.n())));
            }),this::logFailure);
            for(var p:Bukkit.getOnlinePlayers()) {survey(p);deliverNotices(p);}
        },20,20*5);
        plugin.getServer().getScheduler().runTaskTimer(plugin,()->{
            for(var p:Bukkit.getOnlinePlayers()) if(!preview(p)) lead(p);
        },20,20);
        var control=Templates.sparkControl(plugin.getConfig());
        if (control!=null) {
            spark=new SparkRecorder(plugin,this,store,control);
            plugin.getServer().getScheduler().runTaskTimer(plugin,spark::tick,20*30,SparkRecorder.PERIOD_TICKS);
        }
        // Знімок вартості чарів на ковадлі на main thread (thread-safe для orders-sqlite)
        var anvilCosts=new HashMap<String,Integer>();
        try {
            var reg=io.papermc.paper.registry.RegistryAccess.registryAccess()
                .getRegistry(io.papermc.paper.registry.RegistryKey.ENCHANTMENT);
            for (var ench:reg) {
                anvilCosts.put(ench.getKey().toString(),Math.max(1,ench.getAnvilCost()));
            }
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING,"Не вдалося прочитати реєстр чарів для BlueMap",t);
        }
        this.enchantmentAnvilCosts=Map.copyOf(anvilCosts);
        // Відкриті села на BlueMap (без спойлерів і без форс-завантаження чанків)
        plugin.getServer().getScheduler().runTaskLater(plugin,this::syncBlueMapVillages,80L);
        plugin.getServer().getScheduler().runTaskTimer(plugin,this::syncBlueMapVillages,20L*60,20L*60);
    }

    private record BlueMapExportBundle(List<BlueMapVillages.VillagePin> pins,
                                       BlueMapVillages.AdminSnapshot admin,
                                       String seasonName) {}

    private void syncBlueMapVillages() {
        if (!plugin.getServer().getPluginManager().isPluginEnabled("BlueMap")) return;
        var costs=this.enchantmentAnvilCosts;
        long nowSec=Instant.now().getEpochSecond();
        submitRead(()->{
            var pools=store.settlements();
            var pins=new ArrayList<BlueMapVillages.VillagePin>(pools.size());
            var taken=new java.util.HashSet<String>(villageNames.values());
            var script=services.scriptorium();
            var life=rotation.life();
            var seasonObj=life.enabled()?life.season(nowSec):null;
            String seasonName=seasonObj!=null?seasonObj.name():"";
            var restingPools=engine.resting();
            var villageNamesMap=new HashMap<String,String>();
            var villageTradesMap=new HashMap<String,VillageTrade>();

            for (String pool:pools) {
                if (BlueMapVillages.decodePool(pool)==null) continue;
                var trade=store.villageTrade(pool);
                villageTradesMap.put(pool,trade);
                String name=plugin.getConfig().getString("orders.village-names."+pool);
                if (name==null || name.isBlank()) name=villageNames.get(pool);
                if (name==null || name.isBlank()) {
                    name=VillageNames.generate(pool,new VillageNames.Context(
                        trade!=null?trade:VillageTrade.PLAINS,
                        VillageNames.Terrain.OPEN,
                        VillageNames.Landmark.NONE),taken);
                    villageNames.putIfAbsent(pool,name);
                }
                taken.add(name);
                villageNamesMap.put(pool,name);
                String rawBiome=villageBiomes.get(pool);
                String biomeLabel=(rawBiome!=null && !rawBiome.isBlank())
                    ? BiomeNames.labelUk(rawBiome)
                    : (trade!=null?trade.biomeLabel():"Невідомий біом");
                String biomeKey=(rawBiome!=null && !rawBiome.isBlank())
                    ? BiomeNames.normalizeKey(rawBiome)
                    : (trade!=null?trade.name():"");

                // Настрій села (наліт, подія, пора року)
                var moodPins=new ArrayList<BlueMapVillages.MoodPin>();
                boolean isRaided=life.enabled() && store.raided(pool,life.raidSeconds());
                var moods=engine.moods(store,pool);
                for (int i=0;i<moods.size();i++) {
                    var m=moods.get(i);
                    boolean raidFlag=isRaided && life.raid()!=null && i==0 && m.name().equals(life.raid().name());
                    moodPins.add(new BlueMapVillages.MoodPin(m.name(),m.line(),raidFlag));
                }

                // Відкриті публічні замовлення
                var orderPins=new ArrayList<BlueMapVillages.OrderPin>();
                for (var o:store.board(0,pool)) {
                    var sp=o.spec();
                    orderPins.add(new BlueMapVillages.OrderPin(
                        o.id(),sp.title(),sp.kind().name(),
                        sp.itemKey(),BlueMapVillages.materialLabelUk(sp.itemKey()),
                        o.done(),sp.goal(),
                        sp.reward(),BlueMapVillages.materialLabelUk(sp.reward()),
                        sp.amount(),o.urgent(),o.end(),sp.reason()));
                }

                // Скрипторій і доступні книги з цінами
                String schoolTitle=null, schoolSummary=null;
                int used=0, max=0;
                var bookPins=new ArrayList<BlueMapVillages.BookPin>();
                if (script!=null) {
                    max=script.slots();
                    used=(int)store.booksInUse(pool);
                    if (trade!=null) {
                        var sp=script.specialty(trade);
                        if (sp!=null) { schoolTitle=sp.title(); schoolSummary=sp.summary(); }
                    }
                    for (var entry:store.catalog(pool)) {
                        if (entry.copiesLeft()<=0) continue;
                        var book=entry.book();
                        int anvil=costs.getOrDefault(book.enchantment(),2);
                        int emeralds=script.emeralds(book,anvil,trade);
                        int workMin=(int)Math.max(1L,Math.round(script.secondsFor(trade,book)/60.0));
                        String fit=script.fit(trade,book).name();
                        bookPins.add(new BlueMapVillages.BookPin(
                            book.enchantment(),
                            BlueMapVillages.enchantmentLabelUk(book.enchantment(),book.level()),
                            book.level(),
                            entry.discoverer(),
                            entry.copiesLeft(),
                            emeralds,
                            script.materials(),
                            workMin,
                            fit));
                    }
                }

                // Прогрес Комори
                String granaryText="Ще не будується";
                boolean granaryDone=false;
                BlueMapVillages.GranaryPin granaryPin=null;
                if (project.enabled()) {
                    var site=store.project(pool,Project.STOREHOUSE);
                    int totalStages=project.stages().size();
                    int totalAll=project.total(totalStages);
                    int contribs=site==null?0:store.contributors(site.id()).size();
                    if (site!=null && site.done()) {
                        granaryText="Збудовано (+"+project.stockBonusPercent()+"% складу)";
                        granaryDone=true;
                        granaryPin=new BlueMapVillages.GranaryPin(true,project.title(),true,
                            totalStages,totalStages,"",project.stockBonusPercent(),100,contribs,granaryText,List.of());
                    } else if (site!=null) {
                        int st=Math.min(site.stage(),Math.max(0,totalStages-1));
                        int doneAmt=project.total(site.stage());
                        var needPins=new ArrayList<BlueMapVillages.StageNeedPin>();
                        if (site.stage()<totalStages) {
                            for (var need:project.stages().get(site.stage()).needs().entrySet()) {
                                long have=Math.min(need.getValue(),store.quantity(OrderStore.reserve(site.id()),need.getKey()));
                                doneAmt+=(int)have;
                                needPins.add(new BlueMapVillages.StageNeedPin(
                                    need.getKey(),BlueMapVillages.materialLabelUk(need.getKey()),have,need.getValue()));
                            }
                        }
                        int pct=totalAll>0?(int)Math.min(100L,Math.round(doneAmt*100.0/totalAll)):0;
                        if (site.stage()>0 || contribs>0 || doneAmt>0) {
                            granaryText="Будується: етап "+(site.stage()+1)+" із "+totalStages;
                        }
                        String stTitle=site.stage()<totalStages?project.stages().get(st).title():"";
                        granaryPin=new BlueMapVillages.GranaryPin(true,project.title(),false,
                            site.stage(),totalStages,stTitle,project.stockBonusPercent(),pct,contribs,granaryText,needPins);
                    }
                    if (project.bakery()!=null) {
                        var bakeSite=store.project(pool,Project.BAKERY);
                        if (bakeSite!=null && (bakeSite.done() || bakeSite.stage()>0)) {
                            int bStages=project.bakery().stages().size();
                            String bakeNote=bakeSite.done()
                                ? project.bakery().title()+": збудовано"
                                : project.bakery().title()+": етап "+(bakeSite.stage()+1)+"/"+bStages;
                            granaryText+=" · "+bakeNote;
                        }
                    }
                }

                // Теслярська майстерня (тайга)
                BlueMapVillages.WorkshopPin workshopPin=null;
                var ws=engine.workshop(store,pool);
                if (ws!=null) {
                    workshopPin=new BlueMapVillages.WorkshopPin(
                        ws.batch()!=null,ws.logs(),rotation.carpentry().consumed(),
                        ws.planks(),ws.reserved(),ws.batch()!=null?ws.batch().readyAt():null);
                }

                pins.add(new BlueMapVillages.VillagePin(pool,name,biomeLabel,schoolTitle,schoolSummary,
                    used,max,granaryText,granaryDone,null,null,null,null,biomeKey,
                    moodPins,orderPins,bookPins,granaryPin,workshopPin));
            }

            // Приватний адмін-знімок КнК
            var summaries=store.poolSummaries(sharedPool());
            var adminPools=new ArrayList<BlueMapVillages.AdminPoolPin>(summaries.size());
            int totalVillages=0, restingCount=0;
            long totalOpen=0, totalPersonal=0;
            for (var sum:summaries) {
                String pId=sum.pool();
                boolean isRest=restingPools.contains(pId);
                if (sum.settlement()) totalVillages++;
                if (isRest) restingCount++;
                totalOpen+=sum.openOrders();
                totalPersonal+=sum.openPersonal();
                var stockPins=new ArrayList<BlueMapVillages.StockPin>(sum.stock().size());
                for (var b:sum.stock()) {
                    int cap=engine.storageLimit(store,pId,b.item());
                    stockPins.add(new BlueMapVillages.StockPin(b.item(),BlueMapVillages.materialLabelUk(b.item()),b.quantity(),cap));
                }
                var consumedPins=new ArrayList<BlueMapVillages.StockPin>();
                for (var b:store.consumed(pId)) {
                    consumedPins.add(new BlueMapVillages.StockPin(b.item(),BlueMapVillages.materialLabelUk(b.item()),b.quantity(),0));
                }
                var j=store.journalSummary(pId);
                var tr=villageTradesMap.get(pId);
                String pName=villageNamesMap.getOrDefault(pId,pId.equals(sharedPool())?"Спільний фонд":OrderStore.villageLabel(pId));
                String pBiome=tr!=null?tr.biomeLabel():(sum.settlement()?"Село":"Фонд");
                adminPools.add(new BlueMapVillages.AdminPoolPin(
                    pId,pName,sum.settlement(),null,null,null,null,pBiome,isRest,
                    sum.openOrders(),sum.openPersonal(),store.workers(pId,3*86400L),
                    stockPins,consumedPins,
                    j.sinkItems(),j.consumedItems(),j.projectConsumed(),
                    j.activeTranscriptions(),j.readyTranscriptions(),j.claimedTranscriptions(),
                    store.completedBatchCount(pId)));
            }
            var adminSnap=new BlueMapVillages.AdminSnapshot(
                totalVillages,restingCount,totalOpen,totalPersonal,
                store.burned("",nowSec-86400L),store.burned("",0L),
                store.reconcileClosedOrders(),adminPools);
            return new BlueMapExportBundle(pins,adminSnap,seasonName);
        },bundle->{
            // На головному потоці доповнюємо світом та точними координатами основного дзвона (без форс-завантаження чанків)
            var locMap=new HashMap<String,int[]>();
            var worldMap=new HashMap<String,String>();
            var locatedPins=new ArrayList<BlueMapVillages.VillagePin>(bundle.pins().size());
            for (var pin:bundle.pins()) {
                var savedBell=villageBells.get(pin.pool());
                if (savedBell!=null && Bukkit.getWorld(savedBell.world())!=null) {
                    int y=savedBell.y()+2;
                    locMap.put(pin.pool(),new int[]{savedBell.x(),y,savedBell.z()});
                    worldMap.put(pin.pool(),savedBell.world());
                    locatedPins.add(pin.withLocation(savedBell.world(),savedBell.x(),y,savedBell.z()));
                    if (villageBiomes.get(pin.pool())==null || pin.schoolTitle()==null || pin.schoolTitle().isBlank()) {
                        World bw=Bukkit.getWorld(savedBell.world());
                        resolveBiomeAsync(bw,pin.pool(),savedBell.x(),savedBell.y(),savedBell.z(),
                            pin.schoolTitle()==null || pin.schoolTitle().isBlank());
                    }
                    continue;
                }
                var c=BlueMapVillages.decodePool(pin.pool());
                if (c!=null) {
                    var w=Bukkit.getWorld(c.worldId());
                    if (w!=null) {
                        int minCx=c.minChunkX(), minCz=c.minChunkZ();
                        var foundBell=VillageFunds.findPrimaryBell(w,pin.pool(),minCx,minCz);
                        if (foundBell!=null) {
                            var bp=new OrderStore.BellPos(w.getName(),foundBell.getX(),foundBell.getY(),foundBell.getZ());
                            villageBells.put(pin.pool(),bp);
                            String poolKey=pin.pool();
                            submit(()->{
                                store.saveVillageBell(poolKey,bp.world(),bp.x(),bp.y(),bp.z(),false);
                                return null;
                            },u->{},this::logFailure);
                            int y=bp.y()+2;
                            locMap.put(poolKey,new int[]{bp.x(),y,bp.z()});
                            worldMap.put(poolKey,bp.world());
                            locatedPins.add(pin.withLocation(bp.world(),bp.x(),y,bp.z()));
                            continue;
                        }
                        resolveBellAsync(w,pin.pool(),minCx,minCz);
                        int y=w.isChunkLoaded(c.blockX()>>4,c.blockZ()>>4)
                            ? w.getHighestBlockYAt(c.blockX(),c.blockZ(),HeightMap.MOTION_BLOCKING_NO_LEAVES)+2
                            : 72;
                        locMap.put(pin.pool(),new int[]{c.blockX(),y,c.blockZ()});
                        worldMap.put(pin.pool(),w.getName());
                        locatedPins.add(pin.withLocation(w.getName(),c.blockX(),y,c.blockZ()));
                        continue;
                    }
                }
                locatedPins.add(pin);
            }
            var locatedAdminPools=new ArrayList<BlueMapVillages.AdminPoolPin>(bundle.admin().pools().size());
            for (var ap:bundle.admin().pools()) {
                var xyz=locMap.get(ap.pool());
                if (xyz!=null) {
                    locatedAdminPools.add(ap.withLocation(worldMap.get(ap.pool()),xyz[0],xyz[1],xyz[2]));
                } else {
                    locatedAdminPools.add(ap);
                }
            }
            var finalAdmin=new BlueMapVillages.AdminSnapshot(
                bundle.admin().totalVillages(),bundle.admin().restingCount(),
                bundle.admin().totalOpenOrders(),bundle.admin().totalOpenPersonal(),
                bundle.admin().burnedEmeralds24h(),bundle.admin().burnedEmeraldsAll(),
                bundle.admin().closedOrderDiscrepancies(),locatedAdminPools);

            int synced=BlueMapVillages.syncMarkers(locatedPins,plugin.getLogger());
            if (synced>0 && synced!=lastLoggedBlueMapVillages) {
                lastLoggedBlueMapVillages=synced;
                plugin.getLogger().info("[BlueMapVillages] Оновлено відкритих сіл на мапі: "+synced);
            }

            long updatedMs=System.currentTimeMillis();
            String pubJson=BlueMapVillages.formatPublicJson(locatedPins,bundle.seasonName(),updatedMs);
            String admJson=BlueMapVillages.formatAdminJson(finalAdmin,updatedMs);
            var dataPath=plugin.getDataFolder().toPath();
            var webroot=BlueMapVillages.resolveWebroot(dataPath);
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin,()->{
                BlueMapVillages.writeAtomically(webroot.resolve(BlueMapVillages.PUBLIC_JSON_FILE),pubJson,plugin.getLogger());
                String tok=BlueMapVillages.readSharedAdminToken(dataPath);
                String prev=this.lastAdminToken;
                if (prev!=null && !prev.equals(tok)) {
                    try {
                        java.nio.file.Files.deleteIfExists(webroot.resolve(BlueMapVillages.ADMIN_JSON_PREFIX+prev+".json"));
                    } catch (java.io.IOException ignored) {}
                }
                if (tok!=null) {
                    this.lastAdminToken=tok;
                    BlueMapVillages.writeAtomically(webroot.resolve(BlueMapVillages.ADMIN_JSON_PREFIX+tok+".json"),admJson,plugin.getLogger());
                } else {
                    this.lastAdminToken=null;
                }
            });
        },this::logFailure);
    }

    /**
     * Асинхронно знаходить основний дзвін уже відкритого села серед згенерованих чанків
     * ({@code gen=false}, нові чанки ніколи не створюються) і одноразово зберігає його в {@code village_bells}.
     */
    private void resolveBellAsync(World world, String pool, int minCx, int minCz) {
        if (world == null || pool == null) return;
        if (villageBells.containsKey(pool) || resolvedOrCheckedBells.contains(pool) || !pendingBellScans.add(pool)) {
            return;
        }
        var bestBell = new AtomicReference<VillageFunds.BellCandidate>();
        var fallbackCenter = new AtomicReference<VillageFunds.BellCandidate>();
        var futures = new ArrayList<CompletableFuture<Void>>();
        for (int cx = minCx; cx <= minCx + 10; cx++) {
            for (int cz = minCz; cz <= minCz + 10; cz++) {
                if (!world.isChunkGenerated(cx, cz)) continue;
                var cf = world.getChunkAtAsync(cx, cz, false).thenAccept(chunk -> {
                    if (chunk == null) return;
                    var cand = VillageFunds.inspectChunkForPool(chunk, pool);
                    if (cand == null) return;
                    if (cand.hasBell()) {
                        bestBell.updateAndGet(prev -> (prev == null || cand.distSq() < prev.distSq()) ? cand : prev);
                    } else {
                        fallbackCenter.compareAndSet(null, cand);
                    }
                }).exceptionally(ex -> null);
                futures.add(cf);
            }
        }
        if (futures.isEmpty()) {
            pendingBellScans.remove(pool);
            resolvedOrCheckedBells.add(pool);
            return;
        }
        String worldName = world.getName();
        CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).whenComplete((v, err) -> {
            if (!plugin.isEnabled()) {
                pendingBellScans.remove(pool);
                return;
            }
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                pendingBellScans.remove(pool);
                resolvedOrCheckedBells.add(pool);
                if (villageBells.containsKey(pool)) return;
                var chosen = bestBell.get() != null ? bestBell.get() : fallbackCenter.get();
                if (chosen == null) return;
                var bp = new OrderStore.BellPos(worldName, chosen.bellX(), chosen.bellY(), chosen.bellZ());
                villageBells.put(pool, bp);
                submit(() -> {
                    store.saveVillageBell(pool, bp.world(), bp.x(), bp.y(), bp.z(), false);
                    return null;
                }, u -> {}, this::logFailure);
                resolveBiomeAsync(world, pool, bp.x(), bp.y(), bp.z(), true);
                plugin.getServer().getScheduler().runTaskLater(plugin, this::syncBlueMapVillages, 20L);
            });
        });
    }

    /**
     * Асинхронно зчитує точний біом світу (включно з {@code terralith:*}) лише з уже згенерованого чанка
     * ({@code gen=false}) і за потреби дозаповнює торговельний профіль {@code village_trade}.
     */
    private void resolveBiomeAsync(World world, String pool, int x, int y, int z, boolean needTrade) {
        if (world == null || pool == null) return;
        boolean needBiome = villageBiomes.get(pool) == null;
        if ((!needBiome && !needTrade) || checkedBiomes.contains(pool) || !pendingBiomeScans.add(pool)) {
            return;
        }
        int cx = x >> 4, cz = z >> 4;
        if (!world.isChunkGenerated(cx, cz)) {
            pendingBiomeScans.remove(pool);
            checkedBiomes.add(pool);
            return;
        }
        world.getChunkAtAsync(cx, cz, false).thenAccept(chunk -> {
            if (chunk == null || !plugin.isEnabled()) {
                pendingBiomeScans.remove(pool);
                return;
            }
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                pendingBiomeScans.remove(pool);
                checkedBiomes.add(pool);
                String biomeKey = BiomeNames.normalizeKey(world.getBiome(x, y, z).getKey().toString());
                villageBiomes.put(pool, biomeKey);
                VillageTrade inferred = null;
                if (needTrade) {
                    var found = VillageFunds.find(world.getBlockAt(x, y, z));
                    inferred = found != null ? VillageFunds.trade(found) : BiomeNames.inferVillageTrade(biomeKey);
                }
                final VillageTrade tradeToSave = inferred;
                submit(() -> {
                    store.saveVillageBiome(pool, biomeKey, false);
                    if (tradeToSave != null) {
                        store.registerVillageTrade(pool, tradeToSave);
                    }
                    return null;
                }, u -> {}, this::logFailure);
                plugin.getServer().getScheduler().runTaskLater(plugin, this::syncBlueMapVillages, 20L);
            });
        }).exceptionally(ex -> {
            pendingBiomeScans.remove(pool);
            return null;
        });
    }
    private Map<String,Long> refreshOrders() throws java.sql.SQLException {
        store.expire();
        store.finishTranscriptions();
        store.finishServices();
        store.keepContracts(false);
        engine.tick(store);
        services.watch(store,engine,sharedPool());
        if (store.takePoolsChanged()) knownPools=store.poolIds(sharedPool());
        return services.guard()==null?Map.of():store.activeWatch();
    }
    public void disable() {
        if(store!=null) {
            // The server saves the world right after this, so the new buildings stand for good.
            var standing=List.copyOf(built);
            if (!standing.isEmpty()) writer.execute(()->{
                try {store.transaction(()->{for (long id:standing) store.confirmPlacedSite(id);return null;});} catch(Exception e){logFailure(e);}
            });
            writer.execute(()->{
                try {store.transaction(()->{store.keepContracts(true);return null;});} catch(Exception e){logFailure(e);}
            });
            writer.execute(()->{try {store.close();} catch(Exception e){logFailure(e);} });
        }
        writer.shutdown();
        try {writer.awaitTermination(30,TimeUnit.SECONDS);} catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
    void logFailure(Exception e) { plugin.getLogger().log(Level.SEVERE,"Помилка операції Orders",e); }
    private void main(Runnable callback) {
        if(plugin.isEnabled()) plugin.getServer().getScheduler().runTask(plugin,callback);
    }
    <T> void submit(OrderStore.Work<T> work,Consumer<T> ok, Consumer<Exception> error) {
        writer.execute(()->{
            try { T result=store.transaction(work); main(()->ok.accept(result)); }
            catch(Exception e) {main(()->error.accept(e));}
        });
    }
    private <T> void submitRead(OrderStore.Work<T> work,Consumer<T> ok, Consumer<Exception> error) {
        writer.execute(()->{
            try { T result=store.read(work); main(()->ok.accept(result)); }
            catch(Exception e) {main(()->error.accept(e));}
        });
    }
    private void report(CommandSender who,Exception e) {
        if(e instanceof IllegalArgumentException) who.sendMessage(e.getMessage());
        else {logFailure(e);who.sendMessage("Помилка сховища. Перевірте журнал сервера.");}
    }
    private <T> void run(CommandSender who,OrderStore.Work<T> work,Consumer<T> ok) {
        submit(work,ok,e->report(who,e));
    }
    private <T> void runRead(CommandSender who,OrderStore.Work<T> work,Consumer<T> ok) {
        submitRead(work,ok,e->report(who,e));
    }
    private record PendingNotices(List<OrderStore.Notice> orders, List<OrderStore.WorkshopNotice> workshop,
                                  List<OrderStore.Finished> work, List<OrderStore.ProjectNotice> building,
                                  List<OrderStore.ServiceNews> services,List<OrderStore.WatchNews> watch) {}
    private void deliverNotices(Player p) {
        String actor=actor(p);
        submitRead(()->store.hasNotices(actor) || store.hasWorkshopNotices(actor) || store.hasFinishedWork(actor)
                || store.hasProjectNotices(actor) || services.news()!=null && store.hasServiceNews(actor)
                || services.guard()!=null && store.hasWatchNews(actor),has->{
            if (!has || !p.isOnline()) return;
            submit(()->new PendingNotices(store.takeNotices(actor),store.takeWorkshopNotices(actor),store.claimFinishedWork(actor),
                store.takeProjectNotices(actor),services.takeNews(store,engine,actor),
                services.guard()==null?List.of():store.takeWatchNews(actor)),pending->{
                if (!p.isOnline()) return;
                for (var notice:pending.orders()) {
                    var o=notice.order();
                    String how=switch(o.state()){case "COMPLETED" -> "виконано";case "EXPIRED" -> "закрито за строком";default -> "скасовано";};
                    p.sendMessage(Component.text("#"+o.id()+" "+o.spec().title()+": "+how+". ",NamedTextColor.GREEN)
                        .append(notice.reward()>0
                            ? rewardText("Ваша нагорода: ",notice.reward(),o.spec()).append(Component.text(". Забрати: дошка → «Мій рахунок»."))
                            : Component.text("Нагороди за ваш внесок немає.")));
                    if (o.state().equals("COMPLETED")) bonusLines(notice.terms()).forEach(p::sendMessage);
                    if (notice.pause()>0) p.sendMessage(Component.text(poolDisplayName(o.pool())
                        +" · Строк минув. Особистих замовлень тут не даватимуть ще "+timeLeft(notice.pause())+".",NamedTextColor.YELLOW));
                }
                for (var wn:pending.workshop()) {
                    p.sendMessage(Component.text(poolDisplayName(wn.pool())+" · Теслярська майстерня підготувала ",NamedTextColor.GREEN)
                        .append(itemCount(Templates.material(wn.output()),wn.produced()).color(NamedTextColor.GOLD))
                        .append(Component.text(". Перевір дошку — з’явилася нова оплата.",NamedTextColor.GRAY)));
                }
                if (!pending.workshop().isEmpty()) {
                    p.playSound(p.getLocation(),Sound.UI_STONECUTTER_TAKE_RESULT,0.7f,1.1f);
                }
                for (var done:pending.work()) {
                    p.sendMessage(Component.text(poolDisplayName(done.pool())
                            +(done.book() ? " · Скрипторій закінчив роботу: " : " · Замовлення готове: "),NamedTextColor.GREEN)
                        .append(Items.count(done.item(),done.n()).color(NamedTextColor.GOLD))
                        .append(Component.text(". Забрати: дошка → «Мій рахунок».",NamedTextColor.GRAY)));
                }
                if (project.enabled()) for (var news:pending.building()) {
                    var plan=news.kind().equals(Project.BAKERY)?project.bakery():project;
                    if (plan==null) continue;
                    String benefit=plan.stockBonusPercent()>0?" Тепер село триматиме більші запаси.":"";
                    for (var good:openedBy(news.kind())) benefit+=" Нова послуга: «"+good.title()+"».";
                    p.sendMessage(Component.text(poolDisplayName(news.pool())+" · «"+plan.title()+"» "
                            +(news.last() ? "збудовано!"+benefit : "· завершено етап "+news.stage()+"."),
                            NamedTextColor.GREEN)
                        .append(Component.text(" Твій внесок: "+news.own()+" із "+plan.total(news.last() ? news.stage() : plan.stages().size())+".",NamedTextColor.GOLD)));
                }
                if (project.enabled() && !pending.building().isEmpty()) p.playSound(p.getLocation(),Sound.BLOCK_ANVIL_USE,0.5f,1.2f);
                if (!pending.services().isEmpty()) p.playSound(p.getLocation(),Sound.BLOCK_NOTE_BLOCK_CHIME,0.45f,1.0f);
                tellServices(p,pending.services());
                for (var news:pending.watch()) p.sendMessage(Component.text(
                    poolDisplayName(news.pool())+" · "+news.event().message,
                    news.event()==Services.Watch.Event.PAUSED?NamedTextColor.YELLOW:NamedTextColor.GREEN));
                if (!pending.watch().isEmpty()) {
                    boolean paused=pending.watch().stream().anyMatch(n->n.event()==Services.Watch.Event.PAUSED);
                    p.playSound(p.getLocation(),paused?Sound.ITEM_SHIELD_BLOCK:Sound.BLOCK_BELL_USE,0.6f,paused?0.85f:1.15f);
                }
            },this::logFailure);
        },this::logFailure);
    }
    /** A funded watch protects villagers only inside their own generated village. */
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true)
    public void protectVillagers(EntityDamageByEntityEvent event) {
        if (activeWatch.isEmpty() || !(event.getEntity() instanceof Villager villager)) return;
        var attacker=event.getDamager();
        if (!(attacker instanceof Raider) && !(attacker instanceof Projectile projectile
                && projectile.getShooter() instanceof Raider)) return;
        var village=VillageFunds.find(villager.getLocation().getBlock());
        if (village!=null && activeWatch.getOrDefault(village.pool(),0L)>Instant.now().getEpochSecond())
            event.setDamage(event.getDamage()*0.75);
    }

    /** Тримає фізичних вартових големів у завантажених селах відповідно до активної оплаченої варти. */
    private void syncWatchGolems() {
        if (watchGolemKey==null) return;
        long now=Instant.now().getEpochSecond();
        var present=new HashMap<String,IronGolem>();
        for (World world:Bukkit.getWorlds()) {
            for (IronGolem golem:world.getEntitiesByClass(IronGolem.class)) {
                String pool=golem.getPersistentDataContainer().get(watchGolemKey,PersistentDataType.STRING);
                if (pool==null || pool.isBlank()) continue;
                if (present.containsKey(pool) || !golem.isValid() || golem.isDead()) {
                    golem.remove();
                    continue;
                }
                present.put(pool,golem);
            }
        }
        // 1. Забираємо големів у селах, де варта на паузі / закінчилася
        for (var entry:present.entrySet()) {
            String pool=entry.getKey();
            boolean active=activeWatch.getOrDefault(pool,0L)>now;
            if (WatchGuard.decide(active,true,0.0,false)==WatchGuard.Action.DEPART) {
                IronGolem golem=entry.getValue();
                golem.getWorld().playSound(golem.getLocation(),Sound.ENTITY_IRON_GOLEM_STEP,0.6f,0.8f);
                golem.remove();
            }
        }
        // 2. Підтримуємо / спавнимо големів в активних завантажених селах (ніколи не форс-вантажимо чанки)
        for (var entry:activeWatch.entrySet()) {
            String pool=entry.getKey();
            if (entry.getValue()<=now) continue;
            var bell=knownBell(pool);
            if (bell==null) continue;
            World world=Bukkit.getWorld(bell.world());
            if (world==null || !world.isChunkLoaded(bell.x()>>4,bell.z()>>4)) continue;
            Location home=new Location(world,bell.x()+0.5,bell.y()+1.0,bell.z()+0.5);
            IronGolem existing=present.get(pool);
            double distSq=(existing!=null && existing.getWorld().equals(world))
                ? existing.getLocation().distanceSquared(home) : 0.0;
            boolean onCooldown=watchGolemRespawnAfter.getOrDefault(pool,0L)>now;
            switch (WatchGuard.decide(true,existing!=null,distSq,onCooldown)) {
                case SPAWN -> {
                    Location spot=safeGolemSpawn(home);
                    if (spot!=null) crowdedBells.remove(pool);
                    else if (crowdedBells.add(pool)) plugin.getLogger().warning("Вартовому голему нема де стати біля дзвона "
                        +bell.x()+" "+bell.y()+" "+bell.z()+" у селі «"+poolDisplayName(pool)+"».");
                    if (spot!=null) world.spawn(spot,IronGolem.class,g->{
                        g.getPersistentDataContainer().set(watchGolemKey,PersistentDataType.STRING,pool);
                        g.setPlayerCreated(true);
                        g.setPersistent(true);
                        g.setRemoveWhenFarAway(false);
                        g.customName(Component.text(WatchGuard.golemDisplayName(poolDisplayName(pool)),NamedTextColor.GOLD));
                        g.setCustomNameVisible(true);
                    });
                }
                case WALK_BACK -> existing.getPathfinder().moveTo(home,1.0);
                case TELEPORT -> {
                    existing.getPathfinder().stopPathfinding();
                    Location spot=safeGolemSpawn(home);
                    if (spot!=null) existing.teleport(spot);
                }
                default -> {}
            }
        }
    }

    /**
     * A board on a sign opens the village without anybody touching its bell, so the bell may still have to be found.
     * Only loaded chunks are searched, and only a real bell counts: a guess would be kept for good.
     */
    private OrderStore.BellPos knownBell(String pool) {
        var saved=villageBells.get(pool);
        var corner=saved!=null ? null : BlueMapVillages.decodePool(pool);
        var world=corner==null ? null : Bukkit.getWorld(corner.worldId());
        var bell=world==null ? null : VillageFunds.findPrimaryBell(world,pool,corner.minChunkX(),corner.minChunkZ());
        if (bell==null) return saved;
        var found=new OrderStore.BellPos(world.getName(),bell.getX(),bell.getY(),bell.getZ());
        villageBells.put(pool,found);
        submit(()->{store.saveVillageBell(pool,found.world(),found.x(),found.y(),found.z(),false);return null;},unused->{},this::logFailure);
        return found;
    }
    /** What keeps a paid golem away from its post, or null. */
    private String watchTrouble(String pool) {
        var bell=knownBell(pool);
        return WatchGuard.trouble(bell!=null && Bukkit.getWorld(bell.world())!=null,crowdedBells.contains(pool),
            watchGolemRespawnAfter.getOrDefault(pool,0L)-Instant.now().getEpochSecond());
    }
    /** Nobody pays for a golem that has nowhere to stand, so the village has to be loaded enough to see that. */
    private String watchRefusal(String pool) {
        var bell=knownBell(pool);
        var world=bell==null ? null : Bukkit.getWorld(bell.world());
        boolean seen=world!=null && world.isChunkLoaded(bell.x()>>4,bell.z()>>4);
        boolean crowded=seen && safeGolemSpawn(new Location(world,bell.x()+0.5,bell.y()+1.0,bell.z()+0.5))==null;
        return WatchGuard.trouble(seen,crowded,0);
    }

    /** Solid ground near the bell with room for a golem, which is almost three blocks tall, or null. */
    private static Location safeGolemSpawn(Location bellHome) {
        World world=bellHome.getWorld();
        int bx=bellHome.getBlockX(), by=bellHome.getBlockY(), bz=bellHome.getBlockZ();
        for (int r=1;r<=6;r++) {
            for (int dx=-r;dx<=r;dx++) {
                for (int dz=-r;dz<=r;dz++) {
                    if (Math.max(Math.abs(dx),Math.abs(dz))!=r) continue;
                    int x=bx+dx, z=bz+dz;
                    if (!world.isChunkLoaded(x>>4,z>>4)) continue;
                    for (int dy=1;dy>=-3;dy--) {
                        int y=by+dy;
                        if (!world.getBlockAt(x,y-1,z).getType().isSolid() || world.getBlockAt(x,y,z).isLiquid()) continue;
                        if (!world.hasCollisionsIn(new BoundingBox(x-0.2,y+0.01,z-0.2,x+1.2,y+2.7,z+1.2)))
                            return new Location(world,x+0.5,y,z+0.5);
                    }
                }
            }
        }
        return null;
    }
    /** One message per settlement: a raid may stop every craftsman at once. */
    private void tellServices(Player p,List<OrderStore.ServiceNews> news) {
        var byPool=new LinkedHashMap<String,List<OrderStore.ServiceNews>>();
        for (var item:news) byPool.computeIfAbsent(item.pool(),unused->new ArrayList<>()).add(item);
        byPool.forEach((pool,items)->{
            var lines=new ArrayList<Component>();
            lines.add(Component.text(poolDisplayName(pool)+" · Новини послуг",NamedTextColor.GOLD));
            var stopped=items.stream().filter(item->!Book.is(item.service()) && !item.works()).toList();
            for (var item:stopped) lines.add(goodNews(item));
            if (!stopped.isEmpty()) lines.add(Component.text(
                Services.advice(stopped.stream().anyMatch(OrderStore.ServiceNews::wanted)),NamedTextColor.GRAY));
            for (var item:items) if (!Book.is(item.service()) && item.works()) lines.add(goodNews(item));
            bookNews(lines,items,false,"Переписувач відклав перо, потрібен новий зразок",NamedTextColor.YELLOW);
            bookNews(lines,items,true,"Скрипторій знову переписує",NamedTextColor.GREEN);
            p.sendMessage(Component.join(JoinConfiguration.newlines(),lines));
        });
    }
    /** Books share one line, however many of them there are. */
    private static void bookNews(List<Component> lines,List<OrderStore.ServiceNews> items,boolean works,String said,NamedTextColor color) {
        var names=items.stream().filter(item->Book.is(item.service()) && item.works()==works).map(item->Items.name(item.service())).toList();
        if (!names.isEmpty()) lines.add(Component.text(said+": ",color)
            .append(Component.join(JoinConfiguration.commas(true),names)).append(Component.text(".")));
    }
    /** What happened to a service, in the words of the settlement: a number would give the formula away. */
    private Component goodNews(OrderStore.ServiceNews news) {
        var color=news.works() ? NamedTextColor.GREEN : NamedTextColor.YELLOW;
        var good=services.goods().stream().filter(g->g.id().equals(news.service())).findFirst().orElse(null);
        String title=good==null ? news.service() : good.title();
        if (news.works()) return Component.text(good==null || good.voice().working().isEmpty()
            ? "«"+title+"»: робота йде." : good.voice().working()+".",color);
        String said=good==null ? "" : good.voice().lacking().getOrDefault(news.lacking(),"");
        var text=said.isEmpty() ? Component.text("«"+title+"»: робота стоїть, бракує вільного запасу: ",color)
            .append(Items.name(news.lacking())).append(Component.text(".",color)) : Component.text(said+".",color);
        return news.why().isEmpty() ? text : text.append(Component.text(" "+news.why()+".",NamedTextColor.GRAY));
    }
    private static Component itemName(Material item) { return Component.translatable(item.translationKey()); }
    private static Component itemCount(Material item,long n) { return itemName(item).append(Component.text(" × "+n)); }
    /** An item name in white, not purple italic, for a menu button. */
    private static Component label(Component text) {
        return text.colorIfAbsent(NamedTextColor.WHITE).decoration(TextDecoration.ITALIC,false);
    }
    private static Component rewardText(String prefix,long amount,Spec s) {
        return Component.text(prefix+amount+" × ",NamedTextColor.GOLD)
            .append(Component.translatable(Templates.material(s.reward()).translationKey()));
    }
    /** points: how much the player's reputation has grown, or -1 when nobody should be told. */
    private record Given(int amount,long reward,OrderStore.Order order,OrderStore.Rank reached,long points) {
        Given(int amount,long reward,OrderStore.Order order,OrderStore.Rank reached) { this(amount,reward,order,reached,-1); }
    }
    /** Contributes and reports how much reward that very contribution brought. */
    private Given give(long id,String actor,Spec.Kind kind,int n) throws java.sql.SQLException {
        return give(id,actor,kind,n,null);
    }
    private Given give(long id,String actor,Spec.Kind kind,int n,String actualItem) throws java.sql.SQLException {
        long before=store.paid(id,actor);
        String pool=store.order(id).pool();
        var old=store.standing(pool,actor);
        int accepted=actualItem==null
            ? store.contribute(id,actor,kind,n)
            : store.contributeWithItem(id,actor,kind,n,actualItem,materialGroups);
        var now=store.standing(pool,actor);
        return new Given(accepted,store.paid(id,actor)-before,store.order(id),Objects.equals(old.rank(),now.rank())?null:now.rank(),
            now.items()-old.items());
    }
    private void announce(Player p,Given given) {
        var o=given.order();
        var text=Component.text(o.spec().title()+": +"+given.amount()+" ("+o.done()+"/"+o.spec().goal()+")");
        if (given.reward()>0) text=text.append(rewardText(" · на рахунок +",given.reward(),o.spec()));
        if (given.points()>0) text=text.append(Component.text(" · репутація +"+given.points()));
        p.sendMessage(text);
        if (given.points()==0 && o.spec().itemSubmission()) p.sendMessage(Component.text(
            "Сьогодні цей ресурс тут більше не додає репутації. Принеси щось інше.",NamedTextColor.GRAY));
        if (given.reached()!=null) p.sendMessage(Component.text("Тебе тут тепер знають як «"+given.reached().name()
            +"». Подарунок чекає на «Моєму рахунку», а добовий ліміт зріс.",NamedTextColor.GREEN));
        if (o.state().equals("COMPLETED") || given.reached()!=null) {
            p.getWorld().spawnParticle(Particle.HAPPY_VILLAGER,p.getLocation().add(0,1,0),40,1,0.8,1);
            p.playSound(p.getLocation(),Sound.ENTITY_VILLAGER_CELEBRATE,1f,1f);
        }
    }
    private record Restored(OrderStore.Order order, int cargo) {}
    private void restore(Player p) {
        recover(p);
        deliverNotices(p);
        Long id=p.getPersistentDataContainer().get(selected,PersistentDataType.LONG);
        if(id!=null) {
            String actor=actor(p);
            runRead(p,()->{
                var o=store.order(id);
                int cargo=o.spec().kind()==Spec.Kind.DELIVER ? store.carried(id,actor) : 0;
                return new Restored(o,cargo);
            },res->{
                var o=res.order();
                if(p.isOnline() && Objects.equals(id,p.getPersistentDataContainer().get(selected,PersistentDataType.LONG)) && open(o)) {
                    tracking.put(p.getUniqueId(),o);
                    if (o.spec().kind()==Spec.Kind.DELIVER) carried.put(p.getUniqueId(),res.cargo());
                    else if (o.spec().kind()==Spec.Kind.EXPLORE) restoreSurveyState(p,o.id());
                } else {
                    p.getPersistentDataContainer().remove(surveyKey);
                }
            });
        }
    }
    private void saveSurveyState(Player p,long orderId,Location start,boolean doneWalking) {
        if (start==null || start.getWorld()==null) return;
        String encoded=orderId+"\n"+start.getWorld().getName()+"\n"+start.getX()+"\n"+start.getY()+"\n"+start.getZ()+"\n"+(doneWalking?"1":"0");
        p.getPersistentDataContainer().set(surveyKey,PersistentDataType.STRING,encoded);
    }
    private void restoreSurveyState(Player p,long expectedOrderId) {
        String raw=p.getPersistentDataContainer().get(surveyKey,PersistentDataType.STRING);
        if (raw==null) return;
        String[] parts=raw.split("\n");
        if (parts.length!=6) return;
        try {
            if (Long.parseLong(parts[0])!=expectedOrderId) return;
            World w=Bukkit.getWorld(parts[1]);
            if (w==null) return;
            var loc=new Location(w,Double.parseDouble(parts[2]),Double.parseDouble(parts[3]),Double.parseDouble(parts[4]));
            surveyStart.put(p.getUniqueId(),loc);
            if ("1".equals(parts[5])) walked.add(p.getUniqueId());
            else walked.remove(p.getUniqueId());
        } catch (NumberFormatException ignored) {}
    }
    private boolean open(OrderStore.Order o) {
        return o.state().equals("OPEN") && Instant.now().getEpochSecond()<o.end();
    }
    private static String actor(Player p) {return p.getUniqueId().toString();}
    private static int positive(String arg) {
        try {int n=Integer.parseInt(arg); if(n>0)return n;} catch(NumberFormatException ignored){}
        throw new IllegalArgumentException("Введіть додатну цілу кількість.");
    }
    private static String pool(String name) {
        if(!name.matches("[a-z0-9_-]{1,48}")) throw new IllegalArgumentException("ID фонду: a–z, 0–9, _ або -.");
        return name;
    }
    private static String arg(String[] args,int i) {
        if(i>=args.length) throw new IllegalArgumentException("Бракує аргументу. /orders help");
        return args[i];
    }
    private static void admin(CommandSender s) {
        if(!s.hasPermission("orders.admin")) throw new IllegalArgumentException("Потрібен дозвіл orders.admin.");
    }
    private record PoolDetail(boolean settlement, VillageTrade trade, OrderRotation.Workshop workshop,
                              long completedBatches, List<OrderStore.Balance> stock, List<OrderStore.Order> openOrders,
                              OrderStore.JournalSummary journal,
                              List<OrderStore.Balance> used, Map<String,Integer> needs, long nextUse, boolean resting) {}
    private record Overview(List<OrderStore.PoolSummary> pools, Set<String> resting) {}
    private static Component clickablePool(String id) {
        return Component.text(id, NamedTextColor.AQUA)
            .clickEvent(ClickEvent.copyToClipboard(id))
            .hoverEvent(HoverEvent.showText(Component.text("Натисни, щоб скопіювати ID фонду")));
    }
    private static String stockSummary(List<OrderStore.Balance> stock) {
        if (stock.isEmpty()) return "порожній";
        var parts = stock.stream().limit(6).map(b -> b.item() + " × " + b.quantity()).toList();
        return String.join(", ", parts) + (stock.size() > 6 ? " … (+" + (stock.size() - 6) + ")" : "");
    }
    private void debug(CommandSender s, String targetPool) {
        admin(s);
        if (targetPool != null) {
            int neededLogs = rotation.carpentry().consumed();
            runRead(s, () -> new PoolDetail(
                store.settlements().contains(targetPool),
                store.villageTrade(targetPool),
                engine.workshop(store, targetPool),
                store.completedBatchCount(targetPool),
                store.wallet(OrderStore.fund(targetPool)),
                store.openOrdersInPool(targetPool),
                store.journalSummary(targetPool),
                store.consumed(targetPool), engine.needs(store, targetPool), engine.nextUse(store, targetPool),
                engine.resting().contains(targetPool)
            ), detail -> {
                String profileTag = detail.trade() == null ? "" : " · профіль: " + detail.trade().name();
                String resolvedName = poolDisplayName(targetPool);
                s.sendMessage(Component.text("Фонд: ", NamedTextColor.GRAY)
                    .append(clickablePool(targetPool))
                    .append(Component.text(" · «" + resolvedName + "»" + (detail.settlement() ? " [село]" : " [фонд]") + profileTag
                        + (detail.resting() ? " · відпочиває" : ""), NamedTextColor.DARK_GRAY)));
                s.sendMessage(Component.text("Запаси: " + stockSummary(detail.stock()), NamedTextColor.GRAY));
                if (!detail.used().isEmpty())
                    s.sendMessage(Component.text("Витрачено за добу: " + stockSummary(detail.used()), NamedTextColor.GRAY));
                if (detail.nextUse() > 0)
                    s.sendMessage(Component.text("Наступні витрати · " + timeLeft(detail.nextUse() - Instant.now().getEpochSecond()) + ": "
                        + stockSummary(detail.needs().entrySet().stream()
                            .map(e -> new OrderStore.Balance(e.getKey(), e.getValue())).toList()), NamedTextColor.GRAY));
                if (detail.workshop() != null) {
                    var w = detail.workshop();
                    String wState = w.batch() != null
                        ? "у роботі (#" + w.batch().id() + ", +" + w.batch().produced() + " дощок через "
                            + timeLeft(w.batch().readyAt() - Instant.now().getEpochSecond()) + ")"
                        : (w.planks() + w.reserved() > 0)
                            ? "готово (вільно: " + w.planks() + ", резерв: " + w.reserved() + ")"
                            : "очікує колод (" + Math.min(neededLogs, w.logs()) + "/" + neededLogs + ")";
                    s.sendMessage(Component.text("Майстерня: " + wState
                        + " · завершено партій: " + detail.completedBatches(), NamedTextColor.AQUA));
                }
                if (project.enabled()) {
                    long est=itemValues.estimate(project.stages());
                    s.sendMessage(Component.text(est<0
                        ? "Кошторис Комори: неповний (немає ціни для " + String.join(", ", itemValues.missing(project.stages())) + ")"
                        : "Кошторис Комори: " + est + " од. (~" + itemValues.emeraldEquivalent(est) + " смарагдів)",
                        NamedTextColor.GRAY));
                }
                s.sendMessage(Component.text("Понад фонд: експедицій " + ventures.expeditions().cards().size()
                    + " · доручень торговця " + ventures.courier().cards().size()
                    + " · прохань старости " + personal.specialItems().size()
                    + " · товарів для своїх " + trustShop.offered(detail.trade(),Items::anvilCost).size()
                    + " · рангів " + store.rules().ranks().size(), NamedTextColor.GRAY));
                if (lighting != null) {
                    var lightOpen = detail.openOrders().stream().filter(o -> o.spec().kind() == Spec.Kind.LIGHT).findFirst().orElse(null);
                    if (lightOpen != null) {
                        s.sendMessage(Component.text("Освітлення: #" + lightOpen.id() + " (" + lightOpen.done() + "/" + lightOpen.spec().goal() + ")",
                            NamedTextColor.YELLOW));
                    }
                }
                var j = detail.journal();
                s.sendMessage(Component.text("Журнал: SINK " + j.sinkItems()
                    + " · витрати " + j.consumedItems()
                    + " · будівництво " + j.projectConsumed()
                    + " · переписи " + j.activeTranscriptions() + "/" + j.readyTranscriptions() + "/" + j.claimedTranscriptions()
                    + " · звірка " + (j.closedOrderDiscrepancies() == 0 ? "OK" : "ПОМИЛКИ (" + j.closedOrderDiscrepancies() + ")"),
                    j.closedOrderDiscrepancies() == 0 ? NamedTextColor.GRAY : NamedTextColor.RED));
                if (detail.openOrders().isEmpty()) {
                    s.sendMessage(Component.text("Відкритих замовлень немає.", NamedTextColor.GRAY));
                } else {
                    for (var o : detail.openOrders()) {
                        s.sendMessage(Component.text("#" + o.id() + " " + o.spec().title()
                            + " (" + o.done() + "/" + o.spec().goal() + ", " + o.spec().kind() + ")", NamedTextColor.YELLOW));
                    }
                }
            });
            return;
        }
        if (s instanceof Player p) {
            var block = p.getTargetBlockExact(5);
            var state = block == null ? null : block.getState();
            if (state instanceof Bell || state instanceof Sign) {
                var tile = (TileState) state;
                boolean marked = tile.getPersistentDataContainer().has(boardKey, PersistentDataType.BYTE);
                String explicit = tile.getPersistentDataContainer().get(boardPoolKey, PersistentDataType.STRING);
                String kind = state instanceof Bell ? "Дзвін" : "Табличка";
                s.sendMessage(Component.text("Блок у прицілі: " + kind + " ("
                    + block.getX() + ", " + block.getY() + ", " + block.getZ() + ")"
                    + (marked ? " · board=1" : ""), NamedTextColor.GOLD));
                if (explicit != null) {
                    s.sendMessage(Component.text("Явна прив’язка: ", NamedTextColor.GRAY).append(clickablePool(explicit)));
                } else {
                    s.sendMessage(Component.text("Явна прив’язка: немає", NamedTextColor.GRAY));
                }
                String effective = explicit;
                if (state instanceof Bell) {
                    var village = VillageFunds.find(block);
                    if (village == null) {
                        s.sendMessage(Component.text("Село: поза межами ванільного села", NamedTextColor.GRAY));
                    } else {
                        s.sendMessage(Component.text("Село: ", NamedTextColor.GRAY)
                            .append(clickablePool(village.pool()))
                            .append(Component.text(" (" + village.type().getKey().getKey() + ", центр "
                                + village.x() + ", " + village.z() + ")", NamedTextColor.DARK_GRAY)));
                        if (!village.legacyPool().equals(village.pool())) {
                            s.sendMessage(Component.text("Старий chunk-ID: ", NamedTextColor.DARK_GRAY)
                                .append(clickablePool(village.legacyPool())));
                        }
                        if (effective == null) effective = village.pool();
                    }
                }
                s.sendMessage(Component.text("Ефективний фонд блока: ", NamedTextColor.GRAY)
                    .append(clickablePool(effective == null ? sharedPool() : effective)));
            } else {
                s.sendMessage(Component.text("Підказка: наведи погляд на дзвін або табличку (до 5 блоків), щоб перевірити прив’язку.", NamedTextColor.DARK_GRAY));
            }
        }
        String shared = sharedPool();
        runRead(s, () -> new Overview(store.poolSummaries(shared),engine.resting()), overview -> {
            var rows = overview.pools();
            if (rows.isEmpty()) {
                s.sendMessage(Component.text("Фондів поки немає.", NamedTextColor.GRAY));
                return;
            }
            s.sendMessage(Component.text("=== Фонди (" + rows.size() + ") ===", NamedTextColor.GOLD));
            for (var r : rows) {
                String tag = r.settlement() ? "[село] " : "[фонд] ";
                String orders = "відкр: " + r.openOrders()
                    + (r.openPersonal() > 0 ? " (перс: " + r.openPersonal() + ")" : "");
                s.sendMessage(Component.text(tag, r.settlement() ? NamedTextColor.GREEN : NamedTextColor.DARK_GRAY)
                    .append(clickablePool(r.pool()))
                    .append(Component.text(" · " + orders + " · " + stockSummary(r.stock())
                        + (overview.resting().contains(r.pool()) ? " · відпочиває" : ""), NamedTextColor.GRAY)));
            }
        });
    }
    private String stageTitle(int stage) {
        return stage>=0 && stage<project.stages().size() ? project.stages().get(stage).title() : String.valueOf(stage+1);
    }
    private record ProjectTarget(String pool,String kind,Project plan) {}
    /** Reads "[ФОНД] [storehouse|bakery]" after the command; without a fund it is the village around the block. */
    private ProjectTarget projectTarget(String[] args,Block block) {
        String kind=Project.STOREHOUSE;
        String poolArg=null;
        if (args.length==2) {
            String a1=args[1].toLowerCase(Locale.ROOT);
            if (a1.equals(Project.STOREHOUSE) || a1.equals(Project.BAKERY)) kind=a1;
            else poolArg=args[1];
        } else if (args.length>=3) {
            poolArg=args[1];
            kind=args[2].toLowerCase(Locale.ROOT);
        }
        if (!kind.equals(Project.STOREHOUSE) && !kind.equals(Project.BAKERY))
            throw new IllegalArgumentException("Невідомий проєкт: "+kind+". Доступно: storehouse, bakery.");
        if (kind.equals(Project.BAKERY) && project.bakery()==null)
            throw new IllegalArgumentException("Пекарня вимкнена в orders.project.bakery.");
        Project plan=kind.equals(Project.BAKERY) ? project.bakery() : project;
        var village=poolArg!=null ? null : VillageFunds.find(block);
        String pool=poolArg!=null ? pool(poolArg) : village==null ? null : village.pool();
        if (pool==null) throw new IllegalArgumentException("Це місце поза селом. Вкажіть фонд: /orders "+args[0]+" ФОНД [storehouse|bakery]");
        if (pool.equals(sharedPool())) throw new IllegalArgumentException("Спільний фонд нічого не будує. Вкажіть фонд села.");
        return new ProjectTarget(pool,kind,plan);
    }
    /** Makes the sign in front of the administrator name the people who build a village's project. */
    private void bindPlaque(CommandSender s,String[] args) {
        admin(s);
        var p=player(s);
        if (!project.enabled()) throw new IllegalArgumentException("Проєкт вимкнено: перевірте orders.project у config.yml.");
        var block=p.getTargetBlockExact(5);
        if (block==null || !(block.getState() instanceof Sign sign)) throw new IllegalArgumentException("Подивіться на табличку в межах п’яти блоків.");
        if (sign.getPersistentDataContainer().has(boardKey,PersistentDataType.BYTE)) throw new IllegalArgumentException("Ця табличка вже є дошкою замовлень.");
        var target=projectTarget(args,block);
        String pool=target.pool(), chosenKind=target.kind();
        var plan=target.plan();
        String place=block.getWorld().getUID()+";"+block.getX()+";"+block.getY()+";"+block.getZ();
        run(s,()->store.bindPlaque(pool,chosenKind,place),known->{
            if (!known) {s.sendMessage("У цього поселення ще немає проєкту «"+plan.title()+"». Спершу відкрийте його дошку.");return;}
            if (!(block.getState() instanceof Sign now)) {s.sendMessage("Табличку прибрали.");return;}
            now.getPersistentDataContainer().set(plaqueKey,PersistentDataType.STRING,pool);
            now.getPersistentDataContainer().set(plaqueKindKey,PersistentDataType.STRING,chosenKind);
            now.update();
            s.sendMessage("Табличку проєкту «"+plan.title()+"» прив’язано до "+pool+". Напис з’явиться за кілька секунд.");
        });
    }
    /** Runs again until the sign shows the current stage, also after a restart. */
    private void writePlaque(OrderStore.Plaque plaque) {
        var at=plaque.place().split(";");
        var world=Bukkit.getWorld(UUID.fromString(at[0]));
        if (world==null || !project.enabled()) return;
        int x=Integer.parseInt(at[1]), y=Integer.parseInt(at[2]), z=Integer.parseInt(at[3]);
        world.getChunkAtAsync(x>>4,z>>4,false).thenAccept(chunk->{
            if (chunk==null || !plugin.isEnabled()) return;
            boolean written=world.getBlockAt(x,y,z).getState() instanceof Sign sign && writePlaque(sign,plaque);
            submit(()->{store.plaqueDone(plaque,written);return null;},unused->{},this::logFailure);
        });
    }
    /** False if this is no longer the plaque: someone may have broken it and put up a sign of their own. */
    private boolean writePlaque(Sign sign,OrderStore.Plaque plaque) {
        var tags=sign.getPersistentDataContainer();
        if (!tags.has(plaqueKey,PersistentDataType.STRING) || tags.has(boardKey,PersistentDataType.BYTE)) return false;
        var site=plaque.site();
        Project plan=Project.BAKERY.equals(site.kind()) && project.bakery()!=null ? project.bakery() : project;
        int people=plaque.contributors().size();
        // Reading a name may need the player's file, so only those that fit are looked up.
        var names=plaque.contributors().stream().limit(site.done() ? 7 : 0).map(who->playerName(who.actor())).toList();
        String stTitle=site.done() || site.stage()>=plan.stages().size() ? "" : plan.stages().get(site.stage()).title();
        var text=Project.formatPlaque(plan.title(),site.stage(),plan.stages().size(),stTitle,site.done(),names,people);
        for (int i=0;i<4;i++) {
            var frontText=text.front().get(i);
            sign.getSide(Side.FRONT).line(i,frontText.isEmpty()?Component.empty()
                :i==0?Component.text(frontText,NamedTextColor.GOLD):Component.text(frontText));
            var backText=text.back().get(i);
            sign.getSide(Side.BACK).line(i,backText.isEmpty()?Component.empty():Component.text(backText));
        }
        sign.setWaxed(true);
        tags.set(plaqueKey,PersistentDataType.STRING,site.pool());
        tags.set(plaqueKindKey,PersistentDataType.STRING,site.kind());
        return sign.update();
    }
    /** Ставить споруди завершених проєктів, щойно їхнє село завантажене. */
    private void placeCompletedProjects(List<OrderStore.Unplaced> unplaced) {
        for (var entry : unplaced) {
            var site=entry.site();
            if (Project.BAKERY.equals(site.kind()) && project.bakery()==null) continue;
            if (building.contains(site.id()) || System.currentTimeMillis()<leaveUntil.getOrDefault(site.id(),0L)) continue;
            var placed=entry.placed();
            if (placed!=null && placed.status().equals("PLACING")) {
                var there=Bukkit.getWorld(placed.world());
                boolean mine=built.contains(site.id());
                if (!mine && there!=null && !ProjectSitePlacer.loaded(there,placed.x(),placed.z(),0)) continue;
                if (mine || there!=null && ProjectSitePlacer.stands(there,placed.x(),placed.y(),placed.z(),site.kind())) {
                    building.add(site.id());
                    submit(()->{store.confirmPlacedSite(site.id());return null;},
                        done->building.remove(site.id()),e->retryBuilding(site,e));
                    continue;
                }
                if (there!=null && project.placeBlocks() && !lostPlots.contains(site.id())) {
                    // Cut short by a crash. The place was good then and may have been the administrator's choice.
                    if (!ProjectSitePlacer.loaded(there,placed.x(),placed.z(),ProjectSitePlacer.SIGHT)) continue;
                    building.add(site.id());
                    withHistory(new Location(there,placed.x(),placed.y(),placed.z()),ProjectSitePlacer.REACH,edited->{
                        if (!ProjectSitePlacer.loaded(there,placed.x(),placed.z(),ProjectSitePlacer.SIGHT)) {building.remove(site.id());return;}
                        var plot=look(there,placed.x(),placed.z(),edited,projectHistory);
                        if (plot.at()!=null && Math.abs(plot.at().getBlockY()-placed.y())<=2) {
                            build(site,false,plot.at(),edited,problem->{},e->retryBuilding(site,e));
                            return;
                        }
                        if (plot.later()!=null) leaveUntil.put(site.id(),System.currentTimeMillis()+60_000);
                        else lostPlots.add(site.id());
                        building.remove(site.id());
                    },e->retryBuilding(site,e));
                    continue;
                }
            }
            if (!project.placeBlocks()) continue;
            var bell=villageBells.get(site.pool());
            if (bell==null) {
                // The fund's key only names a corner of the village, so its middle has to be looked up first.
                var c=BlueMapVillages.decodePool(site.pool());
                var home=c==null ? null : Bukkit.getWorld(c.worldId());
                if (home!=null && !resolvedOrCheckedBells.contains(site.pool())) resolveBellAsync(home,site.pool(),c.minChunkX(),c.minChunkZ());
                else if (withoutBell.add(site.id())) plugin.getLogger().warning("[Orders] Невідомо, де дзвін фонду "+site.pool()
                    +", тому споруду «"+projectTitle(site.kind())+"» не поставлено. "+siteHint(site));
                continue;
            }
            var world=Bukkit.getWorld(bell.world());
            int area=ProjectSitePlacer.SEARCH+ProjectSitePlacer.SIGHT;
            if (world==null || !ProjectSitePlacer.loaded(world,bell.x(),bell.z(),area)) continue;
            building.add(site.id());
            var middle=new Location(world,bell.x(),bell.y(),bell.z());
            withHistory(middle,ProjectSitePlacer.SEARCH+ProjectSitePlacer.REACH,edited->{
                // The players may have left while CoreProtect was being read.
                if (!ProjectSitePlacer.loaded(world,bell.x(),bell.z(),area)) {building.remove(site.id());return;}
                var plot=ProjectSitePlacer.findSafePlotNear(middle,edited,projectHistory);
                if (plot!=null && plot.at()!=null) {build(site,false,plot.at(),edited,problem->{},e->retryBuilding(site,e));return;}
                if (plot!=null) {
                    // Someone stands on the only plot there is.
                    leaveUntil.put(site.id(),System.currentTimeMillis()+60_000);
                    building.remove(site.id());
                    return;
                }
                submit(()->{store.recordPlacedSite(site.id(),world.getName(),bell.x(),bell.y(),bell.z(),"NO_ROOM");return null;},done->{
                    building.remove(site.id());
                    plugin.getLogger().warning("[Orders] У селі "+poolDisplayName(site.pool())+" біля дзвона ("+bell.x()+", "+bell.y()+", "+bell.z()
                        +") немає вільної рівної ділянки під споруду «"+projectTitle(site.kind())+"». "+siteHint(site));
                },e->retryBuilding(site,e));
            },e->retryBuilding(site,e));
        }
    }
    private static String siteHint(OrderStore.Site site) {
        return "Місце можна вказати самому: /orders site "+site.pool()+" "+site.kind();
    }
    private void retryBuilding(OrderStore.Site site,Exception e) {
        logFailure(e);
        leaveUntil.put(site.id(),System.currentTimeMillis()+BUILDING_PAUSE);
        building.remove(site.id());
    }
    private String projectTitle(String kind) {
        var found=project.of(kind);
        return found!=null && found.enabled() ? found.title() : project.title();
    }
    /** ok and error run on the main thread. Without CoreProtect there is no history to go by. */
    private void withHistory(Location center,int radius,Consumer<Set<BlockHistory.Spot>> ok,Consumer<Exception> error) {
        Object api;
        try {api=BlockHistory.connect();}
        catch (IllegalStateException e) {error.accept(e);return;}
        if (api==null) {ok.accept(Set.of());return;}
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin,()->{
            try {var edited=BlockHistory.edited(api,center,radius);main(()->ok.accept(edited));}
            catch (RuntimeException e) {main(()->error.accept(e));}
        });
    }
    /**
     * The record comes before the blocks: if the database fails, nothing is built, rather than one more building every
     * few seconds. By then a player may have put something here, so the plot is checked once more. The record stays
     * PLACING until the world has surely been saved; after a crash a look at the place tells whether to build again.
     * @param second the village has this building and gets one more, so a failure must not make the plugin build again
     * @param ok gets null, or why the plot no longer fits
     */
    private void build(OrderStore.Site site,boolean second,Location plot,Set<BlockHistory.Spot> edited,
                       Consumer<String> ok,Consumer<Exception> error) {
        var world=plot.getWorld();
        int x=plot.getBlockX(), y=plot.getBlockY(), z=plot.getBlockZ();
        if (second) {
            putUp(site,plot);
            ok.accept(null);
            submit(()->{store.recordPlacedSite(site.id(),world.getName(),x,y,z,"PLACING");return null;},done->building.remove(site.id()),error);
            return;
        }
        submit(()->{store.recordPlacedSite(site.id(),world.getName(),x,y,z,"PLACING");return store.projectMaterialMix(site.id());},mix->{
            building.remove(site.id());
            var now=look(world,x,z,edited,projectHistory);
            String problem=plot.equals(now.at()) ? null : now.at()==null ? now.problem() : "рельєф щойно змінився";
            if (problem==null) putUp(site,plot,mix);
            ok.accept(problem);
        },error);
    }
    private static ProjectSitePlacer.Plot look(World world,int x,int z,Set<BlockHistory.Spot> edited,ProjectSiteHistory localHistory) {
        return ProjectSitePlacer.loaded(world,x,z,ProjectSitePlacer.SIGHT)
            ? ProjectSitePlacer.inspect(world,x,z,edited,localHistory) : new ProjectSitePlacer.Plot(null,"ділянку вивантажено");
    }
    private void putUp(OrderStore.Site site,Location plot) {
        putUp(site,plot,Map.of());
    }
    private void putUp(OrderStore.Site site,Location plot,Map<String,Map<String,Long>> mix) {
        ProjectSitePlacer.placeLandmark(plot,site.kind(),mix);
        built.add(site.id());
        leaveUntil.put(site.id(),System.currentTimeMillis()+BUILDING_PAUSE);
        plugin.getLogger().info("[Orders] Розміщено споруду «"+projectTitle(site.kind())+"» у селі "
            +poolDisplayName(site.pool())+" на ("+plot.getBlockX()+", "+plot.getBlockY()+", "+plot.getBlockZ()+")");
    }
    /** PLACING in a place nobody is near counts as standing: better to ask for "force" than to build twice unasked. */
    private boolean stands(OrderStore.Site site,OrderStore.PlacedSite placed) {
        if (placed==null || !List.of("PLACED","PLACING").contains(placed.status())) return false;
        if (placed.status().equals("PLACED") || built.contains(site.id())) return true;
        var world=Bukkit.getWorld(placed.world());
        return world!=null && (!ProjectSitePlacer.loaded(world,placed.x(),placed.z(),0)
            || ProjectSitePlacer.stands(world,placed.x(),placed.y(),placed.z(),site.kind()));
    }
    /** Puts up the building of a finished project where the administrator looks. "force" allows one more, but skips no check. */
    private void placeSite(CommandSender s,String[] args) {
        admin(s);
        var p=player(s);
        if (!project.enabled()) throw new IllegalArgumentException("Проєкт вимкнено: перевірте orders.project у config.yml.");
        boolean again=args.length>1 && args[args.length-1].equalsIgnoreCase("force");
        var block=p.getTargetBlockExact(16);
        if (block==null) throw new IllegalArgumentException("Подивіться на землю в межах шістнадцяти блоків: там буде середина споруди 3×3.");
        var target=projectTarget(again ? Arrays.copyOf(args,args.length-1) : args,block);
        var world=block.getWorld();
        int x=block.getX(), z=block.getZ();
        record Known(OrderStore.Site site,OrderStore.PlacedSite placed) {}
        runRead(s,()->{
            var site=store.project(target.pool(),target.kind());
            return new Known(site,site==null?null:store.placedSite(site.id()));
        },known->{
            var site=known.site();
            if (site==null || !site.done()) {s.sendMessage("Проєкт «"+target.plan().title()+"» цього села ще не завершено.");return;}
            var placed=known.placed();
            boolean second=stands(site,placed);
            if (second && !again) {
                s.sendMessage("Споруду вже поставлено на "+placed.x()+", "+placed.y()+", "+placed.z()
                    +". Щоб поставити ще одну, додайте force. Стару він не прибирає й перевірку ділянки не пропускає.");
                return;
            }
            if (!ProjectSitePlacer.loaded(world,x,z,ProjectSitePlacer.SIGHT)) {s.sendMessage("Підійдіть ближче до ділянки.");return;}
            // Put up a moment ago, after the record was read.
            boolean just=!second && built.contains(site.id());
            if (just || !building.add(site.id())) {s.sendMessage("Цю споруду саме ставлять. Спробуйте за хвилину.");return;}
            withHistory(block.getLocation(),ProjectSitePlacer.REACH,edited->{
                var plot=look(world,x,z,edited,projectHistory);
                String no=plot.at()==null ? plot.problem()
                    : Math.abs(plot.at().getBlockY()-1-block.getY())>2 ? "над цим місцем є інша поверхня, а споруда стає просто неба" : null;
                if (no!=null) {building.remove(site.id());s.sendMessage("Тут будувати не можна: "+no+".");return;}
                build(site,second,plot.at(),edited,problem->s.sendMessage(problem==null
                    ? "Споруду «"+target.plan().title()+"» села "+poolDisplayName(site.pool())+" поставлено на "+x+", "+plot.at().getBlockY()+", "+z+"."
                    : "Тут будувати не можна: "+problem+"."),e->{building.remove(site.id());report(s,e);});
            },e->{
                building.remove(site.id());
                logFailure(e);
                s.sendMessage("CoreProtect не відповів, тож невідомо, чи чіпали гравці це місце. Нічого не збудовано.");
            });
        });
    }
    private static String playerName(String actor) {
        var name=Bukkit.getOfflinePlayer(UUID.fromString(actor)).getName();
        return name==null ? "Мандрівник" : name;
    }
    private record ExplainView(OrderEngine.Reading reading,String priority,
                               OrderStore.Site granary,OrderStore.PlacedSite granaryPlaced,
                               OrderStore.Site bakery,OrderStore.PlacedSite bakeryPlaced) {}
    /** The engine's own account of what it sees in one settlement and why it asks what it asks. */
    private void explain(CommandSender s,String pool) {
        admin(s);
        runRead(s,()->{
            var r=engine.observe(store,pool);
            var g=store.project(pool,Project.STOREHOUSE);
            var b=store.project(pool,Project.BAKERY);
            return new ExplainView(r,store.projectPriority(pool),
                g,g==null?null:store.placedSite(g.id()),
                b,b==null?null:store.placedSite(b.id()));
        },view->{
            var reading=view.reading();
            var moods=String.join(", ",reading.moods().stream().map(VillageLife.Mood::name).toList());
            s.sendMessage(Component.text("Рушій · "+pool,NamedTextColor.GOLD));
            s.sendMessage("Обставини: "+(moods.isEmpty()?"немає":moods));
            s.sendMessage("Працювали тут: "+reading.workers()+" · місць на дошці: "+reading.slots());
            if (view.granary()!=null || view.bakery()!=null) {
                String pr=view.priority()==null?"голосування внесками":view.priority();
                s.sendMessage("Проєкти · пріоритет: "+pr
                    +(view.granary()!=null?" · Комора: "+projectStatusLabel(view.granary(),view.granaryPlaced()):"")
                    +(view.bakery()!=null?" · Пекарня: "+projectStatusLabel(view.bakery(),view.bakeryPlaced()):""));
            }
            for (var seen:reading.candidates())
                s.sendMessage((seen.open()?"● ":"○ ")+seen.candidate().id()+": бракує "+Math.max(0,seen.missing())+" із "+seen.demand()
                    +" · партія "+seen.batchPercent()+"% · ціна "+seen.need().pricePercent()+"%"
                    +(seen.need().urgent()?" · нагально":""));
        });
    }
    private static String projectStatusLabel(OrderStore.Site site,OrderStore.PlacedSite placed) {
        String st=site.done()?"готово":"етап "+(site.stage()+1);
        if (placed!=null) st+=switch (placed.status()) {
            case "PLACED","PLACING" -> " ["+placed.status()+" "+placed.x()+","+placed.y()+","+placed.z()+"]";
            default -> " [немає місця]";
        };
        return st;
    }
    /** The last movements of items into and out of the game, so every batch, copy and fee can be traced. */
    private void journal(CommandSender s,String pool) {
        admin(s);
        long day=Instant.now().getEpochSecond()-86400;
        runRead(s,()->new JournalView(store.burned(pool,day),store.burned(pool,0),store.latestJournal(pool,12)),view->{
            s.sendMessage(Component.text("Журнал "+(pool.isEmpty()?"усіх поселень":pool)+". Смарагдів вилучено за добу: "
                +view.today()+", усього: "+view.total(),NamedTextColor.GOLD));
            if (view.entries().isEmpty()) s.sendMessage(Component.text("Записів ще немає.",NamedTextColor.GRAY));
            for (var entry:view.entries()) {
                String what=switch(entry.kind()) {
                    case TRADE_CARGO -> "Міжсільський рейс";
                    case SINK -> "Вилучено з гри";
                    case CONSUMPTION -> "Витрати громади";
                    case WORKSHOP_DEBIT -> "Майстерня взяла";
                    case WORKSHOP_CREDIT -> "Майстерня зробила";
                    case TRANSCRIPTION_COST -> "Скрипторій взяв";
                    case TRANSCRIPTION_CREDIT -> "Скрипторій видав";
                    case SERVICE_DEBIT -> "Послуга взяла";
                    case SERVICE_CREDIT -> "Послуга видала";
                    case PROJECT_CONSUME -> "Будівництво";
                }+(entry.refId()>0?" #"+entry.refId():"");
                var player=entry.actor().isEmpty()?null:Bukkit.getPlayer(UUID.fromString(entry.actor()));
                String who=entry.actor().isEmpty()?"громада":player==null?entry.actor():player.getName();
                s.sendMessage(Component.text(JOURNAL_TIME.format(Instant.ofEpochSecond(entry.utc()))+" UTC · "+what+" · ",NamedTextColor.GRAY)
                    .append(Items.name(entry.item()).color(NamedTextColor.WHITE))
                    .append(Component.text(entry.delta()>0?" +"+entry.delta():" −"+(-entry.delta()),entry.delta()>0?NamedTextColor.GREEN:NamedTextColor.RED))
                    .append(Component.text(" · "+who+(pool.isEmpty()?" · "+entry.pool():""),NamedTextColor.DARK_GRAY))
                    .hoverEvent(HoverEvent.showText(Component.text("Запис "+entry.id()+": "+entry.reason()))));
            }
        });
    }
    /** Finished rounds of this session and of the earlier ones, numbered as the summary shows them. */
    private Playtest.Summary playtestSummary() throws SQLException {
        var rounds=OrderStore.playtests(plugin.getDataFolder().toPath().resolve("playtests"),Clock.systemUTC());
        rounds.addAll(store.playtests());
        return Playtest.summarize(rounds);
    }
    private void showPlaytestRound(CommandSender s,String title,Playtest round) {
        s.sendMessage(Component.text(title+" · варіант "+round.variant()+" · "
            +(round.over()?"завершено":"триває, минуло "+round.elapsed()+" с з "+Playtest.SECONDS),NamedTextColor.GOLD));
        for (var tester:round.testers()) {
            String row=tester.row(round.variant());
            s.sendMessage(Component.text(row,NamedTextColor.WHITE).clickEvent(ClickEvent.copyToClipboard(row))
                .hoverEvent(HoverEvent.showText(Component.text("Натисни, щоб скопіювати рядок таблиці"))));
        }
        s.sendMessage(Component.text("Дошка / перша здача / закриття · повернення / новий внесок · виконаних потреб / сіл, час у секундах",NamedTextColor.DARK_GRAY));
        s.sendMessage(Component.text("Другий матеріал у тайговому селі: "+(round.other()<0?"ні":"так, "+round.other()+" с")
            +" · партій: "+round.batches()+(round.ready()<0?"":", перша готова на "+round.ready()+" с"),NamedTextColor.AQUA));
    }
    /** Measures a round of docs/ORDER-ALPHA-PLAYTEST.uk.md. The testers are told nothing, so as not to prompt them. */
    private void playtest(CommandSender s,String[] args) {
        admin(s);
        if (args.length==1) {
            runRead(s,store::playtest,round->{
                if (round==null) {s.sendMessage("Раундів ще не було. /orders playtest start <нік> [нік…]");return;}
                showPlaytestRound(s,"Останній раунд",round);
            });
            return;
        }
        if (args.length==2 && args[1].equalsIgnoreCase("summary")) {
            runRead(s,this::playtestSummary,summary->{
                if (summary.rounds().isEmpty()) {s.sendMessage("Завершених раундів ще немає. /orders playtest start <нік> [нік…]");return;}
                s.sendMessage(Component.text("=== Підсумок A/B-плейтесту ("+summary.rounds().size()+") ===",NamedTextColor.GOLD));
                s.sendMessage(Component.text(summary.a().line(),NamedTextColor.WHITE));
                s.sendMessage(Component.text(summary.b().line(),NamedTextColor.WHITE));
                s.sendMessage(Component.text(summary.verdict(),NamedTextColor.AQUA));
                for (int i=0;i<summary.rounds().size();i++) {
                    var r=summary.rounds().get(i);
                    String names=String.join(", ",r.testers().stream().map(Playtest.Tester::name).toList());
                    s.sendMessage(Component.text(i+1+". "+r.variant()+" · "+names+" · сесія "+Playtest.session(summary.rounds(),i)
                        +" · 2-й матеріал: "+(r.other()<0?"ні":"так ("+r.other()+" с)"),NamedTextColor.GRAY));
                }
            });
            return;
        }
        if (args.length==2 && !args[1].equalsIgnoreCase("start")) {
            long number=positive(args[1]);
            runRead(s,this::playtestSummary,summary->{
                if (number>summary.rounds().size()) {s.sendMessage("У підсумку немає раунду "+number+". Номери показує /orders playtest summary");return;}
                showPlaytestRound(s,"Раунд "+number,summary.rounds().get((int)number-1));
            });
            return;
        }
        if (!args[1].equalsIgnoreCase("start") || args.length<3)
            throw new IllegalArgumentException("Новий раунд: /orders playtest start <нік> [нік…]. Звіт: /orders playtest [summary | <номер>]");
        if (rotation.candidates().isEmpty()) throw new IllegalArgumentException("Для порівняння ввімкніть orders.rotation.");
        var testers=new LinkedHashMap<String,String>();
        for (int i=2;i<args.length;i++) {
            var tester=Bukkit.getPlayerExact(args[i]);
            if (tester==null) throw new IllegalArgumentException("Гравця немає на сервері: "+args[i]);
            testers.put(actor(tester),tester.getName());
            // A board opened before the start would hide when this tester first looked at it.
            if (tester.getOpenInventory().getTopInventory().getHolder() instanceof OrdersMenu) tester.closeInventory();
        }
        // Local events, other players and the shared building change the cards on their own.
        var skewing=java.util.stream.Stream.of("life","engine","project").map(part->"orders."+part+".enabled")
            .filter(path->plugin.getConfig().getBoolean(path)).toList();
        String variant=rotation.hasCarpentry(VillageTrade.TAIGA)?"B":"A";
        run(s,()->store.startPlaytest(variant,testers),used->{
            s.sendMessage(Component.text("Почався раунд на "+Playtest.SECONDS/60+" хв · варіант "+variant+" · "
                +String.join(", ",testers.values())+". Звіт: /orders playtest",NamedTextColor.GOLD));
            if (!skewing.isEmpty()) s.sendMessage(Component.text(
                "Увага: для чистого порівняння вимкніть у config.yml: "+String.join(", ",skewing)+".",NamedTextColor.YELLOW));
            if (used) s.sendMessage(Component.text("У базі вже є внески або партії. Для чесного порівняння візьміть свіжу копію знімка.",NamedTextColor.RED));
        });
    }
    private record JournalView(long today,long total,List<OrderStore.JournalEntry> entries) {}
    private static final java.time.format.DateTimeFormatter JOURNAL_TIME=
        java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneOffset.UTC);
    private static Player player(CommandSender s) {
        if(s instanceof Player p) return p;
        throw new IllegalArgumentException("Команда доступна гравцю.");
    }
    @Override public boolean onCommand(CommandSender s,Command command,String alias,String[] args) {
        try {
            String action=args.length==0?"list":args[0].toLowerCase(Locale.ROOT);
            switch(action) {
                case "guide" -> guide(s);
                case "help" -> {
                    s.sendMessage("/orders guide — перше замовлення крок за кроком");
                    s.sendMessage("/orders [list] [фонд] · info <id> · track <id> · submit <кількість> · pickup <кількість>");
                    s.sendMessage("/orders deposit <кількість у руці> · wallet · claim <предмет> <кількість> · recover");
                    s.sendMessage("/orders fund <фонд> <предмет> <кількість> · balance <фонд>");
                    if(s.hasPermission("orders.admin")) s.sendMessage("/orders templates · engine [фонд] · debug [фонд] · journal [фонд] · playtest [start <нік>… | summary | <номер>] · seed <фонд> <предмет> <кількість> · publish <шаблон> <фонд> · cancel <id> · board [фонд] · plaque [фонд] · site [фонд] [storehouse|bakery] [force]");
                }
                case "templates" -> s.sendMessage(String.join(", ",templates.keySet()));
                case "engine" -> explain(s, args.length > 1 ? pool(args[1]) : sharedPool());
                case "debug" -> debug(s, args.length > 1 ? pool(args[1]) : null);
                case "journal" -> journal(s, args.length > 1 ? pool(args[1]) : "");
                case "playtest" -> playtest(s, args);
                case "spark" -> {
                    admin(s);
                    if (spark==null) throw new IllegalArgumentException("Контроль spark вимкнено в config.yml.");
                    if (args.length>1 && args[1].equalsIgnoreCase("again")) {
                        spark.again();
                        s.sendMessage("Попередні спроби забуто, плагін зніме новий запис, щойно збіжаться умови.");
                    } else s.sendMessage(spark.describe());
                }
                case "routes" -> {
                    int threshold=haulConfig.enabled()?haulConfig.establishedThreshold():3;
                    runRead(s,()->store.establishedRoutes(1),list->{
                        if (list.isEmpty()) {
                            s.sendMessage("Торгових шляхів ще не завершено. Заверши перевезення DELIVER між двома селами.");
                            return;
                        }
                        s.sendMessage("Міжсільські маршрути (налагоджений від "+threshold+" рейсів):");
                        for (var r:list) {
                            String status=r.established(threshold)?"★ Налагоджений":"У процесі";
                            s.sendMessage("• "+r.pairKey().replace("|"," ↔ ")+": "+r.completed()+" рейсів · "+status);
                        }
                    });
                }
                case "milestone" -> {
                    String key=endgameConfig.milestoneKey();
                    if (args.length>1 && args[1].equalsIgnoreCase("dragon")) {
                        admin(s);
                        String who=s.getName();
                        submit(()->store.unlockMilestone(key,who),unlocked->{
                            if (unlocked) s.sendMessage("Рубіж «"+key+"» розблоковано! Картки III–IV рівнів і нові проєкти відкрито.");
                            else s.sendMessage("Рубіж «"+key+"» уже був розблокований раніше.");
                        },e->report(s,e));
                    } else {
                        runRead(s,()->store.milestone(key),ms->{
                            if (ms==null) s.sendMessage("Рубіж «"+key+"» ще не досягнуто (переможи Дракона Краю або /orders milestone dragon).");
                            else s.sendMessage("Рубіж «"+key+"» розблоковано (гравець: "+(ms.unlockedBy().isBlank()?"невідомо":ms.unlockedBy())+").");
                        });
                    }
                }
                case "list" -> {
                    var p=player(s);String wanted=args.length>1?pool(args[1]):null;
                    list(p,0,wanted);
                }
                case "info","track" -> {
                    long id=positive(arg(args,1));
                    if(action.equals("info")) runRead(s,()->store.order(id),o->describe(o).forEach(s::sendMessage));
                    else track(player(s),id);
                }
                case "plaque" -> bindPlaque(s,args);
                case "site", "project-site" -> placeSite(s,args);
                case "board" -> {
                    admin(s);var p=player(s);
                    String targetPool=args.length>1?pool(args[1]):null;
                    var block=p.getTargetBlockExact(5);
                    var state=block==null?null:block.getState();
                    if (!(state instanceof Sign) && !(state instanceof Bell))
                        throw new IllegalArgumentException("Подивіться на табличку або дзвін у межах п’яти блоків.");
                    var tile=(TileState)state;
                    if (tile.getPersistentDataContainer().has(plaqueKey,PersistentDataType.STRING))
                        throw new IllegalArgumentException("Ця табличка показує проєкт. Поставте для дошки іншу.");
                    tile.getPersistentDataContainer().set(boardKey,PersistentDataType.BYTE,(byte)1);
                    if (targetPool==null) tile.getPersistentDataContainer().remove(boardPoolKey);
                    else tile.getPersistentDataContainer().set(boardPoolKey,PersistentDataType.STRING,targetPool);
                    if (!tile.update()) throw new IllegalArgumentException("Блок дошки змінився.");
                    if (state instanceof Bell) bellPools.remove(block.getLocation());
                    // A bell elsewhere may open this village too, but the golem and the buildings belong at the village's own bell.
                    boolean isBellVillage=state instanceof Bell && targetPool!=null && VillageFunds.owns(targetPool,VillageFunds.find(block));
                    var bellPos=isBellVillage
                        ? new OrderStore.BellPos(block.getWorld().getName(),block.getX(),block.getY(),block.getZ()) : null;
                    String boundBiome=isBellVillage
                        ? BiomeNames.normalizeKey(block.getWorld().getBiome(block.getX(),block.getY(),block.getZ()).getKey().toString()) : null;
                    if (targetPool==null) s.sendMessage("Явну прив’язку до фонду знято.");
                    else run(s,()->{
                        store.registerSettlement(targetPool);
                        if (bellPos!=null) {
                            store.saveVillageBell(targetPool,bellPos.world(),bellPos.x(),bellPos.y(),bellPos.z(),true);
                            villageBells.put(targetPool,bellPos);
                        }
                        if (boundBiome!=null && !boundBiome.isBlank()) {
                            store.saveVillageBiome(targetPool,boundBiome,true);
                            villageBiomes.put(targetPool,boundBiome);
                        }
                        refreshOrders();
                        return BlueMapVillages.decodePool(targetPool)!=null && store.villageTrade(targetPool)==null;
                    },closed->s.sendMessage("Дошку поселення "+targetPool+" прив’язано."
                        +(closed ? " Село ще не відкрите: присядь і натисни на його дзвін." : "")));
                }
                case "seed" -> {
                    admin(s);String targetPool=pool(arg(args,1)),item=Templates.material(arg(args,2)).name();
                    int n=positive(arg(args,3));
                    run(s,()->{
                        store.seed(targetPool,item,n);
                        if (targetPool.equals(rotation.pool()) || store.settlements().contains(targetPool))
                            engine.refill(store,targetPool);
                        return n;
                    },v->s.sendMessage("Фонд "+targetPool+" поповнено: "+item+" × "+v));
                }
                case "wallet","balance" -> {
                    String owner=action.equals("wallet")?actor(player(s)):OrderStore.fund(pool(arg(args,1)));
                    runRead(s,()->store.wallet(owner),rows->{
                        if (rows.isEmpty()) {s.sendMessage("Рахунок порожній.");return;}
                        rows.forEach(row->s.sendMessage(Items.count(row.item(),row.quantity())));
                    });
                }
                case "deposit" -> {
                    var p=player(s); int n=positive(arg(args,1));
                    transfer(p,p.getInventory().getItemInMainHand().getType(),n);
                }
                case "claim" -> {
                    var item=Templates.material(arg(args,1));
                    if (item==Material.ENCHANTED_BOOK) throw new IllegalArgumentException("Книги забирають у меню: дошка → «Мій рахунок».");
                    transfer(player(s),item,-positive(arg(args,2)));
                }
                case "recover" -> recover(player(s));
                case "fund" -> {
                    String from=actor(player(s)),pool=pool(arg(args,1)),item=Templates.material(arg(args,2)).name();
                    int n=positive(arg(args,3));
                    run(s,()->{store.fund(from,pool,item,n,engine.storageLimit(store,pool,item));return n;},v->s.sendMessage("Внесено до фонду: "+v));
                }
                case "publish" -> {
                    admin(s);var spec=templates.get(arg(args,1));String pool=pool(arg(args,2));
                    if(spec==null) throw new IllegalArgumentException("Невідомий шаблон. /orders templates");
                    run(s,()->engine.publish(store,pool,spec),id->s.sendMessage("Опубліковано замовлення #"+id));
                }
                case "cancel" -> {
                    admin(s);long id=positive(arg(args,1));
                    run(s,()->{store.cancel(id);return id;},v->s.sendMessage("Замовлення закрито, фонд розподілено."));
                }
                case "submit","pickup" -> manual(player(s),action,positive(arg(args,1)));
                default -> s.sendMessage("/orders help");
            }
        } catch(IllegalArgumentException e) {report(s,e);}
        return true;
    }

    private static final List<String> COMMON_ITEMS = List.of(
        "IRON_INGOT", "EMERALD", "COBBLESTONE", "OAK_LOG", "WHEAT", "STONE", "DIAMOND", "GOLD_INGOT", "COAL");
    @Override public List<String> onTabComplete(CommandSender s, Command command, String alias, String[] args) {
        if (args.length == 1) {
            var list = new ArrayList<>(List.of("guide", "help", "list", "info", "track", "submit", "pickup",
                "deposit", "wallet", "claim", "recover", "fund", "balance", "routes", "milestone"));
            if (s.hasPermission("orders.admin")) {
                list.addAll(List.of("templates", "engine", "debug", "journal", "playtest", "spark", "seed", "publish", "cancel", "board", "plaque", "site"));
            }
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return list.stream().filter(x -> x.startsWith(prefix)).toList();
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if ("milestone".equals(sub) && args.length == 2 && s.hasPermission("orders.admin")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return List.of("dragon").stream().filter(x -> x.startsWith(prefix)).toList();
        }
        // null lets the server suggest player names.
        if ("playtest".equals(sub)) {
            if (!s.hasPermission("orders.admin")) return List.of();
            if (args.length == 2) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                return List.of("start", "summary").stream().filter(x -> x.startsWith(prefix)).toList();
            }
            return null;
        }
        if (args.length == 2) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            if (List.of("list", "balance", "fund", "engine", "debug", "journal", "seed", "board", "plaque", "site").contains(sub)) {
                return knownPools.stream().filter(x -> x.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
            }
            if ("project-site".equals(sub) && s.hasPermission("orders.admin")) {
                return knownPools.stream().filter(x -> x.startsWith(prefix)).toList();
            }
            if ("publish".equals(sub) && s.hasPermission("orders.admin")) {
                return templates.keySet().stream().filter(x -> x.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
            }
            return List.of();
        }
        if (args.length == 3) {
            String prefix = args[2].toLowerCase(Locale.ROOT);
            if (List.of("plaque","site","project-site").contains(sub) && s.hasPermission("orders.admin")) {
                return List.of(Project.STOREHOUSE,Project.BAKERY).stream().filter(x -> x.startsWith(prefix)).toList();
            }
            if ("publish".equals(sub) && s.hasPermission("orders.admin")) {
                return knownPools.stream().filter(x -> x.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
            }
            if ("seed".equals(sub) && s.hasPermission("orders.admin") || "fund".equals(sub)) {
                return COMMON_ITEMS.stream().filter(x -> x.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
            }
        }
        return List.of();
    }

    private void track(Player p,long id) {
        runRead(p,()->store.order(id),o->{
            if(!p.isOnline())return;
            if(!open(o)){p.sendMessage("Замовлення закрите.");return;}
            select(p,o);
            if (o.spec().itemSubmission()) p.sendMessage("Предмет у руку → присядь і двічі клікни дошку.");
            else if (o.spec().kind()==Spec.Kind.DELIVER) p.sendMessage("Іди за стрілкою. На місці присядь і клікни.");
            survey(p);
        });
    }
    private void select(Player p, OrderStore.Order order) {
        var uuid=p.getUniqueId();
        var before=tracking.put(uuid,order);
        if (before==null || before.id()!=order.id()) {
            if (order.spec().kind()==Spec.Kind.EXPLORE) {
                var start=p.getLocation();
                surveyStart.put(uuid,start);
                walked.remove(uuid);
                saveSurveyState(p,order.id(),start,false);
                p.sendMessage("Дослідження зарахується щонайменше за "+plugin.getConfig().getInt("orders.explore.min-distance")+" блоків звідси.");
            } else {
                surveyStart.remove(uuid);
                walked.remove(uuid);
                p.getPersistentDataContainer().remove(surveyKey);
            }
            if (order.spec().kind()==Spec.Kind.LIGHT) {
                var area=Templates.Point.read(order.spec().destination());
                p.sendMessage("Став смолоскипи або ліхтарі на вулицях села в радіусі "+area.radius()
                    +" бл. від дзвона"+(lighting!=null?" (крок ≥ "+lighting.spacing()+" бл.).":"."));
            }
            if (order.spec().kind()==Spec.Kind.DELIVER) {
                String actor=actor(p);
                submitRead(()->store.carried(order.id(),actor),c->{
                    var cur=tracking.get(uuid);
                    if (p.isOnline() && cur!=null && cur.id()==order.id()) carried.put(uuid,c);
                },this::logFailure);
            } else {
                carried.remove(uuid);
            }
            String instead=before!=null && open(before) ? " замість #"+before.id() : "";
            p.sendMessage("Обрано: "+order.spec().title()+instead+".");
        }
        p.getPersistentDataContainer().set(selected,PersistentDataType.LONG,order.id());
    }
    private void manual(Player p,String action,int n) { manual(p,tracking.get(p.getUniqueId()),action,n); }
    private void manual(Player p,OrderStore.Order o,String action,int n) {
        if(o==null || !open(o)) throw new IllegalArgumentException("Обери відкрите замовлення на дошці.");
        var kind=o.spec().kind(); boolean pickup=action.equals("pickup");
        if(kind==Spec.Kind.DELIVER) {
            var point=Templates.Point.read(pickup?o.spec().origin():o.spec().destination());
            if(!point.contains(p.getLocation())) throw new IllegalArgumentException("Потрібна точка: "+point.label());
        } else if(pickup || !o.spec().itemSubmission()) throw new IllegalArgumentException("Ця дія недоступна для обраного типу.");
        else requireHere(p,o.pool());
        String actor=actor(p);
        if(pickup) run(p,()->{store.pickup(o.id(),actor,n);return n;},v->{
            carried.merge(p.getUniqueId(),v,Integer::sum);
            if (haulConfig.enabled() && haulConfig.balesEnabled() && kind==Spec.Kind.DELIVER) {
                int remaining=v;
                while (remaining>0) {
                    int chunk=Math.min(haulConfig.baleSize(),remaining);
                    var bale=Items.cargoBale(o.id(),o.spec().itemKey(),chunk,o.spec().title());
                    var left=p.getInventory().addItem(bale);
                    for (var drop:left.values()) p.getWorld().dropItemNaturally(p.getLocation(),drop);
                    remaining-=chunk;
                }
                p.sendMessage("Завантажено: "+v+" ("+haulConfig.baleCount(v)+" тюк(ів) вантажу · не складаються).");
            } else {
                p.sendMessage("Завантажено: "+v);
            }
        });
        else run(p,()->give(o.id(),actor,kind,n),given->{
            if (haulConfig.enabled() && haulConfig.balesEnabled() && kind==Spec.Kind.DELIVER && given.amount()>0) {
                consumeCargoBales(p,o.id(),given.amount());
            }
            announce(p,given);
        });
    }
    /** Removes matching unstackable cargo bales from player's inventory up to {@code deliveredUnits}; legacy deliveries without bales pass smoothly. */
    private static void consumeCargoBales(Player p,long orderId,int deliveredUnits) {
        if (deliveredUnits<=0) return;
        int left=deliveredUnits;
        var inv=p.getInventory();
        for (int i=0;i<inv.getSize() && left>0;i++) {
            var stack=inv.getItem(i);
            var bale=Items.readBale(stack);
            if (bale==null || bale.orderId()!=orderId) continue;
            if (bale.units()<=left) {
                inv.setItem(i,null);
                left-=bale.units();
            } else {
                inv.setItem(i,Items.cargoBale(orderId,bale.itemKey(),bale.units()-left,""));
                left=0;
            }
        }
    }
    private static boolean at(Player p,String point) {
        return Templates.Point.read(point).contains(p.getLocation());
    }

    private boolean villageHasSmiths(Block bell,VillageFunds.Village village) {
        int required=regionalEconomy.smithsForForge();
        if (required<1 || VillageFunds.trade(village)!=VillageTrade.PLAINS
            || regionalEconomy.overrides().containsKey(village.pool())) return false;
        return bell.getWorld().getNearbyEntitiesByType(Villager.class,bell.getLocation(),32).stream()
            .filter(v->v.isAdult() && village.bounds().contains(v.getLocation().toVector()))
            .filter(v->v.getProfession()==Villager.Profession.ARMORER
                || v.getProfession()==Villager.Profession.TOOLSMITH || v.getProfession()==Villager.Profession.WEAPONSMITH)
            .filter(v->{
                var site=v.getMemory(org.bukkit.entity.memory.MemoryKey.JOB_SITE);
                return site!=null && site.getWorld().equals(bell.getWorld()) && village.bounds().contains(site.toVector());
            }).limit(required).count()>=required;
    }
    /** The one delivery action: load at the start, hand over at the end, otherwise just lead there. */
    private void haul(Player p,OrderStore.Order order) {
        select(p,order);
        if (at(p,order.spec().destination())) unload(p,order);
        else if (at(p,order.spec().origin())) load(p,order);
        else lead(p);
    }
    /** Takes what is missing from the hand, then loads everything that fits. */
    private void load(Player p,OrderStore.Order order) {
        var item=Templates.material(order.spec().itemKey());
        String actor=actor(p);
        run(p,()->{
            var current=store.order(order.id());
            if (!open(current)) return new int[]{0,0,0,0};
            return new int[]{store.loadable(current,actor),store.available(current,actor,true),
                store.deliveryMode(current.id()),store.deliveryAllowance(current.pool(),actor)};
        },room->{
            if (!p.isOnline()) return;
            if (room[0]<1) {
                p.sendMessage(room[3]<1
                    ? "У поселенні призначення на сьогодні вичерпано добовий ліміт здачі."
                    : "Більше вантажити нема куди.");
                return;
            }
            var hand=p.getInventory().getItemInMainHand();
            int missing=room[0]-room[1];
            if (room[2]==0 && missing>0 && hand.isSimilar(new ItemStack(item))) {
                try {transfer(p,item,Math.min(hand.getAmount(),missing),()->pickupAll(p,order));}
                catch (IllegalArgumentException error) {report(p,error);}
            } else pickupAll(p,order);
        });
    }
    private void pickupAll(Player p,OrderStore.Order order) {
        String actor=actor(p);
        run(p,()->{
            int n=store.available(store.order(order.id()),actor,true);
            if (n>0) store.pickup(order.id(),actor,n);
            return n;
        },n->{
            var item=Templates.material(order.spec().itemKey());
            if (n<1) p.sendMessage("Зараз немає доступного вантажу.");
            else {
                carried.merge(p.getUniqueId(),n,Integer::sum);
                p.sendMessage(Component.text("Завантажено: ").append(itemCount(item,n)));
            }
        });
    }
    private void unload(Player p,OrderStore.Order order) {
        String actor=actor(p);
        run(p,()->{
            var current=store.order(order.id());
            int n=open(current)?store.available(current,actor,false):0;
            return n>0 ? give(order.id(),actor,Spec.Kind.DELIVER,n) : new Given(0,0,current,null);
        },given->{
            if (given.amount()<1) {p.sendMessage("Здавати нічого: вантажу немає або вичерпано добовий ліміт.");return;}
            carried.computeIfPresent(p.getUniqueId(),(uuid,n)->n>given.amount()?n-given.amount():null);
            announce(p,given);
        });
    }
    /** From the hand if it holds the wanted item, otherwise from the account. */
    private void deliverItems(Player p,OrderStore.Order order) {
        requireHere(p,order.pool());
        var item=Templates.material(order.spec().itemKey());
        if (p.getInventory().getItemInMainHand().isSimilar(new ItemStack(item))) {handIn(p,order);return;}
        String actor=actor(p);
        run(p,()->{
            var current=store.order(order.id());
            int n=open(current)?store.available(current,actor,false):0;
            return n>0 ? give(order.id(),actor,current.spec().kind(),n) : new Given(0,0,current,null);
        },given->{
            if (given.amount()<1) p.sendMessage(Component.text("Візьми в руку: ").append(itemName(item)));
            else announce(p,given);
        });
    }
    private record Lead(OrderStore.Order order,int cargo) {}
    /** Action bar of a tracked delivery: where to go, or what a click does here. */
    private void lead(Player p) {
        var uuid=p.getUniqueId();var tracked=tracking.get(uuid);
        if (tracked==null || !open(tracked) || tracked.spec().kind()!=Spec.Kind.DELIVER) return;
        String actor=actor(p);
        submitRead(()->new Lead(store.order(tracked.id()),store.carried(tracked.id(),actor)),lead->{
            var now=tracking.get(uuid);
            if (!p.isOnline() || now==null || now.id()!=lead.order().id()) return;
            if (!open(lead.order())) {tracking.remove(uuid);carried.remove(uuid);return;}
            carried.put(uuid,lead.cargo());
            var spec=lead.order().spec();
            var point=Templates.Point.read(lead.cargo()>0?spec.destination():spec.origin());
            if (point.contains(p.getLocation())) {
                p.sendActionBar(Component.text(lead.cargo()>0?"Присядь + клік: здати":"Присядь + клік: завантажити",NamedTextColor.GREEN));
                return;
            }
            var what=itemName(Templates.material(spec.itemKey()));
            if (lead.cargo()>0) what=what.append(Component.text(" × "+lead.cargo()));
            p.sendActionBar(what.append(Component.text("  "+point.heading(p.getLocation()),NamedTextColor.YELLOW)));
        },this::logFailure);
    }
    private void activity(Player p,Spec.Kind kind,String target,int n) {
        var o=tracking.get(p.getUniqueId());
        if(o==null || !open(o) || o.spec().kind()!=kind || !o.spec().target().equals(target) || n<=0)return;
        String actor=actor(p);
        submit(()->give(o.id(),actor,kind,n),given->{if(p.isOnline() && given.amount()>0)announce(p,given);},e->{
            if(e instanceof IllegalArgumentException)tracking.remove(p.getUniqueId(),o); else report(p,e);
        });
    }
    private void survey(Player p) {
        var uuid=p.getUniqueId();var o=tracking.get(uuid);
        if(o==null || !open(o) || o.spec().kind()!=Spec.Kind.EXPLORE || surveying.contains(uuid))return;
        var s=o.spec();var loc=p.getLocation();
        // A visit counts only after a walk from where the order was taken.
        if(!walkedFarEnough(p,uuid,loc))return;
        boolean matches=s.destination().isEmpty()?loc.getBlock().getBiome().getKey().toString().equals(s.target()):
            Templates.Point.read(s.destination()).contains(loc);
        if(!matches)return;
        surveying.add(uuid);
        submit(()->give(o.id(),uuid.toString(),Spec.Kind.EXPLORE,1),given->{
            surveying.remove(uuid);tracking.remove(uuid,o);surveyStart.remove(uuid);walked.remove(uuid);
            p.getPersistentDataContainer().remove(surveyKey);
            if(p.isOnline() && given.amount()>0)announce(p,given);
        },e->{surveying.remove(uuid);if(e instanceof IllegalArgumentException){tracking.remove(uuid,o);p.getPersistentDataContainer().remove(surveyKey);}else report(p,e);});
    }
    /** Once true it stays true, so a target near the starting point still counts on the way back. */
    private boolean walkedFarEnough(Player p,UUID uuid,Location here) {
        if (walked.contains(uuid)) return true;
        var from=surveyStart.computeIfAbsent(uuid,key->{
            var o=tracking.get(uuid);
            if (o!=null && o.spec().kind()==Spec.Kind.EXPLORE) saveSurveyState(p,o.id(),here,false);
            return here;
        });
        int walk=plugin.getConfig().getInt("orders.explore.min-distance");
        if (from.getWorld()==null || here.getWorld()==null) return false;
        if (!OrderStore.hasWalkedEnough(from.getWorld().getName(),from.getX(),from.getY(),from.getZ(),
                here.getWorld().getName(),here.getX(),here.getY(),here.getZ(),walk)) return false;
        walked.add(uuid);
        var o=tracking.get(uuid);
        if (o!=null && o.spec().kind()==Spec.Kind.EXPLORE) saveSurveyState(p,o.id(),from,true);
        return true;
    }
    /** Cargo is at risk on the road: dying spills it where the carrier fell. */
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void death(PlayerDeathEvent e){
        var p=e.getEntity();var where=p.getLocation();String actor=actor(p);
        carried.remove(p.getUniqueId());
        submit(()->store.takeCargo(actor,false),loads->{
            if (loads.isEmpty()) return;
            for (var load:loads) {
                if (load.village()) continue;
                var item=Templates.material(load.item());
                for (int left=load.n();left>0;left-=item.getMaxStackSize())
                    where.getWorld().dropItemNaturally(where,new ItemStack(item,Math.min(left,item.getMaxStackSize())));
            }
            if (loads.stream().anyMatch(OrderStore.Load::village)) p.sendMessage("Сільський вантаж знову доступний на старті.");
            if (loads.stream().anyMatch(load->!load.village())) p.sendMessage("Власний вантаж розсипався там, де ти загинув.");
        },this::logFailure);
    }
    /** A shortcut ends the haul; the goods go back to the account. */
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void teleport(PlayerTeleportEvent e){
        var to=e.getTo();
        boolean sameWorld=to!=null && e.getFrom().getWorld()!=null && e.getFrom().getWorld().equals(to.getWorld());
        double distSq=sameWorld ? e.getFrom().distanceSquared(to) : Double.MAX_VALUE;
        if (!OrderStore.breaksHaul(e.getCause().name(),sameWorld,distSq)) return;
        var p=e.getPlayer();var uuid=p.getUniqueId();String actor=actor(p);
        carried.remove(uuid);
        var active=tracking.get(uuid);
        if (active!=null && active.spec().kind()==Spec.Kind.EXPLORE && !walked.contains(uuid) && to!=null) {
            surveyStart.put(uuid,to);
            saveSurveyState(p,active.id(),to,false);
        }
        submit(()->store.takeCargo(actor,true),loads->{
            if (!loads.isEmpty()) p.sendMessage("Перевезення перервано телепортацією. Сільський вантаж доступний на старті, власний — на рахунку.");
        },this::logFailure);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void worldChange(PlayerChangedWorldEvent e){
        var p=e.getPlayer();String actor=actor(p);
        carried.remove(p.getUniqueId());
        submit(()->store.takeCargo(actor,true),loads->{
            if (!loads.isEmpty()) p.sendMessage("Перевезення перервано зміною світу. Сільський вантаж доступний на старті, власний — на рахунку.");
        },this::logFailure);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void hunt(EntityDeathEvent e){
        if (e.getEntity() instanceof org.bukkit.entity.EnderDragon) {
            var killer=e.getEntity().getKiller();
            String who=killer!=null?killer.getName():"";
            String key=endgameConfig.milestoneKey();
            submit(()->store.unlockMilestone(key,who),unlocked->{
                if (unlocked) {
                    plugin.getServer().broadcast(Component.text("★ Дракона Краю переможено! У селах відкрито контракти III–IV рівнів та нові проєкти.",NamedTextColor.GOLD));
                }
            },this::logFailure);
        }
        if (watchGolemKey!=null && e.getEntity() instanceof IronGolem golem) {
            String pool=golem.getPersistentDataContainer().get(watchGolemKey,PersistentDataType.STRING);
            if (pool!=null && !pool.isBlank()) {
                e.getDrops().clear();
                e.setDroppedExp(0);
                watchGolemRespawnAfter.put(pool,Instant.now().getEpochSecond()+WatchGuard.RESPAWN_COOLDOWN_SECONDS);
                return;
            }
        }
        var p=e.getEntity().getKiller();if(p!=null)activity(p,Spec.Kind.HUNT,e.getEntityType().name(),1);
    }
    @EventHandler(priority=EventPriority.MONITOR) public void dragonAdvancement(org.bukkit.event.player.PlayerAdvancementDoneEvent e) {
        if (!"minecraft:end/kill_dragon".equals(e.getAdvancement().getKey().toString())) return;
        String who=e.getPlayer().getName();
        String key=endgameConfig.milestoneKey();
        submit(()->store.unlockMilestone(key,who),unlocked->{
            if (unlocked) {
                plugin.getServer().broadcast(Component.text("★ Дракона Краю переможено! У селах відкрито контракти III–IV рівнів та нові проєкти.",NamedTextColor.GOLD));
            }
        },this::logFailure);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void fish(PlayerFishEvent e){
        if(e.getState()==PlayerFishEvent.State.CAUGHT_FISH && e.getCaught() instanceof Item item)
            activity(e.getPlayer(),Spec.Kind.FISH,item.getItemStack().getType().name(),item.getItemStack().getAmount());
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void move(PlayerMoveEvent e){
        if(e.hasChangedBlock() && tracking.containsKey(e.getPlayer().getUniqueId())) {
            if(tracking.get(e.getPlayer().getUniqueId()).spec().kind()==Spec.Kind.EXPLORE) {
                walkedFarEnough(e.getPlayer(),e.getPlayer().getUniqueId(),e.getTo());
                surveyAtDestination(e);
            }
        }
    }
    private void surveyAtDestination(PlayerMoveEvent e) {
        // Location becomes authoritative after movement (including teleports).
        var p=e.getPlayer();var o=tracking.get(p.getUniqueId());
        var dest=e.getTo();
        if(dest==null)return;
        var s=o.spec();
        if(s.destination().isEmpty()?dest.getBlock().getBiome().getKey().toString().equals(s.target()):Templates.Point.read(s.destination()).contains(dest))
            main(()->{if(p.isOnline())survey(p);});
    }
    /** A village that fought off a raid, or lost to it, has other needs for a while. */
    @EventHandler(priority=EventPriority.MONITOR) public void raidOver(RaidFinishEvent e){
        var life=rotation.life();
        if (!life.enabled() || life.raid()==null) return;
        var village=VillageFunds.find(e.getRaid().getLocation().getBlock());
        if (village==null) return;
        submit(()->{
            // Only villages whose board has been opened have a fund to talk about.
            if (!store.isSettlement(village.pool())) return false;
            engine.afterRaid(store,village.pool());
            return true;
        },known->{
            if (!known || life.raid().line().isEmpty()) return;
            for (var p:e.getWinners()) p.sendMessage(Component.text("Староста: «"+life.raid().line()+"»",NamedTextColor.GOLD));
        },this::logFailure);
    }
    @EventHandler public void join(PlayerJoinEvent e){restore(e.getPlayer());}
    @EventHandler public void quit(PlayerQuitEvent e){
        hinted.remove(e.getPlayer().getUniqueId());
        merchantBoards.remove(e.getPlayer().getUniqueId());
        var id=e.getPlayer().getUniqueId();tracking.remove(id);failedSaves.remove(id);pending.remove(id);surveyStart.remove(id);walked.remove(id);carried.remove(id);
    }

    private List<Component> describe(OrderStore.Order o) {
        var s=o.spec();var lines=new ArrayList<Component>();
        lines.add(line(s.title(),NamedTextColor.WHITE));
        if (s.kind()==Spec.Kind.CRAFT) lines.add(line("Постачання виробів",NamedTextColor.GRAY));
        if (s.team()) lines.add(line("Командна доставка · щонайменше двоє",NamedTextColor.AQUA));
        var target=targetName(s);
        var progress=line(o.done()+"/"+s.goal(),NamedTextColor.GRAY);
        lines.add(target==null?progress:progress.append(Component.text(" · ")).append(target));
        tierLine(s).ifPresent(lines::add);
        if (o.urgent()) lines.add(line("Нагальна потреба",NamedTextColor.RED));
        if (!s.reason().isEmpty()) lines.add(line(s.reason(),NamedTextColor.AQUA));
        boolean partly=o.state().equals("OPEN") && o.done()>0;
        long reward=partly?s.amount()-(long)s.amount()*o.done()/s.goal():s.amount();
        lines.add(line("+"+reward+" × ",NamedTextColor.GOLD)
            .append(Component.translatable(Templates.material(s.reward()).translationKey())));
        if (s.kind()==Spec.Kind.DELIVER) {
            var a=Templates.Point.read(s.origin());var b=Templates.Point.read(s.destination());
            lines.add(line("Звідки: "+a.x()+", "+a.y()+", "+a.z(),NamedTextColor.GRAY));
            lines.add(line("Куди: "+b.x()+", "+b.y()+", "+b.z(),NamedTextColor.GRAY));
            lines.add(line("Дорога: "+Math.round(Math.hypot(a.x()-b.x(),a.z()-b.z()))+" бл",NamedTextColor.GRAY));
            lines.add(line("Вантаж обліковується в накладній",NamedTextColor.GRAY));
        } else if (s.kind()==Spec.Kind.LIGHT && !s.destination().isEmpty()) {
            var a=Templates.Point.read(s.destination());
            lines.add(line("Радіус біля дзвона: "+a.radius()+" бл."
                +(lighting!=null?" · крок ≥ "+lighting.spacing()+" бл.":""),NamedTextColor.GRAY));
        } else if (!s.destination().isEmpty())
            lines.add(line("Куди: "+Templates.Point.read(s.destination()).label(),NamedTextColor.GRAY));
        lines.add(o.state().equals("OPEN")
            ? line("⌛ "+timeLeft(o.end()-Instant.now().getEpochSecond()),NamedTextColor.GRAY)
            : line(switch(o.state()){
                case "COMPLETED" -> "Виконано повністю";
                case "EXPIRED" -> "Строк минув";
                case "CANCELLED" -> "Скасовано";
                default -> o.state();
            },NamedTextColor.RED));
        return lines;
    }
    /** Only what is not found near home says how far it is. */
    private Optional<Component> tierLine(Spec spec) {
        var tier=spec.itemSubmission()?ventures.tier(spec.itemKey()):Ventures.Tier.LOCAL;
        return tier==Ventures.Tier.LOCAL ? Optional.empty() : Optional.of(line(tier.label(),NamedTextColor.GOLD));
    }
    /** What finishing a request brings besides the reward on the card. */
    private static List<Component> bonusLines(OrderStore.Terms terms) {
        var lines=new ArrayList<Component>(2);
        if (!terms.bonus().isEmpty()) lines.add(line("+ ",NamedTextColor.GOLD).append(Items.name(terms.bonus())));
        if (terms.reputation()>0) lines.add(line("+"+terms.reputation()+" репутації за виконання",NamedTextColor.GREEN));
        return lines;
    }
    static String timeLeft(long seconds) {
        return OrderRotation.formatDuration(seconds);
    }
    private static Component line(String text,NamedTextColor color) {
        // Item lore is purple italic by default.
        return Component.text(text,color).decoration(TextDecoration.ITALIC,false);
    }
    /** Name in the player's client language; a route or a place has no single item to name. */
    private static Component targetName(Spec s) {
        if(s.itemSubmission() || s.kind()==Spec.Kind.DELIVER || s.kind()==Spec.Kind.CRAFT || s.kind()==Spec.Kind.FISH)
            return Component.translatable(Templates.material(s.itemKey()).translationKey());
        if(s.kind()==Spec.Kind.HUNT) return Component.translatable(EntityType.valueOf(s.target()).translationKey());
        if(s.kind()==Spec.Kind.LIGHT) return Component.text("точок освітлення (смолоскип / ліхтар)");
        if(s.kind()==Spec.Kind.EXPLORE && s.destination().isEmpty()) {
            if (BiomeNames.hasKnownUk(s.target())) return Component.text(BiomeNames.labelUk(s.target()));
            return Component.translatable("biome."+s.target().replace(':','.'));
        }
        return null;
    }
    private static void guide(CommandSender player) {
        player.sendMessage("Здати: ресурс у руку → присядь і двічі клікни дошку.");
        player.sendMessage("Доставка: картка → кнопка → іди за стрілкою → присядь і клікни.");
        player.sendMessage("Нагорода: дошка → «Мій рахунок».");
        player.sendMessage("Далека дорога: дошка села → компас «Експедиції», з першого рангу.");
        player.sendMessage("Мандрівний торговець біля села: присядь і натисни на нього.");
    }

    private String poolDisplayName(String pool) {
        if (pool == null || pool.isEmpty() || pool.equals(sharedPool())) return "Спільні замовлення";
        String custom = plugin.getConfig().getString("orders.village-names." + pool);
        if (custom != null && !custom.isBlank()) return custom.trim();
        String generated = villageNames.get(pool);
        if (generated != null && !generated.isBlank()) return generated;
        if (pool.startsWith("v-")) return OrderStore.villageLabel(pool);
        return pool;
    }

    private String boardTitle(String filterPool, int page) {
        if (filterPool == null || filterPool.isEmpty()) return "Замовлення · " + (page + 1);
        if (filterPool.equals(sharedPool()) || filterPool.startsWith("v-")) return poolDisplayName(filterPool) + " · " + (page + 1);
        String custom = plugin.getConfig().getString("orders.village-names." + filterPool);
        if (custom != null && !custom.isBlank()) return custom.trim() + " · " + (page + 1);
        return "Замовлення (" + filterPool + ") · " + (page + 1);
    }

    private void list(Player p, int page, String filterPool) {
        String title = boardTitle(filterPool, page);
        String viewer=actor(p);
        wake(p,filterPool);
        runRead(p, () -> {
            boolean settlement=filterPool!=null && !filterPool.equals(sharedPool()) && store.isSettlement(filterPool);
            Services.ScriptoriumBadge badge=null;
            if (settlement && services.scriptorium()!=null) {
                long now=Instant.now().getEpochSecond();
                badge=services.scriptorium().describeBadge(store.booksInUse(filterPool),store.pendingWork(filterPool,viewer),
                    now,store.villageTrade(filterPool));
            }
            return new BoardView(store.board(page, filterPool),
                filterPool==null?null:store.standing(filterPool,viewer),
                filterPool==null?List.<Own>of():own(filterPool,viewer),
                filterPool==null?List.of():engine.personalOffers(store,filterPool,viewer,personal),
                engine.workshop(store,filterPool),engine.nextUse(store,filterPool),
                settlement,filterPool!=null && store.villageTrade(filterPool)!=null,
                filterPool==null?List.<VillageLife.Mood>of():engine.moods(store,filterPool),
                engine.building(store,filterPool,viewer),
                engine.building(store,filterPool,viewer,Project.BAKERY),
                badge,filterPool==null?null:prospects(filterPool,viewer));
        }, view -> {
            if (!p.isOnline()) return;
            var rows=view.rows();
            boolean village=view.village() && (services.guard()!=null || services.contract()!=null || lighting!=null);
            boolean goods=view.settlement() && (!services.goods().isEmpty() || village || trustShop.enabled());
            var menu = new OrdersMenu(title,45);
            menu.button(36,Material.WRITABLE_BOOK,"Мої замовлення",
                List.of("Прийняті, розпочаті й відстежувані замовлення"),()->playerOrders(p,0,filterPool));
            var merchantBoard=merchantBoards.get(p.getUniqueId());
            if (merchantBoard!=null && merchantBoard.pool().equals(filterPool)) {
                menu.button(38,Material.EMERALD,"Торговці села",List.of("Імена, пропозиції та координати"),
                    ()->VillageMerchants.open(p,merchantBoard.position(),filterPool,()->list(p,page,filterPool),merchants,
                        (villager,ready)->submitRead(()->new VillageMerchants.OfferSnapshot(
                            store.merchantBoardUsed(villager.getUniqueId(),merchants.windowSeconds()),
                            store.pendingWork(filterPool,actor(p)),
                            Instant.now().getEpochSecond()),ready,this::logFailure),
                        merchants.deferred()?(offer,back)->orderMerchant(p,filterPool,offer,back):null));
            }
            if (!view.moods().isEmpty()) menu.button(37,Material.BELL,newsLines(view.moods()),null);
            if (view.building()!=null) menu.button(43,Material.BRICKS,buildingLines(view.building()),()->building(p,filterPool));
            if (view.bakery()!=null) menu.button(44,Material.FURNACE,buildingLines(view.bakery(),project.bakery()),
                ()->building(p,filterPool,Project.BAKERY));
            if (view.scriptorium()!=null) menu.button(39,Material.LECTERN,
                scriptoriumBadgeLines(view.scriptorium()),()->scriptorium(p,filterPool,0));
            if (goods) menu.button(41,Material.SMITHING_TABLE,"Послуги села",
                List.of(village ? "Послуги та контракти громади" : "Робота майстрів"),()->goods(p,filterPool));
            for (int i=0; i<Math.min(rows.size(),27); i++) {
                var order = rows.get(i);
                var lines = describe(order);
                boolean forProject=(view.building()!=null && view.building().parts().stream().anyMatch(part->part.order()==order.id()))
                    || (view.bakery()!=null && view.bakery().parts().stream().anyMatch(part->part.order()==order.id()));
                menu.button(i, forProject ? Material.BRICKS : order.urgent() ? Material.WRITABLE_BOOK : Material.PAPER, lines, () -> details(p,order.id(),filterPool));
            }
            if (rows.isEmpty()) {
                var lines=new ArrayList<String>();
                boolean working=view.workshop()!=null && view.workshop().batch()!=null;
                lines.add(working ? "Теслі працюють. Перевір дошку після готовності партії."
                    : "Село чекає на поповнення фонду або вже має потрібний запас.");
                long wait=view.nextUse()-Instant.now().getEpochSecond();
                if (!working && wait>0) lines.add("Наступні витрати громади · "+timeLeft(wait));
                lines.add("Зароблені предмети доступні на рахунку.");
                menu.button(13, Material.MAP, "Відкритих замовлень немає", lines, null);
            }
            if (page>0) menu.button(27,Material.ARROW,"Назад",List.of(),()->list(p,page-1,filterPool));
            if (rows.size()>27) menu.button(35,Material.ARROW,"Далі",List.of(),()->list(p,page+1,filterPool));
            menu.button(30,Material.CHEST,"Мій рахунок",List.of("Отримати нагороду або внесені предмети"),()->wallet(p,0,filterPool));
            if (view.settlement() && ventures.expeditions().enabled()) expeditionButton(p,filterPool,menu,view.prospects());
            if (view.prospects()!=null && view.prospects().pause()>0) menu.button(28,Material.CLOCK,"Особисті замовлення на паузі",
                List.of("Минуле замовлення лишилося невиконаним","Село знову довірить щось через "+timeLeft(view.prospects().pause())),null);
            for (var own:view.own()) {
                var order=own.order();
                var lines=describe(order);
                lines.addAll(bonusLines(own.terms()));
                lines.add(line(own.kind()==RequestKind.ELDER?"Тільки для тебе, репутація подвійна":"Тільки для тебе",NamedTextColor.LIGHT_PURPLE));
                menu.button(slot(own.kind()),icon(own.kind()),lines,()->details(p,order.id(),filterPool));
            }
            for (var offer:view.offers()) {
                var lines=offerLines(offer.spec(),offer.terms(),line("Пропозиція · ще не прийнято",NamedTextColor.LIGHT_PURPLE));
                menu.button(offer.special()?34:28,offer.special()?Material.NETHER_STAR:Material.NAME_TAG,lines,
                    ()->personalOffer(p,filterPool,offer));
            }
            if (view.standing()!=null) menu.button(29,Material.EMERALD,standingLines(view.standing(),view.prospects().rank()),null);
            menu.button(32,Material.BOOK,"Як грати",List.of("Коротка інструкція"),()->{p.closeInventory();guide(p);});
            if (filterPool!=null) menu.button(31,Material.BARREL,"Запаси й пожертви",
                List.of("Подарунок селу без нагороди","Замовлення здають у картці"),()->settlementFund(p,filterPool,0));
            if (view.workshop()!=null) menu.button(33,Material.SPRUCE_PLANKS,
                workshopLines(view.workshop(),rotation.carpentry().consumed()),
                ()->refreshWorkshop(p,page,filterPool,view.workshop()));
            menu.open(p);
            p.playSound(p.getLocation(),Sound.ITEM_BOOK_PAGE_TURN,0.8f,1f);
        });
    }

    private void refreshWorkshop(Player p,int page,String filterPool,OrderRotation.Workshop workshop) {
        p.playSound(p.getLocation(),Sound.UI_BUTTON_CLICK,0.4f,1.2f);
        if (workshop.batch()!=null && workshop.batch().readyAt()<=Instant.now().getEpochSecond()) {
            run(p,()->{engine.refill(store,filterPool);return null;},unused->{
                if (!p.isOnline()) return;
                deliverNotices(p);
                list(p,page,filterPool);
            });
            return;
        }
        deliverNotices(p);
        list(p,page,filterPool);
    }

    private record Own(OrderStore.Order order,RequestKind kind,OrderStore.Terms terms) {}
    private List<Own> own(String pool,String viewer) throws SQLException {
        var result=new ArrayList<Own>();
        for (var order:store.personal(pool,viewer)) result.add(new Own(order,store.kind(order.id()),store.terms(order.id())));
        return result;
    }
    private static int slot(RequestKind kind) {
        return switch (kind) {case ORDINARY -> 28;case ELDER -> 34;case EXPEDITION -> 42;case COURIER -> 40;};
    }
    private static Material icon(RequestKind kind) {
        return switch (kind) {
            case ORDINARY -> Material.NAME_TAG;
            case ELDER -> Material.NETHER_STAR;
            case EXPEDITION -> Material.RECOVERY_COMPASS;
            case COURIER -> Material.WANDERING_TRADER_SPAWN_EGG;
        };
    }
    /** What this settlement may still trust the player with. away: an expedition that is open right now, here or elsewhere. */
    private record Prospects(int rank,long pause,long rest,OrderStore.Order away,List<Ventures.Offer> expeditions) {}
    private Prospects prospects(String pool,String viewer) throws SQLException {
        return new Prospects(store.rankIndex(pool,viewer),store.trustPause(pool,viewer),ventures.expeditionWait(store,viewer),
            store.openRequest(viewer,RequestKind.EXPEDITION),ventures.expeditions(store,pool,viewer,engine.dragon(store)));
    }
    private void expeditionButton(Player p,String pool,OrdersMenu menu,Prospects now) {
        // An expedition from this very board takes the slot for its own card.
        if (now.away()!=null && now.away().pool().equals(pool)) return;
        String why=now.away()!=null ? "Ти вже в дорозі: "+poolDisplayName(now.away().pool())
            : now.pause()>0 ? "Село чекає, поки забудеться невиконане замовлення"
            : now.rest()>0 ? "Наступна експедиція через "+timeLeft(now.rest())
            : now.rank()<1 ? "Спершу здобудь перший ранг у цьому селі" : null;
        if (why!=null) menu.button(42,Material.COMPASS,"Експедиції",List.of(why),null);
        else if (!now.expeditions().isEmpty()) menu.button(42,Material.COMPASS,"Експедиції",
            List.of("Рідкісні матеріали з далеких земель","Пропозицій сьогодні: "+now.expeditions().size()),()->expeditions(p,pool));
    }
    private void expeditions(Player p,String pool) {
        String actor=actor(p);
        runRead(p,()->prospects(pool,actor),now->{
            if (!p.isOnline()) return;
            if (now.expeditions().isEmpty()) {list(p,0,pool);return;}
            var menu=new OrdersMenu("Експедиції",27);
            int slot=11;
            for (var offer:now.expeditions()) {
                var lines=offerLines(offer.spec(),offer.terms(),line("Строк: "+OrderRotation.formatDuration(offer.spec().hours()*3600L),NamedTextColor.GRAY));
                lines.add(line("Натисни, щоб вирушити",NamedTextColor.LIGHT_PURPLE));
                menu.button(slot,Templates.material(offer.spec().itemKey()),lines,()->acceptRequest(p,pool,"Експедиція",offer,
                    ()->ventures.accept(store,pool,actor,engine.dragon(store),offer),()->expeditions(p,pool)));
                slot+=2;
            }
            menu.button(18,Material.ARROW,"До дошки",List.of(),()->list(p,0,pool));
            var next=ventures.nextTier(now.rank());
            menu.button(26,Material.BOOK,"Як це працює",expeditionRules(next),null);
            menu.open(p);
        });
    }
    private List<String> expeditionRules(Map.Entry<Ventures.Tier,Integer> next) {
        var lines=new ArrayList<>(List.of("Одночасно — лише одна експедиція.","Здобич здають на дошці цього села.",
            "Нагороду платять не з фонду села.","Не встигнеш — село на час перестане довіряти."));
        if (next!=null) lines.add("«"+next.getKey().title+"» відкриє ранг «"+rankName(next.getValue())+"».");
        return lines;
    }
    private String rankName(int rank) { return TrustShop.rankName(store,rank); }
    /** The last look before a request with a deadline becomes the player's own. */
    private void acceptRequest(Player p,String pool,String title,Ventures.Offer offer,OrderStore.Work<Long> accept,Runnable back) {
        var menu=new OrdersMenu(title,27);
        menu.button(4,Templates.material(offer.spec().itemKey()),offerLines(offer.spec(),offer.terms(),
            line("Строк: "+OrderRotation.formatDuration(offer.spec().hours()*3600L)+" · "+poolDisplayName(pool),NamedTextColor.GRAY)),null);
        menu.button(18,Material.ARROW,"Назад",List.of(),back);
        menu.button(22,Material.LIME_DYE,"Узятися",List.of("Картка стане твоєю.","Не встигнеш — село на час перестане довіряти."),()->{
            p.closeInventory();
            run(p,accept,id->{
                if (!p.isOnline()) return;
                if (id==null) {p.sendMessage("Пропозиція змінилася. Переглянь її ще раз.");back.run();}
                else {p.playSound(p.getLocation(),Sound.ENTITY_VILLAGER_YES,1f,1f);details(p,id,pool);}
            });
        });
        menu.open(p);
    }

    /** The village whose bell is nearest to this place, among those whose board has been opened. */
    private String villageNear(Location at,int reach) {
        String nearest=null;
        double best=(double)reach*reach;
        for (var entry:villageBells.entrySet()) {
            var bell=entry.getValue();
            if (!OrderEngine.isVillagePool(entry.getKey()) || !bell.world().equals(at.getWorld().getName())) continue;
            double dx=bell.x()+.5-at.getX(), dz=bell.z()+.5-at.getZ(), distance=dx*dx+dz*dz;
            if (distance<=best) {best=distance;nearest=entry.getKey();}
        }
        return nearest;
    }
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true) public void talkToTrader(PlayerInteractEntityEvent e) {
        if (!(e.getRightClicked() instanceof WanderingTrader trader) || !ventures.courier().enabled()) return;
        var p=e.getPlayer();
        if (p.getGameMode()==GameMode.SPECTATOR) return;
        var held=p.getInventory().getItem(e.getHand()).getType();
        if (held==Material.NAME_TAG || held==Material.LEAD) return;
        if (!p.isSneaking()) {
            if (e.getHand()==EquipmentSlot.HAND && villageNear(trader.getLocation(),ventures.courier().reach())!=null
                    && !trader.getUniqueId().equals(hinted.put(p.getUniqueId(),trader.getUniqueId())))
                p.sendMessage(Component.text("Торговець шукає кур’єра. Присядь і натисни на нього, щоб почути доручення.",NamedTextColor.AQUA));
            return;
        }
        // Both hands send the click, and either of them would open the ordinary trades.
        e.setCancelled(true);
        if (e.getHand()==EquipmentSlot.HAND) errand(p,trader);
    }
    private void errand(Player p,WanderingTrader trader) {
        String pool=villageNear(trader.getLocation(),ventures.courier().reach());
        String actor=actor(p), id=trader.getUniqueId().toString();
        hinted.put(p.getUniqueId(),trader.getUniqueId());
        runRead(p,()->ventures.errand(store,engine,pool,actor,id),errand->{
            if (!p.isOnline()) return;
            if (errand.offer()==null) {
                p.sendMessage(errand.refusal());
                trader.getWorld().playSound(trader.getLocation(),Sound.ENTITY_WANDERING_TRADER_NO,1f,1f);
                return;
            }
            acceptRequest(p,pool,"Доручення торговця",errand.offer(),
                ()->ventures.acceptErrand(store,engine,pool,actor,id,errand.offer()),p::closeInventory);
            trader.getWorld().playSound(trader.getLocation(),Sound.ENTITY_WANDERING_TRADER_YES,1f,1f);
        });
    }

    private record BoardView(List<OrderStore.Order> rows,OrderStore.Standing standing,List<Own> own,
                             List<OrderEngine.Offer> offers,OrderRotation.Workshop workshop,long nextUse,
                             boolean settlement,boolean village,List<VillageLife.Mood> moods,OrderEngine.Building building,
                             OrderEngine.Building bakery,
                             Services.ScriptoriumBadge scriptorium,Prospects prospects) {}

    private List<Services.Good> openedBy(String kind) {
        return services.goods().stream().filter(good->good.requiresProject().equals(kind)).toList();
    }
    /** The plan of a building, or null when the server does not build it. */
    private Project plan(String kind) {
        return !project.enabled() ? null : kind.equals(Project.BAKERY) ? project.bakery() : project;
    }
    private List<Component> buildingLines(OrderEngine.Building building) {
        return buildingLines(building,project);
    }
    private List<Component> buildingLines(OrderEngine.Building building,Project project) {
        var site=building.site();
        var lines=new ArrayList<Component>();
        lines.add(line("Будуємо: "+project.title(),NamedTextColor.WHITE));
        lines.add(costEstimate(project.stages()));
        if (site.done()) {
            lines.add(line("Збудовано",NamedTextColor.GREEN));
            if (project.stockBonusPercent()>0) lines.add(line("Село тримає на "+project.stockBonusPercent()+"% більше запасів",NamedTextColor.GRAY));
        } else {
            if (this.project.bakery()!=null) {
                if (building.queued()) lines.add(line("Після іншої споруди · внески збережено",NamedTextColor.YELLOW));
                else if (building.priority()==null) lines.add(line("Голосів матеріалами · "+building.votes(),NamedTextColor.YELLOW));
            }
            if (site.stage()<project.stages().size()) lines.add(line("Етап "+(site.stage()+1)+" з "+project.stages().size()
                +" · "+project.stages().get(site.stage()).title(),NamedTextColor.YELLOW));
            for (var part:building.parts()) if (part.have()<part.need())
                lines.add(line("Бракує: ",NamedTextColor.GRAY).append(Items.count(part.item(),(int)(part.need()-part.have()))));
            var brought=new HashMap<String,Integer>();
            for (var part:building.parts()) brought.put(part.item(),(int)Math.min(part.have(),part.need()));
            long left=itemValues.estimate(project.stages().subList(site.stage(),project.stages().size()));
            long have=itemValues.worth(brought);
            if (left>=0 && have>=0)
                lines.add(line("Лишилося зібрати · "+(left-have)+" од.",NamedTextColor.GRAY));
        }
        for (var good:openedBy(site.kind()))
            lines.add(line((site.done()?"Відкрито послугу: ":"Відкриє послугу: ")+good.title(),NamedTextColor.GRAY));
        lines.add(line("Мій внесок: "+building.own()+" із "+project.total(site.done() ? site.stage() : project.stages().size()),NamedTextColor.GOLD));
        return lines;
    }
    /** What we build, what is missing and what this player has brought. */
    private void building(Player p,String pool) {
        building(p,pool,Project.STOREHOUSE);
    }
    private void building(Player p,String pool,String kind) {
        var project=kind.equals(Project.BAKERY)?this.project.bakery():this.project;
        String actor=actor(p);
        wake(p,pool);
        runRead(p,()->engine.building(store,pool,actor,kind),building->{
            if (!p.isOnline()) return;
            if (building==null) {p.sendMessage("Це поселення нічого не будує.");return;}
            var site=building.site();
            var menu=new OrdersMenu("Проєкт · "+project.title(),36);
            // Stages added to the list later are not part of a finished project.
            int count=site.done() ? Math.min(site.stage(),project.stages().size()) : project.stages().size();
            for (int i=0;i<count;i++) {
                boolean done=i<site.stage(), current=i==site.stage();
                var lines=new ArrayList<Component>();
                lines.add(line("Етап "+(i+1)+" · "+project.stages().get(i).title(),NamedTextColor.WHITE));
                lines.add(costEstimate(List.of(project.stages().get(i))));
                lines.add(done ? line("Завершено, матеріали витрачено",NamedTextColor.GREEN)
                    : current && !building.queued() ? line("Збираємо матеріали",NamedTextColor.YELLOW) : line("Попереду",NamedTextColor.GRAY));
                project.stages().get(i).needs().forEach((item,n)->lines.add(line("",NamedTextColor.GRAY).append(Items.count(item,n))));
                menu.button((9-count)/2+i,done ? Material.LIME_DYE : current ? Material.YELLOW_DYE : Material.GRAY_DYE,lines,null);
            }
            int slot=9+(9-building.parts().size())/2;
            for (var part:building.parts()) {
                long lack=part.need()-part.have();
                var lines=new ArrayList<Component>();
                lines.add(label(Items.name(part.item())));
                lines.add(line("Зібрано: "+part.have()+" із "+part.need(),NamedTextColor.GRAY));
                lines.add(lack==0 ? line("Для цього етапу досить",NamedTextColor.GREEN) : line("Бракує: "+lack,NamedTextColor.RED));
                lines.add(line("Мій внесок: "+part.own(),NamedTextColor.GOLD));
                Runnable action=null;
                if (part.order()>0) {
                    lines.add(line("Натисни, щоб здати за нагороду",NamedTextColor.GREEN));
                    action=()->details(p,part.order(),pool);
                } else if (building.queued()) lines.add(line("Чекаємо завершення іншої споруди",NamedTextColor.GRAY));
                else if (part.payable()) lines.add(line("Картка скоро з’явиться на дошці",NamedTextColor.GRAY));
                else if (lack>0) {
                    lines.add(line("Фонду нема чим платити: ",NamedTextColor.YELLOW).append(Items.name(part.reward())));
                    lines.add(line("Натисни, щоб пожертвувати",NamedTextColor.GRAY));
                    action=()->settlementFund(p,pool,0);
                }
                menu.button(slot++,Items.stack(part.item()),lines,action);
            }
            if (site.done()) menu.button(13,Project.BAKERY.equals(kind)?Material.FURNACE:Material.BRICKS,buildingLines(building,project),null);
            var people=new ArrayList<Component>();
            people.add(line("Вкладники",NamedTextColor.WHITE));
            if (building.contributors().isEmpty()) people.add(line("Поки нікого. Стань першим.",NamedTextColor.GRAY));
            building.contributors().stream().limit(10).forEach(who->people.add(line(playerName(who.actor())+" · "+who.n(),NamedTextColor.GRAY)));
            if (building.contributors().size()>10) people.add(line("і ще "+(building.contributors().size()-10),NamedTextColor.GRAY));
            menu.button(29,Material.OAK_SIGN,people,null);
            menu.button(31,Material.ARROW,"До дошки",List.of(),()->list(p,0,pool));
            if (this.project.bakery()!=null && !site.done()) menu.button(35,Material.PAPER,
                "Черга будівництва",List.of("Напрям визначають внесені в проєкти матеріали",
                    "Після перших "+this.project.voteAt()+" предметів першим іде проєкт із більшим внесенням",
                    "За рівності першою йде Комора"),null);
            menu.button(33,Material.BOOK,"Як це працює",List.of("Здай матеріал у картці проєкту:","дістанеш нагороду, репутацію й місце серед вкладників.",
                "Коли етап зібрано, матеріали йдуть на будову.","«Запаси й пожертви» — подарунок складу","без нагороди й без імені."),null);
            menu.open(p);
        });
    }

    private static List<Component> newsLines(List<VillageLife.Mood> moods) {
        var lines=new ArrayList<Component>();
        lines.add(line("Вісті села",NamedTextColor.WHITE));
        for (var mood:moods) {
            lines.add(line(mood.name(),NamedTextColor.GOLD));
            if (!mood.line().isEmpty()) lines.add(line("«"+mood.line()+"»",NamedTextColor.GRAY));
        }
        return lines;
    }

    private static List<Component> workshopLines(OrderRotation.Workshop workshop,int needed) {
        var status=OrderRotation.describeWorkshop(workshop,needed,Instant.now().getEpochSecond());
        var headlineColor=status.state()==OrderRotation.WorkshopState.READY
            ? NamedTextColor.GREEN : NamedTextColor.YELLOW;
        return List.of(
            line("Теслярська майстерня",NamedTextColor.WHITE),
            line(status.headline(),headlineColor),
            line(status.detail(),NamedTextColor.GRAY),
            line("Натисни, щоб оновити дошку",NamedTextColor.DARK_GRAY));
    }

    private static List<Component> priceLines(Map<String,Integer> price) {
        var lines=new ArrayList<Component>();
        if (price.isEmpty()) return lines;
        lines.add(line("Ціна:",NamedTextColor.GOLD));
        price.forEach((item,n)->lines.add(line("  ",NamedTextColor.GOLD).append(Items.count(item,n))));
        return lines;
    }
    private static Component duration(long seconds) { return line("Готовність: "+timeLeft(seconds),NamedTextColor.GRAY); }

    private static List<Component> scriptoriumBadgeLines(Services.ScriptoriumBadge badge) {
        var lines=new ArrayList<Component>();
        lines.add(line("Каталог / Скрипторій",NamedTextColor.WHITE));
        if (badge.specialtyTitle()!=null) {
            lines.add(line("Профіль: "+badge.specialtyTitle(),NamedTextColor.GOLD));
        }
        lines.add(badge.usedSlots()==0
            ? line("Каталог порожній · здай першу книгу",NamedTextColor.GRAY)
            : line("Книг у каталозі: "+badge.usedSlots()+"/"+badge.maxSlots(),NamedTextColor.AQUA));
        if (badge.readyForPlayer()>0) {
            lines.add(line("Готово для тебе: "+badge.readyForPlayer()+" · натисни, щоб забрати",NamedTextColor.GREEN));
        } else if (badge.activeForPlayer()>0) {
            lines.add(line("Переписується для тебе: "+badge.activeForPlayer()+" · "+timeLeft(badge.soonestRemainingSeconds()),
                NamedTextColor.YELLOW));
        }
        lines.add(line("Копії рідкісних книг для всієї громади",NamedTextColor.GRAY));
        return lines;
    }

    private void refreshScriptorium(Player p,String pool,int page) {
        p.playSound(p.getLocation(),Sound.UI_BUTTON_CLICK,0.4f,1.2f);
        run(p,()->{store.finishTranscriptions();return null;},unused->{
            if (!p.isOnline()) return;
            deliverNotices(p);
            scriptorium(p,pool,page);
        });
    }

    private record Shelf(List<OrderStore.CatalogEntry> entries,Map<String,Long> pending,long used,int today,VillageTrade trade,int off) {}
    private record CopyRequest(VillageTrade trade,int off) {}
    private record SampleRequest(Services.Sample sample,VillageTrade trade) {}
    private static Component specialtyHint(Services.Scriptorium rules,VillageTrade trade,Book book,boolean detailed) {
        if (!rules.specialization().active() || trade==null) return null;
        return switch (rules.fit(trade,book)) {
            case SPECIALTY -> line(detailed ? "★ Профільний чар села: більше копій і швидше" : "★ Профільний чар",
                NamedTextColor.GOLD);
            case OFF_SPECIALTY -> {
                if (!detailed) yield line("Непрофільний чар",NamedTextColor.YELLOW);
                var better=rules.specialization().recommendedFor(book).stream().map(b->{
                    var s=rules.specialty(b);
                    return b.biomeLabel()+(s!=null ? " («"+s.title()+"»)" : "");
                }).toList();
                yield line(better.isEmpty() ? "Непрофільний чар" : "Непрофільний чар · краще: "+String.join(", ",better),
                    NamedTextColor.YELLOW);
            }
            case NEUTRAL -> detailed ? line("Рідкісний чар мандрівника · стандартні умови",NamedTextColor.AQUA) : null;
        };
    }
    /** The second level of the board: every known book in one of three states (plus ready-to-claim). */
    /** The catalogue can be read from anywhere, but the scribe takes samples and orders only in the village. */
    /** One farm could otherwise feed every village of the world from a single spot. */
    private void requireHere(Player p,String pool) {
        if (!plugin.getConfig().getBoolean("orders.hand-in.on-site") || !OrderEngine.isVillagePool(pool)
            || VillageFunds.inside(p.getLocation(),pool)) return;
        throw new IllegalArgumentException("Здають і купують на місці. Прийди в «"+poolDisplayName(pool)+"».");
    }
    private boolean atScribe(Player p,String pool) {
        return !services.scriptorium().onSite() || !OrderEngine.isVillagePool(pool) || VillageFunds.inside(p.getLocation(),pool);
    }
    private void requireScribe(Player p,String pool) {
        if (!atScribe(p,pool)) throw new IllegalArgumentException("Переписувач працює на місці. Прийди в «"
            +poolDisplayName(pool)+"», щоб здати зразок чи замовити копію. Каталог видно звідусіль.");
    }
    private void scriptorium(Player p,String pool,int page) {
        var rules=services.scriptorium();
        String actor=actor(p);
        String title="Каталог / Скрипторій"+(pool!=null && !pool.isEmpty()?" · "+poolDisplayName(pool):"");
        runRead(p,()->new Shelf(store.catalog(pool),store.pendingWork(pool,actor),store.booksInUse(pool),
            store.copiesToday(pool,actor),store.villageTrade(pool),Services.off(store,pool,actor,haulConfig)),shelf->{
            if (!p.isOnline()) return;
            long now=Instant.now().getEpochSecond();
            var menu=new OrdersMenu(title,36);
            var entries=shelf.entries();
            var spec=rules.specialty(shelf.trade());
            boolean here=atScribe(p,pool);
            for (int i=0;i<27 && page*27+i<entries.size();i++) {
                var entry=entries.get(page*27+i);
                var book=entry.book();
                var icon=Items.stack(book.key());
                var lines=new ArrayList<Component>();
                lines.add(label(Items.name(book.key())));
                if (icon==null) {
                    lines.add(line("Цього чару більше немає на сервері",NamedTextColor.RED));
                    menu.button(i,Material.BARRIER,lines,null);
                    continue;
                }
                var card=rules.describeCard(entry,shelf.pending().get(book.key()),Items.anvilCost(book),
                    shelf.today(),now,shelf.trade());
                var fitLine=specialtyHint(rules,shelf.trade(),book,false);
                Runnable action=null;
                switch (card.state()) {
                    case READY -> {
                        lines.add(line("Готово · натисни, щоб забрати на рахунок",NamedTextColor.GREEN));
                        if (fitLine!=null) lines.add(fitLine);
                        lines.add(line("Першовідкривач: "+card.discoverer(),NamedTextColor.AQUA));
                        action=()->refreshScriptorium(p,pool,page);
                    }
                    case TRANSCRIBING -> {
                        lines.add(line("Переписується · "+timeLeft(card.remainingSeconds()),NamedTextColor.YELLOW));
                        if (fitLine!=null) lines.add(fitLine);
                        lines.add(line("Першовідкривач: "+card.discoverer(),NamedTextColor.AQUA));
                        lines.add(line("Натисни, щоб оновити таймер",NamedTextColor.DARK_GRAY));
                        action=()->refreshScriptorium(p,pool,page);
                    }
                    case AVAILABLE -> {
                        lines.add(line("Доступно · копій: "+card.copiesLeft(),NamedTextColor.GREEN));
                        if (fitLine!=null) lines.add(fitLine);
                        lines.addAll(priceLines(Services.discounted(card.price(),shelf.off())));
                        lines.add(duration(card.workSeconds()));
                        lines.add(line("Першовідкривач: "+card.discoverer(),NamedTextColor.AQUA));
                        if (card.quotaReached()) {
                            lines.add(line("Сьогоднішній ліміт копій вичерпано",NamedTextColor.RED));
                        } else if (!here) {
                            lines.add(line("Замовити можна лише в самому селі",NamedTextColor.YELLOW));
                        } else {
                            lines.add(line("Натисни, щоб замовити копію",NamedTextColor.DARK_GRAY));
                            action=()->orderCopy(p,pool,book);
                        }
                    }
                    case NEEDS_SAMPLE -> {
                        lines.add(line("Потрібен зразок",NamedTextColor.RED));
                        if (fitLine!=null) lines.add(fitLine);
                        lines.add(line("Першовідкривач: "+card.discoverer(),NamedTextColor.AQUA));
                        lines.add(line("Принеси новий зразок і натисни «Здати зразок»",NamedTextColor.GRAY));
                    }
                }
                menu.button(i,icon,lines,action);
            }
            if (entries.isEmpty()) menu.button(13,Material.MAP,"Каталог порожній",
                List.of("Принеси з мандрівки чаровану книгу","і поділися нею з громадою."),null);
            var sampleLines=new ArrayList<Component>();
            sampleLines.add(line("Здати зразок",NamedTextColor.WHITE));
            sampleLines.add(line("Візьми в руку книгу з одним чаром.",NamedTextColor.GRAY));
            if (spec!=null) sampleLines.add(line("Профіль села: "+spec.summary(),NamedTextColor.GOLD));
            sampleLines.add(line("Перший, хто її приніс, отримає копію й репутацію.",NamedTextColor.GRAY));
            sampleLines.addAll(priceLines(rules.materials()));
            if (!here) sampleLines.add(line("Зразки приймають лише в самому селі",NamedTextColor.YELLOW));
            menu.button(29,Material.HOPPER,sampleLines,here ? ()->giveSample(p,pool) : null);
            menu.button(31,Material.OAK_SIGN,"До дошки",List.of(),()->list(p,0,pool));
            var ruleLines=new ArrayList<Component>();
            ruleLines.add(line("Правила Скрипторію",NamedTextColor.WHITE));
            if (spec!=null) {
                var sp=rules.specialization();
                ruleLines.add(line("Профіль: "+spec.title()+" ("+shelf.trade().biomeLabel()+")",NamedTextColor.GOLD));
                ruleLines.add(line(spec.summary(),NamedTextColor.GRAY));
                ruleLines.add(line("Профільні: "+sp.specialtyEmeraldPercent()+"% смарагдів · "
                    +sp.specialtyCopiesPercent()+"% копій · "+sp.specialtyTimePercent()+"% часу",NamedTextColor.GREEN));
                ruleLines.add(line(sp.strict()
                    ? "Непрофільні книги не приймаються"
                    : "Непрофільні: "+sp.offSpecialtyEmeraldPercent()+"% смарагдів · "+sp.offSpecialtyCopiesPercent()+"% копій",
                    sp.strict() ? NamedTextColor.RED : NamedTextColor.YELLOW));
            }
            ruleLines.add(line("Місць зайнято: "+shelf.used()+"/"+rules.slots(),NamedTextColor.AQUA));
            ruleLines.add(line("Сьогодні ще копій для тебе: "+Math.max(0,rules.dailyCopies()-shelf.today()),NamedTextColor.GRAY));
            ruleLines.add(line("Копій з одного зразка (базово): "+rules.copiesPerSample(),NamedTextColor.GRAY));
            ruleLines.add(line("Натисни, щоб оновити каталог",NamedTextColor.DARK_GRAY));
            menu.button(33,Material.BOOK,ruleLines,()->refreshScriptorium(p,pool,page));
            if (page>0) menu.button(27,Material.ARROW,"Назад",List.of(),()->scriptorium(p,pool,page-1));
            if ((page+1)*27<entries.size()) menu.button(35,Material.ARROW,"Далі",List.of(),()->scriptorium(p,pool,page+1));
            menu.open(p);
            p.playSound(p.getLocation(),Sound.ITEM_BOOK_PAGE_TURN,0.8f,1f);
        });
    }
    private void orderCopy(Player p,String pool,Book book) {
        requireScribe(p,pool);
        String actor=actor(p);
        int cost=Items.anvilCost(book);
        var rules=services.scriptorium();
        runRead(p,()->{services.checkCopy(store,pool,actor,book);
            return new CopyRequest(store.villageTrade(pool),Services.off(store,pool,actor,haulConfig));},req->{
            var trade=req.trade();
            var price=Services.discounted(rules.price(book,cost,trade),req.off());
            long workSeconds=rules.secondsFor(trade,book);
            var lines=new ArrayList<Component>();
            lines.add(label(Items.name(book.key())));
            if (rules.specialization().active() && trade!=null) {
                switch (rules.fit(trade,book)) {
                    case SPECIALTY -> lines.add(line("★ Профільна знижка",NamedTextColor.GOLD));
                    case OFF_SPECIALTY -> lines.add(line("Непрофільна націнка",NamedTextColor.YELLOW));
                    case NEUTRAL -> {}
                }
            }
            lines.addAll(priceLines(price));
            lines.add(duration(workSeconds));
            confirmService(p,Items.stack(book.key()),lines,price,()->scriptorium(p,pool,0),
                ()->{services.checkCopy(store,pool,actor,book);return null;},
                ()->submit(()->services.orderCopy(store,pool,actor,book,cost,haulConfig),id->ordered(p,workSeconds),e->refused(p,e,true)));
        });
    }
    private void giveSample(Player p,String pool) {
        requireScribe(p,pool);
        var held=p.getInventory().getItemInMainHand();
        var book=Items.sample(held);
        if (book==null) throw new IllegalArgumentException(
            "Візьми в головну руку знайдену чаровану книгу рівно з одним чаром. Копії Скрипторію, перейменовані книги та книги з ковадла не підходять.");
        var rules=services.scriptorium();
        String actor=actor(p), name=p.getName();
        int cost=Items.anvilCost(book);
        runRead(p,()->new SampleRequest(services.checkSample(store,pool,book),store.villageTrade(pool)),req->{
            var sample=req.sample();
            var trade=req.trade();
            boolean first=sample.first();
            long workSeconds=rules.secondsFor(trade,book);
            int copies=rules.copiesFor(trade,book);
            var lines=new ArrayList<Component>();
            lines.add(label(Items.name(book.key())));
            lines.add(line("Книга залишиться в Скрипторії",NamedTextColor.RED));
            var fitLine=specialtyHint(rules,trade,book,true);
            if (fitLine!=null) lines.add(fitLine);
            if (first) {
                lines.add(line("Ти отримаєш її копію",NamedTextColor.GREEN));
                int reputation=rules.reputation(book,cost);
                if (reputation>0) lines.add(line("Репутація тут: +"+reputation,NamedTextColor.GREEN));
            } else lines.add(line("Копії для першовідкривача вже зроблено",NamedTextColor.GRAY));
            lines.add(line("Громада зможе замовити копій: "+copies,NamedTextColor.AQUA));
            if (sample.replaces()!=null) lines.add(line("Замінить у каталозі, бо її давно не замовляли: ",NamedTextColor.YELLOW)
                .append(Items.name(sample.replaces().key())));
            lines.addAll(priceLines(rules.materials()));
            if (first) lines.add(duration(workSeconds));
            confirmService(p,Items.stack(book.key()),lines,rules.materials(),()->scriptorium(p,pool,0),
                ()->services.checkSample(store,pool,book),
                ()->transfer(p,book.key(),1,false,()->submit(()->{
                    var before=store.standing(pool,actor).rank();
                    boolean discovered=services.giveSample(store,pool,actor,name,book,cost,project);
                    var rank=store.standing(pool,actor).rank();
                    return new Sampled(discovered,Objects.equals(before,rank)?null:rank);
                },done->{
                    p.sendMessage(Component.text("Скрипторій прийняв зразок: ",NamedTextColor.GREEN).append(Items.name(book.key()))
                        .append(Component.text(done.first() ? ". Твоя копія буде на «Моєму рахунку» через "+timeLeft(workSeconds)+"." : ".")));
                    if (done.reached()!=null) p.sendMessage(Component.text("Тебе тут тепер знають як «"+done.reached().name()
                        +"». Подарунок чекає на «Моєму рахунку», а добовий ліміт зріс.",NamedTextColor.GREEN));
                    p.playSound(p.getLocation(),Sound.ITEM_BOOK_PAGE_TURN,1f,1f);
                },e->refused(p,e,true)),()->refused(p,new IllegalArgumentException("Книга вже не в руці."),true)));
        });
    }
    private record Sampled(boolean first,OrderStore.Rank reached) {}

    private Component costEstimate(Iterable<Project.Stage> stages) {
        long units=itemValues.estimate(stages);
        if (units<0) {
            var missing=itemValues.missing(stages);
            return line("Кошторис неповний · немає ціни для: "+String.join(", ",missing),NamedTextColor.YELLOW);
        }
        return line("Кошторис · "+units+" од. (~"+itemValues.emeraldEquivalent(units)+" смарагдів)",NamedTextColor.GRAY);
    }

    private record Counter(Map<String,Long> pending,Map<String,Services.Condition> conditions,
                           boolean village,OrderStore.WatchDuty duty,boolean openContract,
                           OrderStore.Order lamps,List<OrderStore.LightPoint> lightPoints,int off) {}
    private void goods(Player p,String pool) {
        String actor=actor(p);
        wake(p,pool);
        runRead(p,()->{
            var lamps=lighting==null?null:store.lightingOrder(pool);
            var points=lamps==null?List.<OrderStore.LightPoint>of():store.lightingPlaces(pool);
            return new Counter(store.pendingWork(pool,actor),services.conditions(store,engine,pool),
                store.villageTrade(pool)!=null,services.guard()==null?null:store.watchDuty(pool),
                store.openContract(pool,actor)>0,lamps,points,Services.off(store,pool,actor,haulConfig));
        },counter->{
            if (!p.isOnline()) return;
            var menu=new OrdersMenu("Послуги села",27);
            for (int i=0;i<services.goods().size();i++) {
                var good=services.goods().get(i).cheaper(counter.off());
                var ready=counter.pending().get(good.id());
                var condition=counter.conditions().get(good.id());
                if (condition==null && ready==null) {
                    var building=plan(good.requiresProject());
                    if (building==null) continue;
                    menu.button(i,Material.GRAY_DYE,List.of(line(good.title(),NamedTextColor.WHITE),
                        line("Відкриє споруда «"+building.title()+"»",NamedTextColor.YELLOW),
                        line("Натисни, щоб побачити будівництво",NamedTextColor.GRAY)),()->building(p,pool,good.requiresProject()));
                    continue;
                }
                boolean available=ready==null && condition.state()!=Services.State.PAUSED;
                var lines=goodLines(good);
                lines.addAll(1,ready!=null ? List.of(line("Виконується · "+timeLeft(ready-Instant.now().getEpochSecond()),NamedTextColor.YELLOW))
                    : conditionLines(good,condition));
                menu.button(i,Templates.material(good.output()),lines,available ? ()->orderGood(p,pool,good) : null);
            }
            if (trustShop.enabled()) menu.button(26,Material.ENDER_CHEST,"Крамниця для своїх",
                List.of("Товари й рукописи за ранг у цьому селі"),()->trustShop(p,pool));
            if (counter.village() && services.contract()!=null) menu.button(24,Material.FILLED_MAP,"Контракт на професію",
                counter.openContract()?List.of("Оплачений контракт чекає на вільного селянина","Натисни, щоб обрати професію")
                    :List.of("Вільний селянин одразу дістає обрану роботу","Натисни, щоб обрати професію"),()->contracts(p,pool));
            if (counter.village() && services.guard()!=null) {
                var duty=counter.duty();
                Runnable watchAction=duty==null?()->hireWatch(p,pool)
                    :duty.until()==0?()->settlementFund(p,pool,0):null;
                menu.button(20,Material.SHIELD,"Сільська варта",watchLines(duty,duty==null ? null : watchTrouble(pool)),watchAction);
            }
            if (counter.village() && lighting!=null) lightingButton(p,pool,menu,counter.lamps(),counter.lightPoints());
            menu.button(22,Material.OAK_SIGN,"До дошки",List.of(),()->list(p,0,pool));
            menu.open(p);
        });
    }
    private void lightingButton(Player p,String pool,OrdersMenu menu,OrderStore.Order order,List<OrderStore.LightPoint> points) {
        if (order!=null && order.state().equals("COMPLETED")) {
            int checked=0, standing=0;
            for (var pt:points) {
                World world=Bukkit.getWorld(pt.world());
                if (world==null || !world.isChunkLoaded(pt.x()>>4,pt.z()>>4)) continue;
                checked++;
                if (Lighting.isLightBlock(world.getBlockAt(pt.x(),pt.y(),pt.z()).getType())) standing++;
            }
            int total=Math.max(points.size(),order.spec().goal());
            List<String> lore;
            if (checked==0) {
                lore=List.of("Контракт завершено ("+total+" точок)");
            } else if (standing<checked) {
                lore=List.of("Вціліло точок · "+standing+"/"+total+" (частину знято)",
                    "Постав світло на темні ділянки вулиць");
            } else {
                lore=List.of("Ліхтарів на місці · "+standing+"/"+total,
                    "Освітлені шляхи стримують нічний спавн біля дзвона");
            }
            menu.button(21,Material.LANTERN,"Село освітлено",lore,null);
            return;
        }
        if (order!=null) {
            menu.button(21,Material.LANTERN,"Освітити село",
                List.of("Поступ · "+order.done()+"/"+order.spec().goal(),"Натисни, щоб відкрити картку контракту"),
                ()->details(p,order.id(),pool));
            return;
        }
        menu.button(21,Material.LANTERN,"Освітити село",
            List.of(lighting.places()+" точок · еквівалент "+lighting.emeralds()+" смарагдів із фонду",
                "Дешевша альтернатива найму голема",
                "Став смолоскипи або ліхтарі біля доріг",
                "Натисни, щоб відкрити контракт"),()->{
            var bell=villageBells.get(pool);
            if (bell==null) {
                p.sendMessage("Спочатку відкрий дошку через дзвін цього села.");
                return;
            }
            var area=new Templates.Point(bell.world(),bell.x(),bell.y(),bell.z(),lighting.radius());
            if (!area.contains(p.getLocation())) {
                p.sendMessage("Відкрий дошку біля дзвона цього села.");
                return;
            }
            run(p,()->store.publishLighting(pool,lighting,area.encode(),itemValues),id->details(p,id,pool));
        });
    }

    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void onLightPlaced(org.bukkit.event.block.BlockPlaceEvent event) {
        if (lighting==null || !event.canBuild()) return;
        var p=event.getPlayer();
        var order=tracking.get(p.getUniqueId());
        if (order==null || order.spec().kind()!=Spec.Kind.LIGHT || !open(order)) return;
        var block=event.getBlockPlaced();
        if (!Lighting.isLightBlock(block.getType())) return;
        if (!Templates.Point.read(order.spec().destination()).contains(block.getLocation())) return;
        int highest=block.getWorld().getHighestBlockYAt(block.getX(),block.getZ(),HeightMap.MOTION_BLOCKING_NO_LEAVES);
        if (block.getLightFromSky()<8 && block.getY()<highest-1) return;
        String actor=actor(p),world=block.getWorld().getName();
        int x=block.getX(),y=block.getY(),z=block.getZ();
        run(p,()->store.lightPlace(order.id(),actor,world,x,y,z,lighting.spacing()),res->{
            if (res.added()==0) {
                p.sendMessage(Component.text("Це світло надто близько до вже зарахованої точки (крок ≥ "
                    +lighting.spacing()+" бл.).",NamedTextColor.YELLOW));
            } else if (res.completed()) {
                tracking.remove(p.getUniqueId());
                p.playSound(p.getLocation(),Sound.ENTITY_PLAYER_LEVELUP,0.7f,1.2f);
                p.sendMessage(Component.text("Село освітлено ("+res.done()+"/"+res.goal()
                    +")! Нагорода на «Моєму рахунку».",NamedTextColor.GREEN));
            } else {
                p.playSound(p.getLocation(),Sound.BLOCK_LANTERN_PLACE,0.8f,1.0f);
                p.sendMessage(Component.text("Зараховано точку освітлення ("+res.done()+"/"+res.goal()+").",
                    NamedTextColor.GREEN));
            }
        });
    }

    private static List<String> watchLines(OrderStore.WatchDuty duty,String trouble) {
        if (duty==null) return List.of("Вартовий голем захищає селян від нальотчиків", "Село видає хліб на кожну зміну", "Натисни, щоб переглянути умови найму");
        long left=duty.until()-Instant.now().getEpochSecond();
        if (left>0)
            return List.of(trouble==null ? "Вартовий голем на посту" : trouble, "Громада видала хліб на зміну", "Наступна зміна · "+timeLeft(left));
        if (duty.until()==0) return List.of(Services.Watch.Event.PAUSED.message,"Поповни запас хліба, щоб голем повернувся","Натисни, щоб поповнити комору хлібом");
        return List.of("Зміна скінчилася", "Громада перевіряє запас хліба");
    }
    private void hireWatch(Player p,String pool) {
        String refusal=watchRefusal(pool);
        if (refusal!=null) {
            p.sendMessage(refusal+".");
            return;
        }
        String actor=actor(p);
        runRead(p,()->services.guard().cheaper(Services.off(store,pool,actor,haulConfig)),guard->hireWatch(p,pool,guard));
    }
    private void hireWatch(Player p,String pool,Services.Watch guard) {
        String actor=actor(p);
        var price=Map.of(Services.EMERALD,guard.emeralds());
        var lines=new ArrayList<Component>();
        lines.add(line("Найм вартового голема",NamedTextColor.WHITE));
        lines.addAll(priceLines(price));
        lines.add(line("На зміну село видає хліб × "+guard.bread(),NamedTextColor.GRAY));
        lines.add(line("За нестачі хліба голем залишає пост",NamedTextColor.GRAY));
        confirmService(p,new ItemStack(Material.SHIELD),lines,price,()->goods(p,pool),
            ()->{store.checkWatchHire(pool,guard);return null;},
            ()->{
                // The village may have changed, or been left behind, while the price was on the screen.
                String late=watchRefusal(pool);
                if (late!=null) {
                    refused(p,new IllegalArgumentException(late+"."),true);
                    return;
                }
                submit(()->{
                    store.hireWatch(pool,actor,guard,services.news()==null?0:services.news().audienceSeconds());
                    return store.activeWatch();
                },duties->{activeWatch=duties;syncWatchGolems();deliverNotices(p);},e->refused(p,e,true));
            });
    }
    private static final double CONTRACT_REACH=48;
    /** Players whose villager is being hired right now: one paid contract must not hire two. */
    private final Set<UUID> hiring=new HashSet<>();
    /** A villager that has reserved a workstation is about to get its job for free, and only it can give the block back. */
    private static boolean jobless(Villager villager) {
        return villager.isValid() && villager.isAdult() && !villager.isTrading() && villager.getProfession()==Villager.Profession.NONE
            && villager.getMemory(MemoryKey.POTENTIAL_JOB_SITE)==null;
    }
    private record Hiring(boolean paid,Services.Contract terms) {}
    /** Only villagers near the player count, so nobody hires by opening a board from afar. */
    private void contracts(Player p,String pool) {
        if (!VillageFunds.inside(p.getLocation(),pool)) {
            p.sendMessage("Контракти укладають на місці. Прийди в «"+poolDisplayName(pool)+"».");
            return;
        }
        var at=p.getLocation();
        var villagers=p.getNearbyEntities(CONTRACT_REACH,CONTRACT_REACH,CONTRACT_REACH).stream()
            .filter(Villager.class::isInstance).map(Villager.class::cast).filter(v->v.isValid() && v.isAdult())
            // The search above is a box; the promise is a distance.
            .filter(v->v.getLocation().distanceSquared(at)<=CONTRACT_REACH*CONTRACT_REACH).toList();
        var free=villagers.stream().filter(OrdersModule::jobless)
            .min(Comparator.comparingDouble(v->v.getLocation().distanceSquared(at))).orElse(null);
        String actor=actor(p);
        runRead(p,()->new Hiring(store.openContract(pool,actor)>0,services.contract().cheaper(Services.off(store,pool,actor,haulConfig))),hire->{
            if (!p.isOnline()) return;
            boolean paid=hire.paid();
            var price=paid ? Map.<String,Integer>of() : Map.of(Services.EMERALD,hire.terms().emeralds());
            var menu=new OrdersMenu("Контракт на професію",27);
            var jobs=Services.Contract.JOBS;
            for (int i=0;i<jobs.size();i++) {
                var job=jobs.get(i);
                var profession=Registry.VILLAGER_PROFESSION.get(NamespacedKey.minecraft(job.profession()));
                if (profession==null) continue;
                var lines=new ArrayList<Component>();
                lines.add(label(Component.translatable(profession.translationKey())));
                lines.add(line("Поруч уже працює: "+villagers.stream().filter(v->v.getProfession()==profession).count(),NamedTextColor.GRAY));
                lines.addAll(priceLines(price));
                if (paid) lines.add(line("Контракт уже оплачено",NamedTextColor.GREEN));
                if (free==null) lines.add(line("Поруч немає вільного дорослого селянина",NamedTextColor.RED));
                menu.button(i<9 ? i : i+2,Templates.material(job.workstation()),lines,
                    free==null ? null : ()->signContract(p,pool,job,profession,free,price,hire.terms()));
            }
            menu.button(22,Material.ARROW,"До послуг",List.of(),()->goods(p,pool));
            menu.button(26,Material.BOOK,"Як це працює",List.of("Контракт дістає найближчий вільний селянин.",
                "Робота лишається, навіть якщо робочий блок приберуть.","Новий товар з’являється лише біля робочого блока.",
                "Робочий блок і без контракту дає ту саму роботу","безплатно, але селянин обирає сам."),null);
            menu.open(p);
        });
    }
    private void signContract(Player p,String pool,Services.Contract.Job job,Villager.Profession profession,Villager villager,Map<String,Integer> price,
                              Services.Contract terms) {
        String actor=actor(p);
        var lines=new ArrayList<Component>();
        lines.add(line("Контракт: ",NamedTextColor.WHITE).append(Component.translatable(profession.translationKey())));
        lines.add(line("Дістане: ",NamedTextColor.GRAY).append(VillageMerchants.title(villager)));
        lines.addAll(priceLines(price));
        confirmService(p,new ItemStack(Templates.material(job.workstation())),lines,price,()->contracts(p,pool),
            ()->{
                String req=services.contract().requiresProject();
                if (!req.isEmpty() && !store.hasCompletedProject(pool,req))
                    throw new IllegalArgumentException("Контракт на професію відкривається після будівництва «"+projectTitle(req)+"».");
                store.checkContract(pool,job.profession());
                return null;
            },()->{
                if (!jobless(villager)) {
                    refused(p,new IllegalArgumentException("Цей селянин уже має роботу або пішов."),true);
                    return;
                }
                if (!hiring.add(p.getUniqueId())) return;
                submit(()->store.signContract(pool,actor,job.profession(),terms),id->{
                    // The payment took a moment; a contract nobody could take stays paid for the next villager.
                    if (!jobless(villager)) {
                        hiring.remove(p.getUniqueId());
                        p.sendMessage("Селянин саме знайшов іншу роботу. Контракт оплачено: обери для нього когось іншого в «Послугах села».");
                        return;
                    }
                    employ(villager,profession);
                    submit(()->{store.fulfilContract(id);return null;},done->hiring.remove(p.getUniqueId()),
                        e->{hiring.remove(p.getUniqueId());logFailure(e);});
                    p.sendMessage(VillageMerchants.title(villager).append(Component.text(" тепер працює: ",NamedTextColor.GREEN))
                        .append(Component.translatable(profession.translationKey())).append(Component.text(". Постав поруч ",NamedTextColor.GREEN))
                        .append(Component.translatable(Templates.material(job.workstation()).translationKey()))
                        .append(Component.text(", щоб товар поновлювався.",NamedTextColor.GREEN)));
                },e->{hiring.remove(p.getUniqueId());refused(p,e,true);});
            });
    }
    private static void employ(Villager villager,Villager.Profession profession) {
        villager.setProfession(profession);
        // The game takes a job away from a villager without a workstation only while it has no experience.
        villager.setVillagerExperience(Math.max(1,villager.getVillagerExperience()));
        // Crossing the age boundary is the only way in the API to rebuild the brain; the old one looks for any workstation.
        villager.setAge(-1);
        villager.setAge(0);
        villager.getWorld().spawnParticle(Particle.HAPPY_VILLAGER,villager.getLocation().add(0,1.2,0),12,0.4,0.5,0.4);
        villager.getWorld().playSound(villager.getLocation(),Sound.ENTITY_VILLAGER_YES,1f,1f);
    }
    private static List<Component> conditionLines(Services.Good good,Services.Condition condition) {
        if (condition.state()==Services.State.WORKING) return List.of(line("Доступно",NamedTextColor.GREEN));
        if (condition.state()==Services.State.LAST) return List.of(line("Доступно · запас добігає кінця",NamedTextColor.YELLOW));
        var lines=new ArrayList<Component>();
        String said=good.voice().lacking().getOrDefault(condition.item(),"");
        lines.add(said.isEmpty() ? line("Робота стоїть, бракує вільного запасу: ",NamedTextColor.RED)
            .append(Items.name(condition.item())) : line(said,NamedTextColor.RED));
        if (!condition.why().isEmpty()) lines.add(line(condition.why(),NamedTextColor.GRAY));
        lines.add(line(Services.advice(condition.wanted()),NamedTextColor.GRAY));
        return lines;
    }
    private static Map<String,Integer> fee(Services.Good good) {
        return good.emeralds()>0 ? Map.of(Services.EMERALD,good.emeralds()) : Map.of();
    }
    private static List<Component> goodLines(Services.Good good) {
        var lines=new ArrayList<Component>();
        lines.add(line(good.title(),NamedTextColor.WHITE));
        lines.add(line("Отримаєш: ",NamedTextColor.GRAY).append(Items.count(good.output(),good.amount())));
        lines.addAll(priceLines(fee(good)));
        if (!good.stock().isEmpty()) {
            lines.add(line("Громада дасть матеріали:",NamedTextColor.GRAY));
            good.stock().forEach((item,n)->lines.add(line("  ",NamedTextColor.GRAY).append(Items.count(item,n))));
        }
        lines.add(duration(good.seconds()));
        return lines;
    }
    /** The menu shows a good with the discount already taken; the order works it out again from the full price. */
    private Services.Good configured(Services.Good shown) {
        return services.goods().stream().filter(good->good.id().equals(shown.id())).findFirst().orElse(shown);
    }
    private void orderGood(Player p,String pool,Services.Good good) {
        String actor=actor(p);
        runRead(p,()->{services.checkGood(store,engine,pool,actor,good);return null;},unused->
            confirmService(p,new ItemStack(Templates.material(good.output())),goodLines(good),fee(good),()->goods(p,pool),
                ()->{services.checkGood(store,engine,pool,actor,good);return null;},
                ()->submit(()->services.orderGood(store,engine,pool,actor,configured(good),haulConfig),id->ordered(p,good.seconds()),e->refused(p,e,true))));
    }
    private void orderMerchant(Player p,String pool,VillageMerchants.Offer offer,Runnable back) {
        if (!offer.isCurrent(p)) {
            report(p,new IllegalArgumentException("Пропозиція змінилася або торговець зараз недоступний."));
            back.run();
            return;
        }
        var quote=offer.terms();
        String buyer=actor(p);
        var lines=new ArrayList<Component>();
        lines.add(label(Component.text("Відкладена угода")));
        lines.add(Items.count(quote.output(),quote.amount()));
        lines.addAll(priceLines(quote.price()));
        lines.add(duration(merchants.waitSeconds()));
        lines.add(line("Спільний запас із торговцем: списує 1 од. одразу",NamedTextColor.GRAY));
        confirmService(p,Items.stack(quote.output()),lines,quote.price(),back,
            ()->{store.checkMerchantOrder(pool,quote,merchants);return null;},()->{
                String err=offer.reserve(p);
                if (err!=null) {
                    refused(p,new IllegalArgumentException(err),true);
                    return;
                }
                submit(()->store.startMerchantOrder(pool,buyer,quote,merchants),id->{
                    ordered(p,merchants.waitSeconds());
                    p.playSound(p.getLocation(),Sound.ENTITY_VILLAGER_YES,0.7f,1.0f);
                },e->{
                    offer.release();
                    refused(p,e,true);
                });
            });
    }

    @EventHandler(ignoreCancelled=true)
    public void onMerchantTrade(PlayerTradeEvent e) {
        if (e.getVillager() instanceof Villager villager
            && VillageMerchants.matchesLiveExhausted(villager,e.getTrade())) {
            e.setCancelled(true);
            e.getPlayer().sendMessage(Component.text("Партію вже розпродано: останній товар щойно замовили через дошку.",
                NamedTextColor.RED));
            e.getPlayer().closeInventory();
        }
    }

    private static void ordered(Player p,long seconds) {
        p.sendMessage(Component.text("Замовлення прийнято. Результат буде на «Моєму рахунку» через "+timeLeft(seconds)
            +", навіть якщо ти вийдеш із гри.",NamedTextColor.GREEN));
    }

    /** moved: the player has already put something on the account for this and must learn that it is still there. */
    private void refused(Player p,Exception error,boolean moved) {
        report(p,error);
        if (moved) kept(p);
    }
    private static void kept(Player p) { p.sendMessage("Нічого не списано. Внесені предмети чекають на «Моєму рахунку»."); }

    /** The last screen before paying. check refuses again before anything is taken from the player. */
    private void confirmService(Player p,ItemStack icon,List<Component> lines,Map<String,Integer> price,Runnable back,
                                OrderStore.Work<?> check,Runnable paid) {
        if (!p.isOnline()) return;
        var menu=new OrdersMenu("Підтвердження",27);
        menu.button(4,icon,lines,null);
        menu.button(18,Material.ARROW,"Назад",List.of(),back);
        menu.button(22,Material.LIME_DYE,"Підтвердити",
            List.of("Спершу бере з «Мого рахунку», решту — з інвентаря.","Оплата не повертається."),()->{
                p.closeInventory();
                prepay(p,price,check,false,paid);
            });
        menu.open(p);
    }
    /** Tops the account up from the inventory, one stack per transfer, and goes on only when everything is there. */
    private void prepay(Player p,Map<String,Integer> price,OrderStore.Work<?> check,boolean moved,Runnable paid) {
        String actor=actor(p);
        submitRead(()->{check.run();return store.wallet(actor);},rows->{
            if (!p.isOnline()) return;
            var owned=new HashMap<String,Long>();
            rows.forEach(row->owned.put(row.item(),row.quantity()));
            Component lacking=null;
            String next=null;
            int move=0;
            for (var part:price.entrySet()) {
                int missing=(int)Math.max(0,part.getValue()-owned.getOrDefault(part.getKey(),0L));
                if (missing==0) continue;
                var plain=Items.stack(part.getKey());
                int held=0;
                for (var stack:p.getInventory().getStorageContents()) if (stack!=null && stack.isSimilar(plain)) held+=stack.getAmount();
                if (held<missing) lacking=(lacking==null ? Component.text("Бракує: ") : lacking.append(Component.text(", ")))
                    .append(Items.count(part.getKey(),missing-held));
                else if (next==null) {next=part.getKey();move=Math.min(missing,plain.getMaxStackSize());}
            }
            if (lacking!=null) {
                p.sendMessage(lacking.append(Component.text(".")));
                if (moved) kept(p);
                return;
            }
            try {
                if (next==null) paid.run();
                else transfer(p,next,move,true,()->prepay(p,price,check,true,paid),
                    ()->refused(p,new IllegalArgumentException("Предмети в інвентарі змінилися."),moved));
            } catch (IllegalArgumentException error) {refused(p,error,moved);}
        },e->refused(p,e,moved));
    }

    private List<Component> offerLines(Spec spec,OrderStore.Terms terms,Component status) {
        var lines=new ArrayList<Component>();
        lines.add(label(Component.text(spec.title())));
        tierLine(spec).ifPresent(lines::add);
        lines.add(itemCount(Templates.material(spec.itemKey()),spec.goal()));
        if (!spec.reason().isEmpty()) lines.add(line(spec.reason(),NamedTextColor.AQUA));
        lines.add(rewardText("Нагорода: ",spec.amount(),spec));
        lines.addAll(bonusLines(terms));
        lines.add(status);
        return lines;
    }

    private void personalOffer(Player p,String pool,OrderEngine.Offer offer) {
        var menu=new OrdersMenu("Особиста пропозиція",27);
        var spec=offer.spec();
        menu.button(4,Material.PAPER,offerLines(spec,offer.terms(),
            line("Строк після прийняття: "+spec.hours()+" год",NamedTextColor.GRAY)),null);
        menu.button(18,Material.ARROW,"До дошки",List.of(),()->list(p,0,pool));
        menu.button(22,Material.LIME_DYE,"Прийняти",List.of("Замовлення стане доступним лише тобі"),()->{
            p.closeInventory();
            String owner=actor(p);
            run(p,()->engine.acceptPersonal(store,pool,owner,personal,offer),id->{
                if (!p.isOnline()) return;
                if (id==null) {p.sendMessage("Пропозиція змінилася. Переглянь дошку ще раз.");list(p,0,pool);}
                else details(p,id,pool);
            });
        });
        menu.open(p);
    }
    /** The player's own requests first, then the shared cards. */
    private List<OrderStore.Order> visible(String pool,String viewer) throws java.sql.SQLException {
        var result=new ArrayList<>(store.personal(pool,viewer));
        result.addAll(store.board(0,pool));
        return result;
    }
    private List<Component> standingLines(OrderStore.Standing s,int rank) {
        var lines=new ArrayList<Component>();
        lines.add(line("Твоя репутація тут: "+(s.rank()==null?"Чужинець":s.rank().name()),NamedTextColor.WHITE));
        lines.add(line("Очки репутації: "+s.items(),NamedTextColor.GRAY));
        if (s.next()!=null) lines.add(line("До рангу «"+s.next().name()+"»: "+(s.next().items()-s.items()),NamedTextColor.GRAY));
        int off=store.rules().discount(rank);
        if (off>0) lines.add(line("Знижка на послуги: "+off+"%",NamedTextColor.GREEN));
        if (s.today()!=Integer.MAX_VALUE) lines.add(line("Сьогодні ще можна здати: "+s.today(),NamedTextColor.GOLD));
        if (store.rules().itemPoints()>0) lines.add(line("Один ресурс дає до "+store.rules().itemPoints()+" очок на добу",NamedTextColor.GRAY));
        if (s.next()!=null) for (String gain:gains(rank+1)) lines.add(line("«"+s.next().name()+"» відкриє: "+gain,NamedTextColor.AQUA));
        return lines;
    }
    /** What becomes possible exactly at this rank. */
    private List<String> gains(int rank) {
        var gains=new ArrayList<String>();
        if (store.rules().discount(rank)>store.rules().discount(rank-1)) gains.add("знижку "+store.rules().discount(rank)+"%");
        ventures.expeditions().minRank().entrySet().stream().filter(entry->entry.getValue()==rank).sorted(Map.Entry.comparingByKey())
            .forEach(entry->gains.add("експедиції «"+entry.getKey().title+"»"));
        if (personal.specialRank()==rank && !personal.specialAmounts().isEmpty()) gains.add("прохання старости");
        if (personal.trust().bookRank()==rank) gains.add("книгу за прохання старости");
        long wares=trustShop.wares().stream().filter(ware->ware.rank()==rank).count();
        if (wares>0) gains.add("товари для своїх: "+wares);
        if (trustShop.manuscripts()!=null && trustShop.manuscripts().rank()==rank) gains.add("рукописи місцевої школи");
        return gains;
    }

    private void trustShop(Player p,String pool) {
        String actor=actor(p);
        runRead(p,()->{
            var waits=new HashMap<String,Long>();
            for (var ware:trustShop.wares()) waits.put(ware.good().id(),store.serviceWait(pool,actor,ware.good().id(),ware.everySeconds()));
            return new Shop(store.villageTrade(pool),store.rankIndex(pool,actor),Services.off(store,pool,actor,haulConfig),
                store.pendingWork(pool,actor),waits);
        },shop->{
            if (!p.isOnline()) return;
            var menu=new OrdersMenu("Крамниця для своїх",54);
            var wares=trustShop.offered(shop.trade(),Items::anvilCost);
            for (int i=0;i<Math.min(45,wares.size());i++) {
                var ware=wares.get(i);
                var good=ware.good().cheaper(shop.off());
                Long ready=shop.pending().get(good.id());
                long wait=shop.waits().getOrDefault(good.id(),0L);
                boolean known=shop.rank()>=ware.rank();
                var lines=goodLines(good);
                lines.add(1,!known ? line("Потрібен ранг «"+rankName(ware.rank())+"»",NamedTextColor.RED)
                    : ready!=null ? line("Виконується · "+timeLeft(ready-Instant.now().getEpochSecond()),NamedTextColor.YELLOW)
                    : wait>0 ? line("Знову через "+timeLeft(wait),NamedTextColor.YELLOW) : line("Доступно",NamedTextColor.GREEN));
                var icon=known ? Items.stack(good.output()) : new ItemStack(Material.GRAY_DYE);
                menu.button(i,icon,lines,known && ready==null && wait<=0 ? ()->orderWare(p,pool,ware,good) : null);
            }
            menu.button(49,Material.OAK_SIGN,"До послуг",List.of(),()->goods(p,pool));
            menu.open(p);
        });
    }
    private record Shop(VillageTrade trade,int rank,int off,Map<String,Long> pending,Map<String,Long> waits) {}
    private void orderWare(Player p,String pool,TrustShop.Ware ware,Services.Good shown) {
        requireHere(p,pool);
        String actor=actor(p);
        runRead(p,()->{TrustShop.check(store,engine,services,pool,actor,ware);return null;},unused->
            confirmService(p,Items.stack(shown.output()),goodLines(shown),fee(shown),()->trustShop(p,pool),
                ()->{TrustShop.check(store,engine,services,pool,actor,ware);return null;},
                ()->submit(()->TrustShop.order(store,engine,services,pool,actor,ware,haulConfig),id->ordered(p,shown.seconds()),e->refused(p,e,true))));
    }

    private void settlementFund(Player p,String pool,int page) {
        String actor=actor(p);
        wake(p,pool);
        // Books belong to the scriptorium; a fund could do nothing with them.
        runRead(p,()->{
            var fundRows=store.wallet(OrderStore.fund(pool));
            var personalRows=store.wallet(actor).stream().filter(row->!Book.is(row.item())).toList();
            var rooms=new HashMap<String,OrderStore.Room>();
            for (var row:fundRows) rooms.put(row.item(),engine.room(store,pool,row.item()));
            for (var row:personalRows.stream().skip(page*27L).limit(27).toList())
                if (!rooms.containsKey(row.item())) rooms.put(row.item(),engine.room(store,pool,row.item()));
            return new FundView(fundRows,personalRows,store.consumed(pool),
                engine.needs(store,pool),engine.nextUse(store,pool),rooms,engine.expanded(store,pool),engine.canExpand(store,pool));
        }, view->{
            if (!p.isOnline()) return;
            var menu=new OrdersMenu("Запаси й пожертви",36);
            var stock=new ArrayList<Component>();
            stock.add(label(Component.text("Вільні запаси фонду")));
            if (p.hasPermission("orders.admin")) stock.add(line("ID: "+pool,NamedTextColor.DARK_GRAY));
            if (view.expanded()) stock.add(line("«"+project.title()+"» розширює склад (+"+project.stockBonusPercent()+"%)",NamedTextColor.GREEN));
            if (view.stock().isEmpty()) stock.add(line("Вільних запасів немає.",NamedTextColor.GRAY));
            // What the settlement is about to use up comes first, so that a long list does not hide it.
            var needs=view.nextUse()>0?view.needs():Map.<String,Integer>of();
            view.stock().stream().sorted(Comparator.comparing(row->!needs.containsKey(row.item()))).limit(10).forEach(row->{
                var room=view.rooms().get(row.item());
                var text=line("",NamedTextColor.GRAY).append(itemCount(Templates.material(row.item()),row.quantity()));
                if (room.limit()>0) text=text.append(line(" / "+room.limit(),NamedTextColor.DARK_GRAY));
                if (room.limit()>0 && room.stock()>=room.limit()) text=text.append(line(" · ПОВНИЙ",NamedTextColor.RED));
                if (needs.containsKey(row.item())) text=text.append(line(" · піде "+needs.get(row.item()),NamedTextColor.YELLOW));
                stock.add(text);
            });
            if (view.stock().size()>10) stock.add(line("Ще видів: "+(view.stock().size()-10),NamedTextColor.GRAY));
            if (!needs.isEmpty()) stock.add(line("Наступні витрати громади · "
                +timeLeft(view.nextUse()-Instant.now().getEpochSecond()),NamedTextColor.YELLOW));
            if (!view.used().isEmpty()) {
                stock.add(line("Громада витратила за добу",NamedTextColor.YELLOW));
                view.used().stream().limit(8).forEach(row->
                    stock.add(line("",NamedTextColor.GRAY).append(itemCount(Templates.material(row.item()),row.quantity()))));
            }
            menu.button(28,Material.BARREL,stock,null);
            for (int i=0;i<27 && page*27+i<view.personal().size();i++) {
                var row=view.personal().get(page*27+i);
                var item=Templates.material(row.item());
                var room=view.rooms().get(row.item());
                var lore=new ArrayList<Component>();
                lore.add(label(itemCount(item,row.quantity())));
                if (room.limit()>0) lore.add(line("На складі: "+room.stock()+" / "+room.limit(),NamedTextColor.GRAY));
                if (room.limit()>0 && room.taken()>0) lore.add(line("Під відкриті замовлення: "+room.taken(),NamedTextColor.GRAY));
                if (room.free()<=0) {
                    lore.add(line(room.stock()>=room.limit() ? "Склад заповнений" : "Вільного місця немає",NamedTextColor.RED));
                    if (view.canExpand()) lore.add(line("Збудуйте «"+project.title()+"», щоб розширити склад",NamedTextColor.GRAY));
                    menu.button(i,item,lore,()->p.sendMessage(Component.text(room.refusal(),NamedTextColor.RED)));
                } else {
                    int max=(int)Math.min(Math.min(Integer.MAX_VALUE,row.quantity()),room.free());
                    if (room.limit()>0) lore.add(line("Вільне місце: "+room.free(),NamedTextColor.GREEN));
                    lore.add(line("Пожертвувати: нагороди не буде",NamedTextColor.RED));
                    menu.button(i,item,lore,()->
                        quantity(p,"Пожертвувати",item,max,1,"Це подарунок фонду, нагороди не буде",n->run(p,()->{
                            store.fund(actor,pool,row.item(),n,engine.storageLimit(store,pool,row.item()));
                            return n;
                        },value->p.sendMessage(Component.text("Пожертвувано фонду: ").append(itemCount(item,value)))),()->settlementFund(p,pool,page)));
                }
            }
            menu.button(29,Material.HOPPER,"Покласти з руки на рахунок",
                List.of("Щоб потім пожертвувати.","Здати замовлення можна в його картці."),()->{
                    var hand=p.getInventory().getItemInMainHand();
                    if (hand.getType().isAir()) throw new IllegalArgumentException("Візьми предмет у головну руку.");
                    var item=hand.getType();
                    transfer(p,item,hand.getAmount(),()->settlementFund(p,pool,page));
                });
            menu.button(31,Material.OAK_SIGN,"До дошки",List.of(),()->list(p,0,pool));
            if (page>0) menu.button(27,Material.ARROW,"Назад",List.of(),()->settlementFund(p,pool,page-1));
            if ((page+1)*27<view.personal().size()) menu.button(35,Material.ARROW,"Далі",List.of(),()->settlementFund(p,pool,page+1));
            menu.open(p);
        });
    }
    private record FundView(List<OrderStore.Balance> stock,List<OrderStore.Balance> personal,
                            List<OrderStore.Balance> used,Map<String,Integer> needs,long nextUse,
                            Map<String,OrderStore.Room> rooms,boolean expanded,boolean canExpand) {}

    private void openSettlementBoard(Player p,String pool, Map<String,Integer> starterStock) {
        String viewer=actor(p);
        run(p,()->{
            store.registerSettlement(pool);
            if (store.grantVillageStock(pool,starterStock)) engine.refill(store,pool);
            engine.wake(store,pool);
            store.visit(viewer,pool);
            return pool;
        },id->{
            if (id!=null && id.startsWith("v-")) syncBlueMapVillages();
            if(p.isOnline())list(p,0,id);
        });
    }

    /** Queued ahead of whatever is about to be shown, so nobody reads the board of a settlement that is behind. null means all of them. */
    private void wake(Player p,String pool) {
        if (pool==null ? !engine.resting().isEmpty() : engine.rests(pool)) run(p,()->{
            if (pool==null) services.catchUp(store,engine,sharedPool()); else engine.wake(store,pool);
            return null;
        },unused->{});
    }

    /** A board with no pool of its own offers the shared orders, never other villages'. */
    private String sharedPool() { return rotation.pool().isEmpty() ? "system" : rotation.pool(); }

    /** Sneaking with a wanted item hands the stack in at once; anything else opens the board. */
    private void useBoard(Player p,Block board,String boundPool,Map<String,Integer> starterStock) {
        String pool=boundPool==null?sharedPool():boundPool;
        if (pool.startsWith("v-")) merchantBoards.put(p.getUniqueId(),new MerchantBoard(pool,board.getLocation()));
        else merchantBoards.remove(p.getUniqueId());
        var hand=p.getInventory().getItemInMainHand();
        var type=hand.getType();
        if (!p.isSneaking() || type.isAir() || !hand.isSimilar(new ItemStack(type))) {
            openSettlementBoard(p,pool,starterStock);return;
        }
        try {requireHere(p,pool);} catch (IllegalArgumentException error) {report(p,error);return;}
        String viewer=actor(p);
        run(p,()->{
            store.registerSettlement(pool);
            if (store.grantVillageStock(pool,starterStock)) engine.refill(store,pool);
            engine.wake(store,pool);
            var wanted=visible(pool,viewer).stream()
                .filter(o->o.spec().itemSubmission() && o.spec().itemKey().equals(type.name())).toList();
            if (wanted.isEmpty()) store.visit(viewer,pool);
            // An expedition has its own pace, so a spent daily limit does not close it.
            var ready=new ArrayList<OrderStore.Order>();
            for (var order:wanted) if (store.allowance(order,viewer)>0) ready.add(order);
            return new Matches(ready.isEmpty()?wanted:ready,ready.isEmpty() && !wanted.isEmpty()?0:1);
        },found->{
            var matches=found.orders();
            if (!p.isOnline()) return;
            if (matches.isEmpty()) {
                p.sendMessage("Тут немає замовлення на цей предмет.");list(p,0,pool);return;
            }
            var chosen=tracking.get(p.getUniqueId());
            var order=matches.stream().filter(o->chosen!=null && o.id()==chosen.id()).findFirst().orElse(matches.getFirst());
            if (found.allowed()<1) {p.sendMessage("Сьогодні це поселення більше від тебе не прийме. Повернися пізніше.");return;}
            quoteQuickHandIn(p,board,order,type);
        });
    }

    private record Matches(List<OrderStore.Order> orders,int allowed) {}
    private record Pending(Location board,long order,Material item,OrderStore.HandInQuote quote,long clicked) {}
    private final Map<UUID,Pending> pending=new HashMap<>();

    /** True on the second click. A held button repeats every 200 ms, which must not count as one. */
    private boolean confirmed(Player p,Block board,OrderStore.Order order,Material item,OrderStore.HandInQuote quote) {
        long now=System.currentTimeMillis();
        var last=pending.get(p.getUniqueId());
        boolean same=last!=null && last.board().equals(board.getLocation()) && last.order()==order.id()
            && last.item()==item && last.quote().equals(quote) && now-last.clicked()<5000;
        if (same && now-last.clicked()>400) {pending.remove(p.getUniqueId());return true;}
        pending.put(p.getUniqueId(),new Pending(board.getLocation(),order.id(),item,quote,now));
        if (!same) {
            p.sendMessage(Component.text("#"+order.id()+" · Клікни ще раз: здати ",NamedTextColor.YELLOW)
                .append(itemCount(item,quote.quantity())).append(rewardText(" · отримаєш ",quote.reward(),order.spec())));
        }
        return false;
    }

    private void quoteQuickHandIn(Player p,Block board,OrderStore.Order order,Material item) {
        var hand=p.getInventory().getItemInMainHand();
        if (!hand.isSimilar(new ItemStack(item))) return;
        int amount=hand.getAmount();
        String actor=actor(p);
        run(p,()->store.quoteHandIn(order.id(),actor,amount),quote->{
            if (!p.isOnline()) return;
            var currentHand=p.getInventory().getItemInMainHand();
            if (!currentHand.isSimilar(new ItemStack(item)) || currentHand.getAmount()!=amount) {
                pending.remove(p.getUniqueId());
                p.sendMessage("Стак змінився. Натисни дошку ще раз.");
                return;
            }
            if (quote.quantity()<1) {
                pending.remove(p.getUniqueId());
                p.sendMessage("Цього внеску замало для виплати. Перевір залишок і добовий ліміт.");
                return;
            }
            if (!confirmed(p,board,order,item,quote)) return;
            try {
                transfer(p,item,quote.quantity(),()->run(p,()->{
                    var current=store.order(order.id());
                    if (!open(current)) return new QuickResult(null,null);
                    var updated=store.quoteHandIn(order.id(),actor,quote.quantity());
                    if (!updated.equals(quote)) return new QuickResult(null,updated);
                    return new QuickResult(give(order.id(),actor,current.spec().kind(),quote.quantity()),null);
                },result->{
                    if (result.given()!=null) {announce(p,result.given());return;}
                    p.sendMessage("Умови змінилися. Предмети на «Моєму рахунку».");
                    if (result.updated()!=null && result.updated().quantity()>0)
                        p.sendMessage(Component.text("Нова пропозиція для #"+order.id()+": ")
                            .append(itemCount(item,result.updated().quantity()))
                            .append(rewardText(" · отримаєш ",result.updated().reward(),order.spec())));
                }));
            } catch (IllegalArgumentException error) {report(p,error);}
        });
    }
    private record QuickResult(Given given,OrderStore.HandInQuote updated) {}

    /** Moves the held stack to the account and straight on into the order. */
    private void handIn(Player p,OrderStore.Order order) {
        String key=order.spec().itemKey();
        boolean isGroup=MaterialGroups.isGroup(key);
        var heldStack=p.getInventory().getItemInMainHand();
        Material resolved;
        if (isGroup) {
            if (heldStack.isEmpty() || !materialGroups.matches(key,heldStack.getType().name())) {
                String lbl=materialGroups.labelUk(key);
                p.sendMessage(Component.text("Візьми в головну руку відповідний предмет: "+(lbl!=null?lbl:key)));
                return;
            }
            resolved=heldStack.getType();
        } else {
            resolved=Templates.material(key);
        }
        final Material item=resolved;
        String actor=actor(p);
        // Ask first: items that would earn nothing must not leave the hand (except unstackables accumulating on account).
        runRead(p,()->{
            var current=store.order(order.id());
            return new long[]{store.minimum(current,actor),store.allowance(current,actor),
                open(current)?current.spec().goal()-current.done():0,store.quantity(actor,item.name())};
        },limits->{
            if (!p.isOnline()) return;
            int least=(int)limits[0], allowed=(int)limits[1], remaining=(int)limits[2];
            int onAccount=(int)Math.min(Integer.MAX_VALUE,limits[3]);
            if (remaining<1) {p.sendMessage("Це замовлення вже закрите. Предмети залишилися в тебе.");return;}
            if (allowed<1) {p.sendMessage("Сьогодні це поселення більше від тебе не прийме. Повернися пізніше.");return;}
            var hand=p.getInventory().getItemInMainHand();
            if (!hand.isSimilar(new ItemStack(item))) {
                p.sendMessage(Component.text("Візьми в головну руку: ").append(Component.translatable(item.translationKey())));return;
            }
            int held=hand.getAmount();
            int combined=Math.min(allowed,Math.min(held+onAccount,remaining));
            if (combined<1) return;
            String actual=isGroup?item.name():null;
            if (combined>=least) {
                int toDeposit=Math.min(held,Math.max(0,combined-onAccount));
                if (toDeposit>0) {
                    try { transfer(p,item,toDeposit,()->submitCombined(p,order,combined,actual)); }
                    catch (IllegalArgumentException error) { report(p,error); }
                } else {
                    submitCombined(p,order,combined,actual);
                }
                return;
            }
            if (item.getMaxStackSize()<least && held+onAccount<=remaining && held+onAccount<=allowed) {
                int total=onAccount+held;
                try {
                    transfer(p,item,held,()->p.sendMessage(Component.text("Покладено на «Мій рахунок» ("
                        +total+"/"+least+" для нагороди). Здай ще "+(least-total)+".",NamedTextColor.YELLOW)));
                } catch (IllegalArgumentException error) { report(p,error); }
                return;
            }
            p.sendMessage(allowed<least ? "Сьогодні тут можна здати ще "+allowed+", а для нагороди треба "+least+"." : "Замало для нагороди: потрібно щонайменше "+least+".");
        });
    }
    private void submitCombined(Player p,OrderStore.Order order,int wanted) {
        submitCombined(p,order,wanted,null);
    }
    private void submitCombined(Player p,OrderStore.Order order,int wanted,String actualItem) {
        String actor=actor(p);
        run(p,()->{
            var current=store.order(order.id());
            int n=actualItem==null
                ? Math.min(wanted,store.available(current,actor,false))
                : (int)Math.min(wanted,Math.min(store.quantity(actor,actualItem),
                    Math.min(store.allowance(current,actor),Math.max(0,current.spec().goal()-current.done()))));
            return n>0 ? give(order.id(),actor,current.spec().kind(),n,actualItem) : new Given(0,0,current,null);
        },given->{
            if (given.amount()<1) {p.sendMessage("Замовлення вже заповнене. Предмети лежать на «Моєму рахунку».");return;}
            announce(p,given);
        });
    }

    /** While a player looks at a board or bell, the action bar lists what it asks for. */
    private boolean preview(Player p) {
        var block=p.getTargetBlockExact(5);
        if (block==null) return false;
        String pool;
        boolean isSign=false;
        if (block.getType()==Material.BELL && plugin.getConfig().getBoolean("orders.village-bells", true)
                && block.getState() instanceof Bell bell) {
            pool=bell.getPersistentDataContainer().get(boardPoolKey,PersistentDataType.STRING);
            if (pool==null) {
                long nowMs=System.currentTimeMillis();
                var loc=block.getLocation();
                var cached=bellPools.get(loc);
                if (cached==null || nowMs>cached.untilMs()) {
                    var village=VillageFunds.find(block);
                    cached=village==null ? new CachedPool("",nowMs+5_000L) : new CachedPool(village.pool(),Long.MAX_VALUE);
                    bellPools.put(loc,cached);
                }
                pool=cached.pool();
            }
            if (pool.isEmpty()) pool=null;
        } else if (block.getState() instanceof Sign sign && sign.getPersistentDataContainer().has(boardKey,PersistentDataType.BYTE)) {
            pool=sign.getPersistentDataContainer().get(boardPoolKey,PersistentDataType.STRING);
            isSign=true;
        } else return false;
        String local=pool==null?sharedPool():pool;
        String viewer=actor(p);
        boolean signHint=isSign;
        wake(p,local);
        runRead(p,()->new PreviewView(visible(local,viewer),engine.workshop(store,local)),view->{
            if (!p.isOnline()) return;
            var rows=view.rows();
            var ws=view.workshop()==null ? null
                : OrderRotation.describeWorkshop(view.workshop(),rotation.carpentry().consumed(),Instant.now().getEpochSecond());
            if (rows.isEmpty()) {
                if (ws!=null && !ws.actionBar().isEmpty()) {
                    var wsColor=ws.state()==OrderRotation.WorkshopState.READY
                        ? NamedTextColor.GREEN : NamedTextColor.YELLOW;
                    p.sendActionBar(Component.text(ws.actionBar(),wsColor)
                        .append(Component.text("  ·  "+(signHint?"ПКМ: дошка":"Присядь + клік: дошка"),NamedTextColor.GRAY)));
                    return;
                }
                p.sendActionBar(Component.text(signHint
                    ? "Замовлень поки немає. Натисни ПКМ, щоб відкрити дошку."
                    : "Замовлень поки немає. Присядь і натисни, щоб відкрити дошку."));
                return;
            }
            Component text=Component.empty();
            for (int i=0;i<Math.min(3,rows.size());i++) {
                var o=rows.get(i);var target=targetName(o.spec());
                if (i>0) text=text.append(Component.text("  |  ",NamedTextColor.DARK_GRAY));
                text=text.append(target!=null?target:Component.text(o.spec().title()))
                    .append(Component.text(" "+o.done()+"/"+o.spec().goal(),NamedTextColor.YELLOW));
            }
            if (rows.size()>3) text=text.append(Component.text("  і ще "+(rows.size()-3),NamedTextColor.GRAY));
            if (ws!=null && ws.state()==OrderRotation.WorkshopState.WORKING)
                text=text.append(Component.text("  |  ",NamedTextColor.DARK_GRAY))
                    .append(Component.text(ws.actionBar(),NamedTextColor.AQUA));
            p.sendActionBar(text);
        });
        return true;
    }

    private record PreviewView(List<OrderStore.Order> rows,OrderRotation.Workshop workshop) {}

    private void playerOrders(Player player,int page,String boardPool) {
        Long selectedId=player.getPersistentDataContainer().get(selected,PersistentDataType.LONG);
        long tracked=selectedId==null?0:selectedId;
        String owner=actor(player);
        runRead(player,()->store.playerOrders(owner,tracked,page),rows->{
            if (!player.isOnline()) return;
            if (rows.isEmpty() && page>0) {
                playerOrders(player,page-1,boardPool);
                return;
            }
            var menu=new OrdersMenu("Мої замовлення · "+(page+1),36);
            for (int slot=0;slot<Math.min(27,rows.size());slot++) {
                var order=rows.get(slot);
                var lines=describe(order);
                lines.add(line(poolDisplayName(order.pool()),NamedTextColor.GRAY));
                if (order.id()==tracked) lines.add(line("Відстежується",NamedTextColor.AQUA));
                menu.button(slot,Material.PAPER,lines,()->details(player,order.id(),boardPool,
                    "До моїх замовлень",()->playerOrders(player,page,boardPool)));
            }
            if (rows.isEmpty()) menu.button(13,Material.MAP,"Активних замовлень немає",
                List.of("Прийми особисте прохання або почни виконувати замовлення з дошки."),null);
            if (page>0) menu.button(27,Material.ARROW,"Назад",List.of(),()->playerOrders(player,page-1,boardPool));
            menu.button(31,Material.OAK_SIGN,"До дошки",List.of(),()->list(player,0,boardPool));
            if (rows.size()>27) menu.button(35,Material.ARROW,"Далі",List.of(),()->playerOrders(player,page+1,boardPool));
            menu.open(player);
        });
    }

    private void details(Player p, long id, String backPool) {
        details(p,id,backPool,"До дошки",()->list(p,0,backPool));
    }

    private void details(Player p,long id,String backPool,String backLabel,Runnable back) {
        runRead(p, () -> new Own(store.order(id),store.kind(id),store.terms(id)), own -> {
            if (!p.isOnline()) return;
            var order=own.order();
            if (!open(order)) { p.sendMessage("Замовлення закрите."); back.run(); return; }
            var menu = new OrdersMenu("Замовлення #" + id,27);
            var card=describe(order);
            card.addAll(bonusLines(own.terms()));
            menu.button(4,Material.PAPER,card,null);
            if (own.kind()!=null) menu.button(18,Material.BARRIER,"Відмовитися",
                List.of("Здане лишається оплаченим.","Село на час перестане давати особисті замовлення."),()->decline(p,order,back));
            if (order.spec().kind()==Spec.Kind.DELIVER) {
                boolean start=at(p,order.spec().origin()), end=at(p,order.spec().destination());
                menu.button(13,end?Material.BARREL:start?Material.MINECART:Material.COMPASS,
                    end?"Здати":start?"Завантажити":"Вести",
                    end ? List.of("Здати привезений вантаж із накладної")
                        : start ? List.of("Взяти вантаж у дорогу на місці відправлення")
                        : List.of("Увімкнути стрілку-компас до точки маршруту"),
                    ()->{p.closeInventory();haul(p,order);});
            } else if (order.spec().itemSubmission()) {
                menu.button(13,Material.HOPPER,"Здати",
                    List.of("Спершу бере звичайний предмет із руки,","інакше — з «Мого рахунку»"),
                    ()->{p.closeInventory();deliverItems(p,order);});
            } else {
                var active=tracking.get(p.getUniqueId());
                if (active!=null && active.id()==order.id()) {
                    menu.button(13,Material.COMPASS,"Виконується",List.of("Це завдання вже відстежується"),p::closeInventory);
                } else {
                    menu.button(13,Material.COMPASS,"Виконувати",
                        active!=null && open(active)
                            ? List.of("Увімкнути відстеження завдання","Замість: "+active.spec().title())
                            : List.of("Увімкнути відстеження цього завдання"),
                        ()->{p.closeInventory();select(p,order);survey(p);});
                }
            }
            menu.button(22,Material.OAK_SIGN,backLabel,List.of(),back);
            menu.button(26,Material.CHEST,"Мій рахунок",List.of("Забрати нагороди або внесені предмети"),()->wallet(p,0,backPool));
            menu.open(p);
            survey(p);
        });
    }

    private void decline(Player p,OrderStore.Order order,Runnable back) {
        var menu=new OrdersMenu("Відмовитися?",27);
        menu.button(4,Material.PAPER,describe(order),null);
        menu.button(18,Material.ARROW,"Ні, виконуватиму",List.of(),()->details(p,order.id(),order.pool(),"Назад",back));
        menu.button(22,Material.BARRIER,"Так, відмовитися",List.of("Повернути це замовлення не вийде."),()->{
            p.closeInventory();
            String actor=actor(p);
            run(p,()->{store.decline(order.id(),actor);return store.trustPause(order.pool(),actor);},pause->{
                p.sendMessage("Замовлення повернено."+(pause>0 ? " Особистих замовлень тут не даватимуть ще "+timeLeft(pause)+"." : ""));
                back.run();
            });
        });
        menu.open(p);
    }

    private void wallet(Player p,int page,String backPool) {
        String owner=actor(p);
        runRead(p,()->store.wallet(owner),rows->{
            if (!p.isOnline()) return;
            var menu=new OrdersMenu("Мій рахунок · "+(page+1),36);
            for (int i=0; i<27 && page*27+i<rows.size(); i++) {
                var row=rows.get(page*27+i);
                var item=Items.stack(row.item());
                if (item==null) {
                    menu.button(i,Material.BARRIER,List.of(label(Items.count(row.item(),row.quantity())),
                        line("Цього предмета більше немає на сервері",NamedTextColor.RED)),null);
                    continue;
                }
                menu.button(i,item,List.of(label(Items.count(row.item(),row.quantity()))),()->{
                    int take=(int)Math.min(row.quantity(),Math.min(item.getMaxStackSize(),space(p,item)));
                    if (take<1) {p.sendMessage("В інвентарі немає місця.");return;}
                    transfer(p,row.item(),-take,false,()->wallet(p,page,backPool),null);
                });
            }
            if (rows.isEmpty()) menu.button(13,Material.PAPER,"Рахунок порожній",List.of("Тут з’являться внесені предмети та нагороди."),null);
            if (page>0) menu.button(27,Material.ARROW,"Назад",List.of(),()->wallet(p,page-1,backPool));
            if ((page+1)*27<rows.size()) menu.button(35,Material.ARROW,"Далі",List.of(),()->wallet(p,page+1,backPool));
            menu.button(31,Material.OAK_SIGN,"До дошки",List.of(),()->list(p,0,backPool));
            if (!rows.isEmpty()) menu.button(33,Material.CHEST,"Забрати все",List.of("Скільки вміститься в інвентар"),
                ()->{p.closeInventory();claimAll(p,0);});
            menu.open(p);
        });
    }

    private static int space(Player p,ItemStack plain) {
        int space=0;
        for (var stack:p.getInventory().getStorageContents()) {
            if (stack==null || stack.getType().isAir()) space+=plain.getMaxStackSize();
            else if (stack.isSimilar(plain)) space+=plain.getMaxStackSize()-stack.getAmount();
        }
        return space;
    }

    /** One stack per transfer, each started when the previous one has arrived. */
    private void claimAll(Player p,int taken) {
        String owner=actor(p);
        run(p,()->store.wallet(owner),rows->{
            if (!p.isOnline()) return;
            for (var row:rows) {
                var item=Items.stack(row.item());
                int n=item==null ? 0 : (int)Math.min(row.quantity(),Math.min(item.getMaxStackSize(),space(p,item)));
                if (n<1) continue;
                try {transfer(p,row.item(),-n,false,()->claimAll(p,taken+n),null);} catch (IllegalArgumentException error) {report(p,error);}
                return;
            }
            p.sendMessage("Забрано предметів: "+taken+"."+(rows.isEmpty() ? ""
                : rows.stream().allMatch(row->Items.stack(row.item())==null) ? " Решти предметів зараз немає на сервері."
                : " Решта лишилася на рахунку: в інвентарі немає місця."));
        });
    }

    private void quantity(Player p,String title,Material item,int max,int n,String warning,java.util.function.IntConsumer confirm,Runnable back) {
        var menu=new OrdersMenu(title,27);
        menu.button(4,item,List.of(label(itemCount(item,n)),line("Доступно: "+max,NamedTextColor.GRAY)),null);
        int[] slots={9,10,11,15,16,17}, steps={-16,-8,-1,1,8,16};
        for (int i=0;i<steps.length;i++) {
            int next=(int)Math.clamp((long)n+steps[i],1,max);
            menu.button(slots[i],Material.PAPER,(steps[i]>0?"+":"")+steps[i],List.of(),()->quantity(p,title,item,max,next,warning,confirm,back));
        }
        menu.button(13,Material.CHEST,"Максимум · "+max,List.of(),()->quantity(p,title,item,max,max,warning,confirm,back));
        menu.button(18,Material.ARROW,"Назад",List.of(),back);
        var lines=new ArrayList<Component>();
        lines.add(label(Component.text("Підтвердити · "+n)));
        lines.add(line(title+" · ",NamedTextColor.GRAY).append(itemName(item)));
        if (warning!=null) lines.add(line(warning,NamedTextColor.RED));
        menu.button(22,Material.LIME_DYE,lines,()->{
            p.closeInventory();
            confirm.accept(n);
        });
        menu.open(p);
    }

    @EventHandler(priority=EventPriority.HIGHEST) public void click(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof OrdersMenu menu)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p) || (e.getClick()!=ClickType.LEFT && e.getClick()!=ClickType.RIGHT)) return;
        var action=menu.action(e.getRawSlot());
        if (action!=null) main(()->{
            if (!p.isOnline() || p.getOpenInventory().getTopInventory().getHolder()!=menu) return;
            try {action.run();} catch (IllegalArgumentException error) {report(p,error);}
        });
    }
    @EventHandler public void drag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof OrdersMenu) e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.HIGH) public void interactWithBoard(PlayerInteractEvent e) {
        if (e.getAction()!=Action.RIGHT_CLICK_BLOCK || e.getClickedBlock()==null) return;
        if (e.useInteractedBlock()==Event.Result.DENY) return;
        var p=e.getPlayer();
        var order=tracking.get(p.getUniqueId());
        boolean hauling=p.isSneaking() && order!=null && open(order) && order.spec().kind()==Spec.Kind.DELIVER;
        // With cargo at the destination the gesture hands it over, on a board or bell too.
        if (hauling && carried.getOrDefault(p.getUniqueId(),0)>0 && at(p,order.spec().destination())) {
            e.setCancelled(true);
            if (e.getHand()==EquipmentSlot.HAND) unload(p,order);
            return;
        }
        // At the origin with no cargo yet (empty hand or delivery item), sneak+click loads cargo even on a bell or sign.
        if (hauling && carried.getOrDefault(p.getUniqueId(),0)==0 && at(p,order.spec().origin())) {
            var hand=p.getInventory().getItemInMainHand();
            if (hand.getType().isAir() || hand.isSimilar(new ItemStack(Templates.material(order.spec().itemKey())))) {
                e.setCancelled(true);
                if (e.getHand()==EquipmentSlot.HAND) load(p,order);
                return;
            }
        }
        if (e.getClickedBlock().getType()==Material.BELL && plugin.getConfig().getBoolean("orders.village-bells", true)) {
            if (p.isSneaking()) {
                e.setCancelled(true);
                if (e.getHand()==EquipmentSlot.HAND && e.getClickedBlock().getState() instanceof Bell bell) {
                    String local=bell.getPersistentDataContainer().get(boardPoolKey,PersistentDataType.STRING);
                    var village=VillageFunds.find(e.getClickedBlock());
                    if (village==null || local!=null && !VillageFunds.owns(local,village)) {
                        useBoard(p,e.getClickedBlock(),local,Map.of());
                    } else {
                        var starter=plugin.getConfig().getBoolean("orders.village-starter-stock",true)
                            ? VillageFunds.starterStock(bell.getWorld(),village) : Map.<String,Integer>of();
                        var nameCtx=villageNames.containsKey(village.pool())
                            ? null : VillageFunds.inspectContext(bell.getWorld(),village);
                        var bp=new OrderStore.BellPos(bell.getWorld().getName(),bell.getX(),bell.getY(),bell.getZ());
                        // The saved place may be a guess, or its bell may have been moved since.
                        var old=villageBells.get(village.pool());
                        var oldWorld=old==null ? null : Bukkit.getWorld(old.world());
                        boolean gone=oldWorld!=null && oldWorld.isChunkLoaded(old.x()>>4,old.z()>>4)
                            && oldWorld.getBlockAt(old.x(),old.y(),old.z()).getType()!=Material.BELL;
                        String clickedBiome=BiomeNames.normalizeKey(bell.getWorld().getBiome(bell.getX(),bell.getY(),bell.getZ()).getKey().toString());
                        boolean smiths=villageHasSmiths(e.getClickedBlock(),village);
                        // Queued ahead of the board's own work on the same database thread.
                        run(p,()->{
                            store.adoptPool(village.legacyPool(),village.pool());
                            store.saveVillageBell(village.pool(),bp.world(),bp.x(),bp.y(),bp.z(),gone);
                            store.saveVillageBiome(village.pool(),clickedBiome,true);
                            villageBiomes.put(village.pool(),clickedBiome);
                            var stored=store.villageBell(village.pool());
                            if (stored!=null) villageBells.put(village.pool(),stored);
                            if (store.registerVillageTrade(village.pool(),VillageFunds.trade(village))) {
                                store.grantVillageStock(village.pool(),starter);
                                engine.introduceVillageTrade(store,village.pool());
                            }
                            if (smiths) store.registerForge(village.pool());
                            if (nameCtx!=null) {
                                String assigned=store.ensureVillageName(village.pool(),nameCtx);
                                villageNames.put(village.pool(),assigned);
                            } else {
                                String existing=store.villageName(village.pool());
                                if (existing!=null && !existing.isBlank()) villageNames.put(village.pool(),existing);
                            }
                            return null;
                        },unused->{});
                        useBoard(p,e.getClickedBlock(),village.pool(),starter);
                    }
                }
            } else if (e.getHand()==EquipmentSlot.HAND) {
                p.sendActionBar(net.kyori.adventure.text.Component.text("Замовлення: присядь і натисни на дзвін"));
            }
            return;
        }
        if (e.getHand()!=EquipmentSlot.HAND) return;
        if (e.getClickedBlock().getState() instanceof Sign sign && sign.getPersistentDataContainer().has(plaqueKey,PersistentDataType.STRING)) {
            e.setCancelled(true);
            var tags=sign.getPersistentDataContainer();
            String built=tags.get(plaqueKey,PersistentDataType.STRING);
            String kind=tags.getOrDefault(plaqueKindKey,PersistentDataType.STRING,Project.STOREHOUSE);
            building(p,built,kind);
            return;
        }
        if (e.getClickedBlock().getState() instanceof Sign sign && sign.getPersistentDataContainer().has(boardKey,PersistentDataType.BYTE)) {
            e.setCancelled(true);
            var tags=sign.getPersistentDataContainer();
            String pool=tags.get(boardPoolKey,PersistentDataType.STRING);
            String targetPool=pool==null || pool.isBlank() ? sharedPool() : pool;
            var panel=SignBoard.parsePanel(tags.get(boardPanelKey,PersistentDataType.STRING));
            var hand=p.getInventory().getItemInMainHand();
            boolean quickHandIn=p.isSneaking() && !hand.getType().isAir();
            wake(p,targetPool);
            // «До дошки» on any panel's screen leads to the same board, traders included.
            if (targetPool.startsWith("v-")) merchantBoards.put(p.getUniqueId(),new MerchantBoard(targetPool,e.getClickedBlock().getLocation()));
            if (tags.has(boardPanelKey,PersistentDataType.STRING)) {
                refreshBoardSign(e.getClickedBlock(),targetPool,panel);
            }
            if (quickHandIn) {
                useBoard(p,e.getClickedBlock(),targetPool,Map.of());
                return;
            }
            switch (panel) {
                case MAIN, ORDERS -> useBoard(p,e.getClickedBlock(),targetPool,Map.of());
                case SCRIPTORIUM -> {
                    if (services.scriptorium()!=null && targetPool.startsWith("v-")) scriptorium(p,targetPool,0);
                    else useBoard(p,e.getClickedBlock(),targetPool,Map.of());
                }
                case PROJECT -> {
                    if (project.enabled() && targetPool.startsWith("v-")) building(p,targetPool);
                    else useBoard(p,e.getClickedBlock(),targetPool,Map.of());
                }
                case STOCK -> settlementFund(p,targetPool,0);
                case ACCOUNT -> wallet(p,0,targetPool);
            }
            return;
        }
        if (!hauling || !at(p,order.spec().origin())) return;
        var hand=p.getInventory().getItemInMainHand();
        if (!hand.getType().isAir() && !hand.isSimilar(new ItemStack(Templates.material(order.spec().itemKey())))) return;
        e.setCancelled(true);
        load(p,order);
    }

    private static final BlockFace[] CARDINAL_FACES = {
        BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN
    };

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        protectBoardBlocksFromExplosion(e.blockList());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        protectBoardBlocksFromExplosion(e.blockList());
    }

    private void protectBoardBlocksFromExplosion(List<Block> blocks) {
        if (blocks == null || blocks.isEmpty()) return;
        if (!plugin.getConfig().getBoolean("orders.protect-boards-from-explosions", true)) return;
        blocks.removeIf(this::isProtectedBoardOrSupport);
    }

    private boolean isProtectedBoardOrSupport(Block block) {
        if (isProtectedBoardSign(block)) return true;
        for (BlockFace face : CARDINAL_FACES) {
            Block adj = block.getRelative(face);
            if (!Tag.ALL_SIGNS.isTagged(adj.getType())) continue;
            if (!isProtectedBoardSign(adj)) continue;
            SignBoard.Mount mount;
            int fx = 0, fz = 0;
            var data = adj.getBlockData();
            if (data instanceof WallSign ws) {
                mount = SignBoard.Mount.WALL;
                fx = ws.getFacing().getModX();
                fz = ws.getFacing().getModZ();
            } else if (data instanceof WallHangingSign) {
                continue;
            } else if (data instanceof HangingSign) {
                mount = SignBoard.Mount.CEILING;
            } else {
                mount = SignBoard.Mount.FLOOR;
            }
            if (SignBoard.isProtectedBySupport(
                new SignBoard.Offset(face.getModX(), face.getModY(), face.getModZ()), mount, fx, fz)) {
                return true;
            }
        }
        return false;
    }

    private boolean isProtectedBoardSign(Block block) {
        if (!Tag.ALL_SIGNS.isTagged(block.getType())) return false;
        if (!(block.getState() instanceof Sign sign)) return false;
        var tags = sign.getPersistentDataContainer();
        return tags.has(boardKey, PersistentDataType.BYTE) || tags.has(plaqueKey, PersistentDataType.STRING);
    }

    @EventHandler(ignoreCancelled = true) public void onSignChange(SignChangeEvent e) {
        var plain=PlainTextComponentSerializer.plainText();
        String first=plain.serialize(e.line(0)==null ? Component.empty() : e.line(0));
        if (!SignBoard.isTrigger(first)) return;
        var p=e.getPlayer();
        var block=e.getBlock();
        if (!(block.getState() instanceof Sign anchor)) return;
        if (anchor.getPersistentDataContainer().has(plaqueKey,PersistentDataType.STRING)) {
            p.sendMessage("Ця табличка показує проєкт. Постав для дошки іншу.");
            return;
        }
        String query=plain.serialize(e.line(1)==null ? Component.empty() : e.line(1)).trim();
        var localVillage=VillageFunds.find(block);
        var panelBlocks=new LinkedHashMap<SignBoard.Panel,Block>();
        if (block.getBlockData() instanceof WallSign ws) {
            var facing=ws.getFacing();
            for (var entry:SignBoard.layout(facing.getModX(),facing.getModZ()).entrySet()) {
                var off=entry.getValue();
                var candidate=block.getRelative(off.dx(),off.dy(),off.dz());
                if (candidate.getBlockData() instanceof WallSign cws
                    && cws.getFacing()==facing
                    && candidate.getState() instanceof Sign cs
                    && !cs.getPersistentDataContainer().has(plaqueKey,PersistentDataType.STRING)) {
                    panelBlocks.put(entry.getKey(),candidate);
                }
            }
        } else {
            panelBlocks.put(SignBoard.Panel.MAIN,block);
        }
        var starter=(localVillage!=null && plugin.getConfig().getBoolean("orders.village-starter-stock",true))
            ? VillageFunds.starterStock(block.getWorld(),localVillage) : Map.<String,Integer>of();
        var nameCtx=(localVillage!=null && !villageNames.containsKey(localVillage.pool()))
            ? VillageFunds.inspectContext(block.getWorld(),localVillage) : null;

        e.line(0,Component.text("══ ДОШКА ══",NamedTextColor.GOLD));
        e.line(1,Component.text("Підключення...",NamedTextColor.GRAY));
        e.line(2,Component.empty());
        e.line(3,Component.empty());

        run(p,()->{
            var knownSettlements=store.settlements();
            var allNames=new HashMap<String,String>(villageNames);
            allNames.putAll(store.allVillageNames());
            for (String sp:knownSettlements) {
                if (BlueMapVillages.decodePool(sp)==null) continue;
                String existing=allNames.get(sp);
                if (existing==null || existing.isBlank()) {
                    var tr=store.villageTrade(sp);
                    String assigned=store.ensureVillageName(sp,new VillageNames.Context(
                        tr!=null?tr:VillageTrade.PLAINS,
                        VillageNames.Terrain.OPEN,
                        VillageNames.Landmark.NONE));
                    allNames.put(sp,assigned);
                    villageNames.put(sp,assigned);
                }
            }
            var cfgNames=plugin.getConfig().getConfigurationSection("orders.village-names");
            if (cfgNames!=null) {
                for (String key:cfgNames.getKeys(false)) {
                    String val=cfgNames.getString(key);
                    if (val!=null && !val.isBlank()) allNames.put(key,val.trim());
                }
            }
            String targetPool=query.isEmpty()
                ? (localVillage!=null ? localVillage.pool() : sharedPool())
                : SignBoard.resolvePoolQuery(query,sharedPool(),knownSettlements,allNames);
            if (localVillage!=null && localVillage.pool().equals(targetPool)) {
                store.adoptPool(localVillage.legacyPool(),localVillage.pool());
                // The map may have registered the trade already, but it never gives the one-time stock.
                boolean fresh=store.registerVillageTrade(localVillage.pool(),VillageFunds.trade(localVillage));
                boolean stocked=store.grantVillageStock(localVillage.pool(),starter);
                if (fresh) engine.introduceVillageTrade(store,localVillage.pool());
                else if (stocked) engine.refill(store,localVillage.pool());
                if (nameCtx!=null) {
                    String assigned=store.ensureVillageName(localVillage.pool(),nameCtx);
                    villageNames.put(localVillage.pool(),assigned);
                } else {
                    String existing=store.villageName(localVillage.pool());
                    if (existing!=null && !existing.isBlank()) villageNames.put(localVillage.pool(),existing);
                }
            }
            return buildBoardSnapshot(targetPool);
        },snapshot->{
            if (!p.isOnline()) return;
            int count=0;
            for (var entry:panelBlocks.entrySet()) {
                var target=entry.getValue();
                if (!target.getWorld().isChunkLoaded(target.getX()>>4,target.getZ()>>4)) continue;
                if (writeBoardSign(target,snapshot,entry.getKey())) count++;
            }
            p.playSound(p.getLocation(),Sound.UI_CARTOGRAPHY_TABLE_TAKE_RESULT,0.9f,1.0f);
            p.sendMessage(Component.text("Дошку «"+snapshot.title()+"» створено (панелей: "+count+"). ",NamedTextColor.GREEN)
                .append(Component.text("ПКМ відкриває розділ, Shift + ПКМ здає предмети.",NamedTextColor.GRAY)));
        });
    }

    private SignBoard.Snapshot buildBoardSnapshot(String pool) throws SQLException {
        boolean settlement=!pool.equals(sharedPool()) && store.isSettlement(pool);
        int openOrders=store.board(0,pool).size();
        var rules=services.scriptorium();
        int usedBooks=0, maxBooks=0;
        String specialty="";
        if (settlement && rules!=null) {
            usedBooks=(int)store.booksInUse(pool);
            maxBooks=rules.slots();
            var trade=store.villageTrade(pool);
            var spec=rules.specialty(trade);
            if (spec!=null) specialty=spec.title();
        }
        String projectTitle=project.enabled() ? project.title() : "";
        int stage=0, stages=0;
        boolean done=false;
        if (settlement && project.enabled()) {
            // A new village starts building within seconds, and the sign is not written again by itself.
            stages=project.stages().size();
            var b=engine.building(store,pool,"");
            if (b!=null) {
                stage=b.site().stage();
                done=b.site().done();
            }
        }
        String mood="";
        if (settlement) {
            var moods=engine.moods(store,pool);
            if (!moods.isEmpty()) mood=moods.getFirst().name();
        }
        var stock=store.wallet(OrderStore.fund(pool));
        String stockLine=stock.isEmpty() ? "Порожньо" : stock.stream().limit(2)
            .map(row->shortItem(row.item())+" "+row.quantity())
            .reduce((a,b)->a+" · "+b).orElse("Порожньо");
        return new SignBoard.Snapshot(pool,poolDisplayName(pool),settlement,openOrders,usedBooks,maxBooks,
            specialty,projectTitle,stage,stages,done,mood,stockLine);
    }

    private static String shortItem(String item) {
        return switch (item) {
            case "COBBLESTONE" -> "Брук";
            case "OAK_LOG" -> "Дуб";
            case "SPRUCE_LOG" -> "Ял.";
            case "WHEAT" -> "Зерн";
            case "IRON_INGOT" -> "Зал";
            case "EMERALD" -> "Смар";
            default -> item.length()<=4 ? item : item.substring(0,4);
        };
    }

    private boolean writeBoardSign(Block block,SignBoard.Snapshot snapshot,SignBoard.Panel panel) {
        if (!(block.getState() instanceof Sign sign)) return false;
        var tags=sign.getPersistentDataContainer();
        if (tags.has(plaqueKey,PersistentDataType.STRING)) return false;
        var lines=SignBoard.panelLines(panel,snapshot);
        for (int i=0;i<4;i++) {
            NamedTextColor color=switch (i) {
                case 0 -> panel==SignBoard.Panel.MAIN ? NamedTextColor.GOLD : NamedTextColor.DARK_AQUA;
                case 3 -> NamedTextColor.DARK_GRAY;
                default -> NamedTextColor.BLACK;
            };
            sign.getSide(Side.FRONT).line(i,Component.text(lines.get(i),color));
        }
        sign.setWaxed(true);
        tags.set(boardKey,PersistentDataType.BYTE,(byte)1);
        tags.set(boardPoolKey,PersistentDataType.STRING,snapshot.pool());
        tags.set(boardPanelKey,PersistentDataType.STRING,panel.name());
        return sign.update();
    }

    private void refreshBoardSign(Block block,String pool,SignBoard.Panel panel) {
        var world=block.getWorld();
        int x=block.getX(), y=block.getY(), z=block.getZ();
        submitRead(()->buildBoardSnapshot(pool),snapshot->{
            if (!plugin.isEnabled() || !world.isChunkLoaded(x>>4,z>>4)) return;
            writeBoardSign(world.getBlockAt(x,y,z),snapshot,panel);
        },this::logFailure);
    }

    private void recover(Player p) {
        UUID uuid=p.getUniqueId();String actor=uuid.toString();
        if(failedSaves.contains(uuid)){p.sendMessage("Увійдіть повторно для звірки збережених даних.");return;}
        if(!transfers.add(uuid))return;
        String last=p.getPersistentDataContainer().get(receipt,PersistentDataType.STRING);
        submit(()->{
            var pending=store.pending(actor);
            if(pending!=null)store.resolve(pending,pending.token().equals(last));
            return pending!=null;
        },had->{transfers.remove(uuid);if(had && p.isOnline())p.sendMessage("Предметний рахунок звірено.");},
        e->{transfers.remove(uuid);report(p,e);});
    }
    private void transfer(Player p,Material item,int delta) { transfer(p,item,delta,null); }
    private void transfer(Player p,Material item,int delta,Runnable then) { transfer(p,item.name(),delta,false,then,null); }
    /**
     * then runs only when the items really moved, undone only when they did not; each replaces the usual message.
     * A deposit comes from the main hand, or with anywhere from the whole inventory.
     */
    private void transfer(Player p,String key,int delta,boolean anywhere,Runnable then,Runnable undone) {
        var sample=Items.stack(key);
        if(sample==null || Math.abs((long)delta)>sample.getMaxStackSize())
            throw new IllegalArgumentException("Одна операція переносить до одного стека.");
        UUID uuid=p.getUniqueId();String actor=uuid.toString();
        if(failedSaves.contains(uuid))throw new IllegalArgumentException("Увійдіть повторно для звірки збережених даних.");
        if(!transfers.add(uuid))throw new IllegalArgumentException("Дочекайтеся звірки рахунку.");
        submit(()->store.prepare(actor,key,delta),t->{
            boolean applied=false;
            if(p.isOnline()){
                PlayerInventory inv=p.getInventory();
                var plain=sample.clone();var hand=inv.getItemInMainHand();
                if(delta>0 && hand.isSimilar(plain) && hand.getAmount()>=delta){
                    var left=hand.clone();left.setAmount(hand.getAmount()-delta);
                    inv.setItemInMainHand(left.getAmount()==0?null:left);applied=true;
                } else if(delta>0 && anywhere && inv.containsAtLeast(plain,delta)){
                    plain.setAmount(delta);inv.removeItem(plain);applied=true;
                } else if(delta<0){
                    int wanted=-delta;
                    ItemStack[] slots=inv.getStorageContents();
                    int space=0;
                    for(var stack:slots) {
                        if(stack==null || stack.getType().isAir())space+=plain.getMaxStackSize();
                        else if(stack.isSimilar(plain))space+=plain.getMaxStackSize()-stack.getAmount();
                    }
                    if(space>=wanted){plain.setAmount(wanted);inv.addItem(plain);applied=true;}
                }
                if(applied){
                    // Inventory and receipt go into the same persisted player snapshot.
                    p.getPersistentDataContainer().set(receipt,PersistentDataType.STRING,t.token());
                    try { p.saveData(); }
                    catch(RuntimeException ex) {
                        failedSaves.add(uuid);transfers.remove(uuid);logFailure(ex);
                        p.sendMessage("Помилка збереження. Увійдіть повторно для звірки.");
                        return;
                    }
                }
            }
            boolean saved=applied;
            submit(()->{store.resolve(t,saved);return saved;},v->{
                transfers.remove(uuid);
                var next=v?then:undone;
                if(next!=null) next.run();
                else if(p.isOnline()) {
                    if (v) p.sendMessage(Component.text(delta>0?"Покладено на «Мій рахунок»: ":"Забрано з рахунку: ").append(Items.count(key,Math.abs(delta))));
                    else p.sendMessage("Переказ скасовано. Перевірте звичайні предмети в руці або вільне місце.");
                }
            },e->{transfers.remove(uuid);report(p,e);});
        },e->{transfers.remove(uuid);report(p,e);});
    }
}
