package ua.grigo.charters.orders;

import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.EntityType;
import java.util.*;

final class Templates {
    record Point(String world, int x, int y, int z, int radius) {
        boolean contains(Location location) {
            return location.getWorld().getName().equals(world)
                && location.distanceSquared(new Location(location.getWorld(),x+.5,y+.5,z+.5)) <= (double)radius*radius;
        }
        /** Flat distance and an arrow relative to where the player faces. */
        String heading(Location from) {
            if (!from.getWorld().getName().equals(world)) return "інший світ";
            double dx=x+.5-from.getX(), dz=z+.5-from.getZ();
            return Math.round(Math.hypot(dx,dz))+" бл "+arrow(dx,dz,from.getYaw());
        }
        /** Yaw 0 looks towards +z and grows clockwise. */
        static char arrow(double dx,double dz,float yaw) {
            double turn=Math.toDegrees(Math.atan2(-dx,dz))-yaw;
            return "↑↗→↘↓↙←↖".charAt(Math.floorMod((int)Math.round(turn/45),8));
        }
        String encode() { return world+"\n"+x+"\n"+y+"\n"+z+"\n"+radius; }
        String label() { return world+" ("+x+", "+y+", "+z+"), r="+radius; }
        static Point read(String encoded) {
            String[] parts=encoded.split("\n");
            return new Point(parts[0],Integer.parseInt(parts[1]),Integer.parseInt(parts[2]),Integer.parseInt(parts[3]),Integer.parseInt(parts[4]));
        }
    }
    static Material material(String name) {
        var m=Material.matchMaterial(name);
        if (m==null || !m.isItem() || m.isAir() || m.isLegacy()) throw new IllegalArgumentException("Невідомий предмет: "+name);
        return m;
    }
    private static String required(ConfigurationSection s,String key) {
        String v=s.getString(key,"").trim();
        if(v.isEmpty()) throw new IllegalArgumentException("Пропущено "+s.getCurrentPath()+"."+key);
        return v;
    }
    private static String point(ConfigurationSection s,String key) {
        var p=s.getConfigurationSection(key);
        if(p==null || !p.isInt("x") || !p.isInt("y") || !p.isInt("z") || p.getInt("radius",4)<1)
            throw new IllegalArgumentException("Перевірте координати "+key);
        String world=required(p,"world");
        if(world.contains("\n")) throw new IllegalArgumentException("Некоректна назва світу.");
        return new Point(world,p.getInt("x"),p.getInt("y"),p.getInt("z"),p.getInt("radius",4)).encode();
    }
    static Map<String,Spec> load(ConfigurationSection root) {
        var result=new TreeMap<String,Spec>();
        var templates=Objects.requireNonNull(root.getConfigurationSection("templates"),"Відсутній розділ templates");
        for(String id:templates.getKeys(false)) {
            var s=Objects.requireNonNull(templates.getConfigurationSection(id));
            var kind=Spec.Kind.valueOf(required(s,"kind").toUpperCase(Locale.ROOT));
            if (kind==Spec.Kind.LIGHT) throw new IllegalArgumentException("Умови освітлення задаються в orders.lighting.");
            String origin="",destination="",target;
            if ("ITEM".equals(s.getString("mode"))) {
                if (kind!=Spec.Kind.HUNT && kind!=Spec.Kind.FISH) throw new IllegalArgumentException("mode ITEM доступний для HUNT та FISH.");
                target="ITEM:"+material(required(s,"target")).name();
            } else if (s.contains("mode")) {
                throw new IllegalArgumentException("Невідомий mode у шаблоні "+id);
            } else switch(kind) {
                case EXPLORE -> {
                    if(s.contains("biome")==s.contains("to")) throw new IllegalArgumentException("EXPLORE потребує biome або to.");
                    if(s.contains("to")) { destination=point(s,"to"); target="LOCATION"; }
                    else {
                        var key=NamespacedKey.fromString(required(s,"biome"));
                        if(key==null || Registry.BIOME.get(key)==null) throw new IllegalArgumentException("Невідомий біом.");
                        target=key.toString();
                    }
                }
                case HUNT -> {
                    var type=EntityType.valueOf(required(s,"target").toUpperCase(Locale.ROOT));
                    if(!type.isAlive() || type==EntityType.PLAYER) throw new IllegalArgumentException("Ціллю має бути моб.");
                    target=type.name();
                }
                default -> {
                    target=material(required(s,"target")).name();
                    if(kind==Spec.Kind.DELIVER) {
                        origin=point(s,"from"); destination=point(s,"to");
                        var a=Point.read(origin); var b=Point.read(destination);
                        double distance=Math.hypot(Math.hypot((double)a.x-b.x,(double)a.z-b.z),(double)a.y-b.y);
                        if(a.world.equals(b.world) && distance<=(double)a.radius+b.radius)
                            throw new IllegalArgumentException("Точки маршруту перетинаються.");
                    }
                }
            }
            result.put(id,new Spec(required(s,"title"),kind,target,origin,destination,s.getInt("goal"),
                material(required(s,"reward")).name(),s.getInt("amount"),s.getInt("hours"),s.getBoolean("team",false),
                resolveReason(root,s,id)));
        }
        return result;
    }
    static OrderRotation rotation(ConfigurationSection config, Map<String, Spec> templates) {
        if (!config.getBoolean("orders.rotation.enabled", true)) return new OrderRotation("", 0, List.of());
        String path = "orders.rotation.";
        String pool = config.getString(path+"pool", "system");
        int slots = config.getInt(path+"slots", 2);
        if (!pool.matches("[a-z0-9_-]{1,48}") || slots < 1 || slots > 27) {
            throw new IllegalArgumentException("Перевірте фонд і кількість місць orders.rotation (1–27).");
        }
        List<OrderRotation.Candidate> candidates = new ArrayList<>();
        var defaults = config.getRoot().getDefaults();
        var stock = configuredSection(config,defaults,path+"stock-goals");
        var catalog = new HashMap<>(templates);
        var rotation = configuredSection(config,defaults,"orders.rotation");
        if (defaults != null) {
            var base = defaults.getConfigurationSection("orders.rotation");
            if (base != null) catalog.putAll(load(base));
        }
        if (rotation != null && rotation.isSet("templates")) catalog.putAll(load(rotation));
        // Update legacy stock rates (60/20/20 and 48/16/16) to arbitrage-proof rates (44/15/16).
        if ((atRate(catalog.get("logs-for-stone"),"OAK_LOG",16,"COBBLESTONE",60)
                && atRate(catalog.get("wheat-for-logs"),"WHEAT",24,"OAK_LOG",20)
                && atRate(catalog.get("stone-for-wheat"),"COBBLESTONE",32,"WHEAT",20))
                || (atRate(catalog.get("logs-for-stone"),"OAK_LOG",16,"COBBLESTONE",48)
                && atRate(catalog.get("wheat-for-logs"),"WHEAT",24,"OAK_LOG",16)
                && atRate(catalog.get("stone-for-wheat"),"COBBLESTONE",32,"WHEAT",16))) {
            catalog.compute("logs-for-stone",(id,s)->withReward(s,44));
            catalog.compute("wheat-for-logs",(id,s)->withReward(s,15));
            catalog.compute("stone-for-wheat",(id,s)->withReward(s,16));
        }
        if (stock != null) for (String id : stock.getKeys(false)) {
            var spec = catalog.get(id);
            int target = stock.getInt(id);
            if (spec == null || !spec.itemSubmission() || target < 1 || spec.reward().equals(spec.itemKey())) {
                throw new IllegalArgumentException("Некоректний шаблон у ротації Orders: "+id);
            }
            candidates.add(new OrderRotation.Candidate(id, spec, target));
        }
        var setup = OrderRotation.configuredCarpentry(
            config.getBoolean(path+"carpentry.enabled",true),
            config.getInt(path+"carpentry.batch-seconds",(int)OrderRotation.DEFAULT_CARPENTRY_SECONDS),
            config.getInt(path+"carpentry.input-logs",OrderRotation.CARPENTRY.consumed()),
            config.getInt(path+"carpentry.output-planks",OrderRotation.CARPENTRY.produced()),
            config.getInt(path+"carpentry.plank-trade-stone",OrderRotation.DEFAULT_PLANK_TRADE_STONE));
        return new OrderRotation(pool, slots, List.copyOf(candidates),
            income(configuredSection(config,defaults,path+"income")),
            Math.max(0,config.getInt(path+"stale-hours",24))*3600L,setup.seconds(),
            upkeep(configuredSection(config,defaults,path+"consumption")),
            setup.recipe(),setup.plankTrade(),
            life(configuredSection(config,defaults,"orders.life")));
    }

    static RegionalEconomy regionalEconomy(ConfigurationSection config) {
        var section=configuredSection(config,config.getRoot().getDefaults(),"orders.regional-economy");
        if (section==null || !section.getBoolean("enabled")) return RegionalEconomy.NONE;
        var profiles=new EnumMap<VillageTrade,RegionalEconomy.Profile>(VillageTrade.class);
        for (var biome:VillageTrade.values()) {
            var profile=section.getConfigurationSection("profiles."+biome.name());
            if (profile==null) continue;
            profiles.put(biome,new RegionalEconomy.Profile(income(profile.getConfigurationSection("income")),
                itemAmounts(profile.getConfigurationSection("exports"),0),regionalNeeds(profile.getConfigurationSection("imports")),
                production(profile.getConfigurationSection("workshop"))));
        }
        var overrides=new TreeMap<String,VillageTrade>();
        var list=section.getConfigurationSection("profile-overrides");
        if (list!=null) for (String pool:list.getKeys(false)) {
            String name=required(list,pool).toUpperCase(Locale.ROOT);
            var profile=name.equals("FORGE")?VillageTrade.DESERT:VillageTrade.valueOf(name);
            if (!profiles.containsKey(profile)) throw new IllegalArgumentException("Немає профілю: "+profile);
            overrides.put(pool,profile);
        }
        return new RegionalEconomy(Map.copyOf(profiles),regionalNeeds(section.getConfigurationSection("event-supplies")),
            between(section,"max-distance",48,16384),between(section,"routes-per-village",1,8),between(section,"hours",24,168),
            section.isSet("smiths-for-forge")?between(section,"smiths-for-forge",0,12):0,Map.copyOf(overrides),
            haulConfig(config));
    }

    private static List<RegionalEconomy.Need> regionalNeeds(ConfigurationSection section) {
        if (section==null) return List.of();
        var needs=new ArrayList<RegionalEconomy.Need>();
        for (String key:section.getKeys(false)) {
            var row=section.getConfigurationSection(key);
            if (row==null) throw new IllegalArgumentException("Некоректна потреба: "+key);
            String item=material(key).name(), reward=material(required(row,"reward")).name();
            if (item.equals(reward)) throw new IllegalArgumentException("Товар і оплата збігаються: "+key);
            int lot=between(row,"lot",1,1728);
            int target=between(row,"target",lot,16384);
            int purchase=between(row,"purchase",1,1728);
            int freight=row.isSet("freight")?between(row,"freight",1,purchase):purchase;
            needs.add(new RegionalEconomy.Need(item,target,lot,reward,purchase,freight,required(row,"reason")));
        }
        return List.copyOf(needs);
    }

    private static Map<String,Integer> itemAmounts(ConfigurationSection section,int minimum) {
        var items=new TreeMap<String,Integer>();
        if (section!=null) for (String key:section.getKeys(false))
            items.put(material(key).name(),between(section,key,minimum,16384));
        return Map.copyOf(items);
    }

    private static RegionalEconomy.Production production(ConfigurationSection section) {
        if (section==null) return null;
        String input=material(required(section,"input")).name();
        String output=material(required(section,"output")).name();
        var extra=itemAmounts(section.getConfigurationSection("extra-inputs"),1);
        String project=section.getString("after-project","");
        if (input.equals(output) || extra.containsKey(output) || extra.containsKey(input)
            || !Set.of("",Project.STOREHOUSE,Project.BAKERY).contains(project))
            throw new IllegalArgumentException("Некоректний рецепт: "+section.getCurrentPath());
        int produced=between(section,"produced",1,1728);
        var recipe=new OrderRotation.Recipe(required(section,"id"),input,between(section,"consumed",1,1728),output,produced);
        return new RegionalEconomy.Production(recipe,extra,between(section,"seconds",1,86400),
            between(section,"goal",produced,16384),project);
    }

    static OrderEngine.Tuning tuning(ConfigurationSection config) {
        var s = configuredSection(config,config.getRoot().getDefaults(),"orders.engine");
        if (s == null || !s.getBoolean("enabled")) return OrderEngine.Tuning.NONE;
        return new OrderEngine.Tuning(between(s,"tempo.memory",0,100), between(s,"tempo.step-percent",0,100),
            between(s,"tempo.min-percent",10,100), between(s,"tempo.max-percent",100,400),
            between(s,"crew.window-days",1,3650)*86400L, between(s,"crew.players-per-extra-card",0,1000),
            between(s,"crew.max-cards",1,27));
    }

    static OrderEngine.Pace pace(ConfigurationSection config) {
        var s = configuredSection(config,config.getRoot().getDefaults(),"orders.engine");
        if (s == null || !s.getBoolean("enabled")) return OrderEngine.Pace.ALWAYS;
        return new OrderEngine.Pace(between(s,"rest.after-minutes",1,1440)*60L, between(s,"rest.check-minutes",0,1440)*60L);
    }

    static OrderStore.StorageCap storage(ConfigurationSection config) {
        String path = "orders.storage";
        var defaults = config.getRoot().getDefaults();
        // A limit that quietly disappears because of a slip in the file would open the store to every farm.
        for (String each : List.of(path, path+".items"))
            if (config.isSet(each) && !config.isConfigurationSection(each))
                throw new IllegalArgumentException("Перевірте "+each+": тут має бути розділ із ключами.");
        var s = configuredSection(config,defaults,path);
        if (s == null || !s.getBoolean("enabled")) return OrderStore.StorageCap.UNLIMITED;
        var items = new TreeMap<String,Integer>();
        var list = configuredSection(config,defaults,path+".items");
        if (list != null) for (String key : list.getKeys(false)) {
            items.put(material(key).name(), between(list, key, 1, 100000));
        }
        return new OrderStore.StorageCap(between(s, "default-cap", 0, 100000), items);
    }

    /** Every material needs a stock goal, because its card names the price. */
    static Project project(ConfigurationSection config, OrderRotation rotation) {
        return project(config,rotation,MaterialGroups.DEFAULT);
    }
    static Project project(ConfigurationSection config, OrderRotation rotation, MaterialGroups groups) {
        String path = "orders.project";
        var defaults = config.getRoot().getDefaults();
        var s = configuredSection(config,defaults,path);
        if (s == null || !s.getBoolean("enabled") || rotation.candidates().isEmpty()) return Project.NONE;
        var granary=projectStages(s,path,rotation,config.isSet(path),between(s,"stock-bonus-percent",0,400),groups,false);
        boolean placeBlocks=s.getBoolean("place-blocks",true);
        var bakerySection=configuredSection(config,defaults,path+".bakery");
        Project bakery=null;
        int vote=0;
        if (granary.enabled() && bakerySection!=null && bakerySection.getBoolean("enabled")) {
            var loaded=projectStages(bakerySection,path+".bakery",rotation,config.isSet(path+".bakery"),0,groups,false);
            if (loaded.enabled()) {
                bakery=loaded;
                vote=Math.min(between(bakerySection,"select-after",1,20736),Math.min(granary.total(1),bakery.total(1)));
            }
        }
        var extras=new LinkedHashMap<String,Project>();
        var buildingsSection=configuredSection(config,defaults,path+".buildings");
        if (granary.enabled() && buildingsSection!=null) {
            for (String kind:buildingsSection.getKeys(false)) {
                var b=buildingsSection.getConfigurationSection(kind);
                if (b==null || !b.getBoolean("enabled",true)) continue;
                var loaded=projectStages(b,path+".buildings."+kind,rotation,false,
                    Math.max(0,b.getInt("stock-bonus-percent",0)),groups,true);
                if (!loaded.enabled()) continue;
                extras.put(kind.trim().toLowerCase(Locale.ROOT),new Project(
                    loaded.title(),loaded.stockBonusPercent(),loaded.stages(),null,0,placeBlocks,Map.of(),
                    b.getString("requires-project",""),
                    b.getBoolean("requires-dragon",false),
                    b.getBoolean("repeatable",false),
                    Math.clamp(b.getInt("watch-bread-discount-percent",0),0,80),
                    Math.clamp(b.getInt("raid-reduction-percent",0),0,80),
                    Math.max(0,b.getInt("extra-route-slots",0)),
                    Math.max(0,b.getInt("extra-scriptorium-slots",0))));
            }
        }
        if (!granary.enabled()) return granary;
        return new Project(granary.title(),granary.stockBonusPercent(),granary.stages(),bakery,vote,placeBlocks,
            extras,"",false,false,0,0,0,0);
    }
    private static Project projectStages(ConfigurationSection s,String path,OrderRotation rotation,boolean explicit,int bonus,
                                         MaterialGroups groups,boolean allowAnyMaterial) {
        var stages = new ArrayList<Project.Stage>();
        if (!s.isList("stages")) throw new IllegalArgumentException("У "+path+".stages має бути список від 1 до 9 етапів.");
        for (var listed : s.getList("stages")) {
            if (!(listed instanceof Map<?,?> entry)) throw new IllegalArgumentException("Кожен етап у "+path+".stages потребує title і needs.");
            var title = entry.get("title") instanceof String text ? text.trim() : "";
            var needs = new TreeMap<String,Integer>();
            if (entry.get("needs") instanceof Map<?,?> items) for (var item : items.entrySet()) {
                String rawKey = String.valueOf(item.getKey()).trim();
                String name = (MaterialGroups.isGroup(rawKey) && groups!=null && groups.group(rawKey)!=null)
                    ? MaterialGroups.normalizeKey(rawKey)
                    : material(rawKey).name();
                if (!(item.getValue() instanceof Integer n) || n < 1 || n > 10000)
                    throw new IllegalArgumentException("Перевірте "+path+".stages: кількість "+name+" від 1 до 10000.");
                if (!allowAnyMaterial && !MaterialGroups.isGroup(name)
                        && rotation.candidates().stream().noneMatch(c -> c.spec().itemKey().equals(name))) {
                    // An older configuration with its own stock goals should still start with this version.
                    if (!explicit) return Project.NONE;
                    throw new IllegalArgumentException("Матеріал "+name+" з "+path+".stages має бути в orders.rotation.stock-goals.");
                }
                needs.put(name, n);
            }
            if (title.isEmpty() || needs.isEmpty() || needs.size() > 9)
                throw new IllegalArgumentException("Кожен етап у "+path+".stages потребує title і від 1 до 9 матеріалів у needs.");
            stages.add(new Project.Stage(title, Collections.unmodifiableMap(needs)));
        }
        if (stages.isEmpty() || stages.size() > 9) throw new IllegalArgumentException("У "+path+".stages має бути від 1 до 9 етапів.");
        String title = s.getString("title");
        if (title == null || title.isBlank()) throw new IllegalArgumentException("Пропущено "+path+".title");
        return new Project(title.trim(),bonus,List.copyOf(stages));
    }

    static VillageLife life(ConfigurationSection s) {
        if (s == null || !s.getBoolean("enabled")) return VillageLife.NONE;
        var raid = s.getConfigurationSection("raid");
        return new VillageLife(between(s,"season-days",1,3650)*86400L, moods(s,"seasons"),
            between(s,"event-hours",1,87600)*3600L, moods(s,"events"),
            raid == null ? null : mood(raid.getValues(false)), raid == null ? 0 : between(raid,"hours",1,87600)*3600L,
            between(s,"urgent-shortage-percent",0,100), between(s,"urgent-batch-percent",100,400),
            between(s,"price-floor-percent",1,100));
    }

    private static List<VillageLife.Mood> moods(ConfigurationSection s,String key) {
        return s.getMapList(key).stream().map(Templates::mood).toList();
    }

    private static VillageLife.Mood mood(Map<?,?> entry) {
        var name = entry.get("name") instanceof String text ? text.trim() : "";
        if (name.isEmpty()) throw new IllegalArgumentException("Обставина в orders.life без name.");
        var need = new HashMap<String,Integer>();
        Object raw = entry.get("need");
        Map<?,?> items = raw instanceof ConfigurationSection section ? section.getValues(false)
            : raw instanceof Map<?,?> map ? map : Map.of();
        for (var item : items.entrySet()) {
            if (!(item.getValue() instanceof Integer percent) || percent < 10 || percent > 1000)
                throw new IllegalArgumentException("need у «"+name+"»: відсоток від 10 до 1000.");
            need.put(material(String.valueOf(item.getKey())).name(), percent);
        }
        var line = entry.get("line") instanceof String text ? text.trim() : "";
        return new VillageLife.Mood(name, line, Map.copyOf(need));
    }

    private static String resolveReason(ConfigurationSection root,ConfigurationSection templateSection,String id) {
        String defaultReason="";
        if (root.getRoot()!=null && root.getRoot().getDefaults()!=null) {
            String curPath=root.getCurrentPath();
            String defPrefix=(curPath==null || curPath.isEmpty()) ? "templates." : curPath+".templates.";
            defaultReason=root.getRoot().getDefaults().getString(defPrefix+id+".reason","");
        }
        return OrderRotation.resolveReason(templateSection.isSet("reason"),
            templateSection.getString("reason",""),defaultReason);
    }

    private static boolean atRate(Spec spec,String item,int goal,String reward,int amount) {
        return spec!=null && spec.kind()==Spec.Kind.SUPPLY && spec.target().equals(item)
            && spec.goal()==goal && spec.reward().equals(reward) && spec.amount()==amount;
    }

    private static Spec withReward(Spec s,int amount) {
        return s.resized(s.title(),s.goal(),s.reward(),amount,s.hours());
    }

    static OrderStore.Rules reputation(ConfigurationSection config) {
        var ranks = new ArrayList<OrderStore.Rank>();
        for (var entry : grown(config,"orders.reputation.ranks",List.of("name","items","gift"),
                List.of("Знайомий 64 2","Друг 256 5","Шанований 640 12"))) {
            var name = String.valueOf(entry.get("name"));
            if (!(entry.get("items") instanceof Integer items) || !(entry.get("gift") instanceof Integer gift)
                    || items < 1 || gift < 0) throw new IllegalArgumentException("Перевірте ранг у orders.reputation: "+name);
            ranks.add(new OrderStore.Rank(name, items, gift));
        }
        ranks.sort(Comparator.comparingInt(OrderStore.Rank::items));
        return new OrderStore.Rules(Bounds.whole(config.get("orders.reputation.daily-limit"),"orders.reputation.daily-limit",0,1_000_000),
            Bounds.whole(config.get("orders.reputation.limit-per-rank"),"orders.reputation.limit-per-rank",0,1_000_000), List.copyOf(ranks),
            material(config.getString("orders.reputation.gift-item", "EMERALD")).name(),
            Bounds.whole(config.get("orders.reputation.item-points"),"orders.reputation.item-points",0,1_000_000),
            Bounds.wholeList(config.get("orders.reputation.discount-percent"),"orders.reputation.discount-percent",0,80));
    }
    /**
     * A saved config keeps the lists of the version that wrote it. One that nobody has changed since gives way to the
     * longer list of this version; any edit of the administrator stays.
     */
    private static List<Map<?,?>> grown(ConfigurationSection config,String path,List<String> keys,List<String> before) {
        var own = config.getMapList(path);
        var defaults = config.getRoot() == null ? null : config.getRoot().getDefaults();
        if (defaults == null) return own;
        var signature = own.stream().map(entry -> String.join(" ",keys.stream().map(key -> String.valueOf(entry.get(key))).toList())).toList();
        return own.isEmpty() || signature.equals(before) ? defaults.getMapList(path) : own;
    }

    /** Requests paid from outside the fund. values caps their rewards, so a typing error cannot flood the economy. */
    static Ventures ventures(ConfigurationSection config,ItemValues values) {
        var defaults = config.getRoot().getDefaults();
        var tiers = new HashMap<String,Ventures.Tier>();
        var difficulty = configuredSection(config,defaults,"orders.difficulty");
        if (difficulty != null) for (String name : difficulty.getKeys(false)) {
            var tier = tier(name,"orders.difficulty");
            for (String item : difficulty.getStringList(name)) tiers.put(material(item).name(),tier);
        }
        var books = new EnumMap<VillageTrade,List<Book>>(VillageTrade.class);
        var schools = configuredSection(config,defaults,"orders.special-books");
        if (schools != null) for (String name : schools.getKeys(false)) {
            var trade = Arrays.stream(VillageTrade.values()).filter(value -> value.name().equalsIgnoreCase(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Невідомий тип села в orders.special-books: "+name));
            books.put(trade,schools.getStringList(name).stream().map(Templates::book).toList());
        }
        var expeditions = Ventures.Expeditions.NONE;
        String path = "orders.expeditions";
        var s = configuredSection(config,defaults,path);
        if (s != null && s.getBoolean("enabled")) {
            var ranks = new EnumMap<Ventures.Tier,Integer>(Ventures.Tier.class);
            var hours = new EnumMap<Ventures.Tier,Integer>(Ventures.Tier.class);
            var reputation = new EnumMap<Ventures.Tier,Integer>(Ventures.Tier.class);
            var levels = configuredSection(config,defaults,path+".tiers");
            if (levels != null) for (String name : levels.getKeys(false)) {
                var level = configuredSection(config,defaults,path+".tiers."+name);
                var tier = tier(name,path+".tiers");
                ranks.put(tier,between(level,"min-rank",1,100));
                hours.put(tier,between(level,"hours",1,2160));
                reputation.put(tier,between(level,"reputation",0,10000));
            }
            int most = between(s,"max-reward-percent",1,1000);
            var cards = new ArrayList<Ventures.Card>();
            for (var row : s.getMapList("cards")) {
                String target = material(String.valueOf(row.get("target"))).name();
                var tier = tiers.getOrDefault(target,Ventures.Tier.LOCAL);
                if (!ranks.containsKey(tier)) throw new IllegalArgumentException(
                    "Експедиція по "+target+": додайте предмет до orders.difficulty, а категорію — до "+path+".tiers.");
                cards.add(card(row,path+".cards",target,hours.get(tier),reputation.get(tier),most,values));
            }
            expeditions = new Ventures.Expeditions(between(s,"every-hours",1,2160)*3600L,Map.copyOf(ranks),uniqueIds(cards,path));
        }
        var courier = Ventures.Courier.NONE;
        path = "orders.courier";
        s = configuredSection(config,defaults,path);
        if (s != null && s.getBoolean("enabled")) {
            int most = between(s,"max-reward-percent",1,1000), hours = between(s,"hours",1,720), reputation = between(s,"reputation",0,10000);
            var cards = new ArrayList<Ventures.Card>();
            for (var row : s.getMapList("cards"))
                cards.add(card(row,path+".cards",material(String.valueOf(row.get("target"))).name(),hours,reputation,most,values));
            courier = new Ventures.Courier(between(s,"every-hours",1,2160)*3600L,between(s,"reach",16,1024),uniqueIds(cards,path));
        }
        return new Ventures(tiers,expeditions,courier,books);
    }
    private static Ventures.Tier tier(String name,String path) {
        try { return Ventures.Tier.valueOf(name.trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("Невідома категорія складності в "+path+": "+name); }
    }
    private static Ventures.Card card(Map<?,?> row,String path,String target,int hours,int reputation,int mostPercent,ItemValues values) {
        String title = row.get("title") instanceof String text ? text.trim() : "";
        String where = path+" ("+(title.isEmpty()?target:title)+")";
        int goal = Bounds.whole(row.get("goal"),where+".goal",1,2304);
        String reward = material(row.get("reward") instanceof String text ? text : "EMERALD").name();
        if (title.isEmpty() || reward.equals(target)) throw new IllegalArgumentException("Перевірте "+where+": назва й нагорода.");
        int amount = Ventures.fairReward(values,target,goal,reward,Bounds.whole(row.get("amount"),where+".amount",1,2304),mostPercent);
        return new Ventures.Card(row.get("id") instanceof String id ? id.trim() : target.toLowerCase(Locale.ROOT)+"-"+goal,
            title,target,goal,reward,amount,
            row.get("hours")==null ? hours : Bounds.whole(row.get("hours"),where+".hours",1,2160),
            row.get("reputation")==null ? reputation : Bounds.whole(row.get("reputation"),where+".reputation",0,10000),
            Boolean.TRUE.equals(row.get("book")),Boolean.TRUE.equals(row.get("dragon")),
            row.get("reason") instanceof String reason ? reason : "");
    }
    private static List<Ventures.Card> uniqueIds(List<Ventures.Card> cards,String path) {
        var seen = new HashSet<String>();
        for (var card : cards) if (!seen.add(card.id())) throw new IllegalArgumentException("Повторюється id у "+path+": "+card.id());
        return List.copyOf(cards);
    }
    /** «minecraft:mending 1» */
    private static Book book(String text) {
        var parts = text.trim().split("\\s+");
        try {
            var book = new Book(parts[0],parts.length>1?Integer.parseInt(parts[1]):1);
            if (Items.stack(book.key()) != null) return book;
        } catch (IllegalArgumentException e) { /* said below */ }
        throw new IllegalArgumentException("Невідома книга в orders.special-books: "+text);
    }

    static TrustShop trustShop(ConfigurationSection config,Ventures ventures) {
        var defaults = config.getRoot().getDefaults();
        String path = "orders.trust-shop";
        var section = configuredSection(config,defaults,path);
        if (section == null || !section.getBoolean("enabled")) return TrustShop.NONE;
        var wares = new ArrayList<TrustShop.Ware>();
        var goods = configuredSection(config,defaults,path+".goods");
        if (goods != null) for (String id : goods.getKeys(false)) {
            var s = configuredSection(config,defaults,path+".goods."+id);
            if (s == null) throw new IllegalArgumentException("Некоректний товар у "+path+".goods: "+id);
            if (!s.getBoolean("enabled",true)) continue;
            // The prefix keeps it apart from an ordinary service with the same name.
            wares.add(new TrustShop.Ware(new Services.Good("trust-"+id,required(s,"title"),
                s.isSet("stock") ? items(config,defaults,path+".goods."+id+".stock") : Map.of(),between(s,"emeralds",1,2304),material(required(s,"output")).name(),
                between(s,"amount",1,2304),between(s,"minutes",1,10080)*60L),between(s,"rank",1,100),between(s,"every-hours",0,2160)*3600L));
        }
        var m = configuredSection(config,defaults,path+".manuscripts");
        var manuscripts = m == null || !m.getBoolean("enabled") || ventures.books().isEmpty() ? null : new TrustShop.Manuscripts(
            between(m,"rank",1,100),between(m,"emeralds",1,2304),between(m,"emeralds-per-cost",0,2304),
            between(m,"minutes",1,10080)*60L,between(m,"every-hours",0,2160)*3600L,ventures.books());
        if (wares.size() > 36) throw new IllegalArgumentException("У "+path+".goods може бути до 36 товарів.");
        return new TrustShop(List.copyOf(wares),manuscripts);
    }

    static OrderRotation.Personal personal(ConfigurationSection config) { return personal(config,Ventures.NONE); }
    static OrderRotation.Personal personal(ConfigurationSection config,Ventures ventures) {
        String path = "orders.personal.";
        if (!config.getBoolean(path+"enabled")) return OrderRotation.Personal.NONE;
        int hours = config.getInt(path+"hours"), specialHours = config.getInt(path+"special.every-hours");
        var sizes = Bounds.wholeList(config.get(path+"sizes"),path+"sizes",1,2304);
        var bonus = Bounds.wholeList(config.get(path+"bonus-percent"),path+"bonus-percent",0,400);
        var amounts = Bounds.wholeList(config.get(path+"special.amounts"),path+"special.amounts",0,2304);
        if (hours < 1 || specialHours < 1)
            throw new IllegalArgumentException("Перевірте orders.personal: hours і special.every-hours.");
        var rawItems = grown(config,path+"special.items",List.of("target","goal"),
            List.of("IRON_INGOT 16","LANTERN 12","BOOKSHELF 8","BREAD 48","BRICKS 32"));
        // A list by rank, or one number for everyone. 40 is what every version before 0.4.0 wrote into the saved config.
        Object reserve = config.get(path+"reserve-percent");
        if (reserve instanceof Integer old && old == 40 && config.getRoot() != null && config.getRoot().getDefaults() != null)
            reserve = config.getRoot().getDefaults().get(path+"reserve-percent");
        var reserves = reserve instanceof List<?> ? Bounds.wholeList(reserve,path+"reserve-percent",0,100) : List.<Integer>of();
        var specialItems = new ArrayList<OrderRotation.SpecialItem>();
        for (var entry : rawItems) {
            String title = String.valueOf(entry.get("title")).trim();
            String target = material(String.valueOf(entry.get("target"))).name();
            if (!(entry.get("goal") instanceof Integer goal) || goal < 1 || title.isEmpty()) {
                throw new IllegalArgumentException("Перевірте orders.personal.special.items: " + title);
            }
            specialItems.add(new OrderRotation.SpecialItem(title, target, goal,
                entry.get("reason") instanceof String reason ? reason : ""));
        }
        return new OrderRotation.Personal(hours*3600L, sizes, bonus,
            config.getInt(path+"special.min-rank"), specialHours*3600L,
            material(config.getString(path+"special.reward", "DIAMOND")).name(),
            amounts,
            Math.clamp(config.getInt(path+"reserve-percent",40),0,100),
            List.copyOf(specialItems), new OrderRotation.Personal.Trust(
                Bounds.whole(config.get(path+"special.per-player"),path+"special.per-player",0,1000),
                Bounds.whole(config.get(path+"special.book-rank"),path+"special.book-rank",0,100),reserves,ventures));
    }

    private static OrderRotation.Income income(ConfigurationSection section) {
        var items = new HashMap<String,OrderRotation.Stock>();
        if (section == null) return new OrderRotation.Income(0, Map.of());
        int hours = section.getInt("period-hours", 24);
        var list = section.getConfigurationSection("items");
        if (list != null) for (String name : list.getKeys(false)) {
            int amount = list.getInt(name+".amount"), cap = list.getInt(name+".cap");
            if (hours < 1 || amount < 1 || cap < 1) throw new IllegalArgumentException("Некоректний дохід села в orders.rotation.income: "+name);
            items.put(material(name).name(), new OrderRotation.Stock(amount, cap));
        }
        return new OrderRotation.Income(hours*3600L, Map.copyOf(items));
    }

    private static OrderRotation.Upkeep upkeep(ConfigurationSection section) {
        if (section == null || !section.getBoolean("enabled", true)) return OrderRotation.Upkeep.NONE;
        int hours = section.getInt("period-hours", 24), percent = section.getInt("percent", 25), keep = section.getInt("keep-percent", 50);
        if (hours < 1 || percent < 1 || percent > 100 || keep < 0 || keep > 99) throw new IllegalArgumentException(
            "Перевірте orders.rotation.consumption: period-hours від 1, percent 1–100, keep-percent 0–99.");
        return new OrderRotation.Upkeep(hours*3600L, percent, keep);
    }

    /** null when it is switched off. */
    static SparkControl sparkControl(ConfigurationSection config) {
        var s = configuredSection(config,config.getRoot().getDefaults(),"orders.spark-control");
        return s == null || !s.getBoolean("enabled") ? null : new SparkControl(
            between(s,"after-days",0,365), between(s,"players",1,100), between(s,"villagers",1,1000), between(s,"minutes",1,60));
    }

    static MerchantOrder.Rules merchants(ConfigurationSection config) {
        String path = "orders.merchants";
        if (config.isSet(path) && !config.isConfigurationSection(path))
            throw new IllegalArgumentException("Перевірте "+path+": тут має бути розділ із ключами.");
        var s = configuredSection(config,config.getRoot().getDefaults(),path);
        if (s == null || !s.getBoolean("deferred",true)) return MerchantOrder.OFF;
        return new MerchantOrder.Rules(true,
            between(s,"stock",1,64),
            between(s,"window-hours",1,168)*3600L,
            between(s,"minutes",1,1440)*60L);
    }

    static ItemValues itemValues(ConfigurationSection config) {
        String path="orders.values";
        if (config.isSet(path) && !config.isConfigurationSection(path))
            throw new IllegalArgumentException("Перевірте "+path+": тут має бути розділ із ключами.");
        var defaults=config.getRoot().getDefaults();
        var configured=config.isSet(path)?config.getConfigurationSection(path):null;
        var values=new TreeMap<String,Integer>();
        var fallback=defaults==null?null:defaults.getConfigurationSection(path);
        for (var section:java.util.Arrays.asList(fallback,configured)) {
            if (section==null) continue;
            for (String key:section.getKeys(false)) values.put(material(key).name(),between(section,key,1,10000));
        }
        return new ItemValues(values);
    }

    static Lighting lighting(ConfigurationSection config) {
        String path="orders.lighting";
        if (config.isSet(path) && !config.isConfigurationSection(path))
            throw new IllegalArgumentException("Перевірте "+path+": тут має бути розділ із ключами.");
        var s=configuredSection(config,config.getRoot().getDefaults(),path);
        if (s==null || !s.getBoolean("enabled",true)) return null;
        return new Lighting(between(s,"places",1,32),between(s,"spacing",4,12),
            between(s,"radius",12,48),between(s,"emeralds",1,8),between(s,"hours",1,168));
    }

    static Services services(ConfigurationSection config) {
        var defaults = config.getRoot().getDefaults();
        String path = "orders.services";
        var section = configuredSection(config,defaults,path);
        if (section == null || !section.getBoolean("enabled")) return Services.NONE;
        int keep = between(section,"keep-percent",0,100);
        var goods = new ArrayList<Services.Good>();
        String goodsPath=path+".goods";
        var list = configuredSection(config,defaults,goodsPath);
        var ids = new LinkedHashSet<String>();
        if (list!=null) ids.addAll(list.getKeys(false));
        // An older saved config can list every service it knew before a building opened one more.
        // An empty section still opts out of all goods, and custom lists keep their slot limit.
        var usual = defaults==null ? null : defaults.getConfigurationSection(goodsPath);
        if (!ids.isEmpty() && usual!=null) for (String id : usual.getKeys(false))
            if (ids.size()<18 && usual.isSet(id+".requires-project")) ids.add(id);
        for (String id : ids) {
            var s = configuredSection(config,defaults,goodsPath+"."+id);
            if (s == null) throw new IllegalArgumentException("Некоректна послуга в orders.services.goods: "+id);
            if (!s.getBoolean("enabled",true)) continue;
            var stock = items(config,defaults,path+".goods."+id+".stock");
            String requires=Objects.requireNonNullElse(s.getString("requires-project"),"");
            if (!requires.isEmpty() && !requires.equals(Project.STOREHOUSE) && !requires.equals(Project.BAKERY)
                    && !Project.EXTRA_KINDS.contains(requires))
                throw new IllegalArgumentException("Невідомий проєкт для послуги "+id);
            goods.add(new Services.Good(id, required(s,"title"), stock,
                between(s,"emeralds",0,2304), material(required(s,"output")).name(), between(s,"amount",1,2304), between(s,"minutes",1,10080)*60L,
                voice(config,defaults,path+".goods."+id,stock),requires));
        }
        if (goods.size() > 18) throw new IllegalArgumentException("У orders.services.goods може бути до 18 послуг.");
        Services.Scriptorium scriptorium = null;
        var s = configuredSection(config,defaults,path+".scriptorium");
        if (s != null && s.getBoolean("enabled")) scriptorium = new Services.Scriptorium(
            between(s,"slots",1,54), between(s,"copies-per-sample",1,1000), between(s,"daily-copies",1,1000), between(s,"minutes",1,10080)*60L,
            between(s,"emeralds",0,2304), between(s,"emeralds-per-cost",0,2304),
            items(config,defaults,path+".scriptorium.materials"),
            between(s,"discovery-reputation",0,10000), between(s,"idle-days",1,3650)*86400L,
            specialization(configuredSection(config,defaults,path+".scriptorium.specialization")), s.getBoolean("on-site",true));
        var n = configuredSection(config,defaults,path+".news");
        var g = configuredSection(config,defaults,path+".guard");
        var guard=g==null || !g.getBoolean("enabled") ? null : new Services.Watch(
            between(g,"emeralds",1,2304),between(g,"bread-per-shift",1,2304),between(g,"shift-hours",1,168)*3600L);
        var c = configuredSection(config,defaults,path+".contract");
        var contract=c==null || !c.getBoolean("enabled") ? null : new Services.Contract(
            between(c,"emeralds",1,2304),Objects.requireNonNullElse(c.getString("requires-project"),""));
        return new Services(keep, scriptorium, List.copyOf(goods), n == null || !n.getBoolean("enabled") ? null
            : new Services.News(between(n,"settle-minutes",0,10080)*60L, between(n,"audience-days",1,3650)*86400L),guard,contract);
    }

    static MaterialGroups materialGroups(ConfigurationSection config) {
        var defaults=config.getRoot().getDefaults();
        var section=configuredSection(config,defaults,"orders.material-groups");
        if (section==null) return MaterialGroups.DEFAULT;
        var map=new LinkedHashMap<String,MaterialGroups.Group>(MaterialGroups.DEFAULT.groups());
        for (String key:section.getKeys(false)) {
            var entry=section.getConfigurationSection(key);
            if (entry==null) continue;
            String normalized=MaterialGroups.normalizeKey(key);
            if (!normalized.startsWith("#")) normalized="#"+normalized;
            String label=entry.getString("label",normalized);
            var members=new ArrayList<String>();
            for (String m:entry.getStringList("items")) {
                members.add(material(m).name());
            }
            if (!members.isEmpty()) map.put(normalized,new MaterialGroups.Group(normalized,label,members));
        }
        return new MaterialGroups(map);
    }

    static BiomeCatalog biomeCatalog(ConfigurationSection config) {
        var defaults=config.getRoot().getDefaults();
        var section=configuredSection(config,defaults,"orders.biome-trades");
        if (section==null) return BiomeCatalog.DEFAULT;
        var map=new EnumMap<VillageTrade,List<OrderRotation.Candidate>>(VillageTrade.class);
        for (String biomeKey:section.getKeys(false)) {
            VillageTrade trade;
            try { trade=VillageTrade.valueOf(biomeKey.trim().toUpperCase(Locale.ROOT)); }
            catch (IllegalArgumentException ex) { continue; }
            var list=section.getMapList(biomeKey);
            var candidates=new ArrayList<OrderRotation.Candidate>();
            int idx=0;
            for (var row:list) {
                String label=row.get("label") instanceof String s?s.trim():"";
                String item=row.get("item") instanceof String s?s.trim():"";
                String payment=row.get("payment") instanceof String s?s.trim():"EMERALD";
                String reason=row.get("reason") instanceof String s?s.trim():"";
                int qty=row.get("quantity") instanceof Number n?n.intValue():16;
                int price=row.get("price") instanceof Number n?n.intValue():4;
                int stock=row.get("stock") instanceof Number n?n.intValue():qty*4;
                boolean both=!(row.get("sell") instanceof Boolean b) || b;
                if (item.isEmpty()) continue;
                String normItem=MaterialGroups.isGroup(item)?MaterialGroups.normalizeKey(item):material(item).name();
                String normPay=material(payment).name();
                if (normItem.equals(normPay)) continue;
                candidates.addAll(BiomeCatalog.candidatesFor(trade,idx++,
                    new BiomeCatalog.Entry(label,normItem,qty,normPay,price,reason,both,stock)));
            }
            if (!candidates.isEmpty()) map.put(trade,candidates);
        }
        return new BiomeCatalog(map);
    }

    static SurplusMarket surplusMarket(ConfigurationSection config) {
        var defaults=config.getRoot().getDefaults();
        var section=configuredSection(config,defaults,"orders.surplus");
        if (section==null || !section.getBoolean("enabled",false)) return SurplusMarket.NONE;
        var items=new ArrayList<SurplusMarket.Item>();
        for (var row:section.getMapList("items")) {
            String rawItem=row.get("item") instanceof String s?s.trim():"";
            if (rawItem.isEmpty()) continue;
            String item=MaterialGroups.isGroup(rawItem)?MaterialGroups.normalizeKey(rawItem):material(rawItem).name();
            String label=row.get("label") instanceof String s?s.trim():item;
            int batch=row.get("batch") instanceof Number n?n.intValue():64;
            int emeralds=row.get("emeralds") instanceof Number n?n.intValue():2;
            String reason=row.get("reason") instanceof String s?s.trim():"";
            items.add(new SurplusMarket.Item(item,label,batch,emeralds,reason));
        }
        return new SurplusMarket(true,
            section.getInt("slots-per-day",2),
            section.getInt("min-batch",64),
            section.getInt("max-batch",256),
            section.getInt("hours",24),
            section.getInt("reputation-bonus",16),
            config.getInt("orders.values.EMERALD",16),
            items);
    }

    static HaulConfig haulConfig(ConfigurationSection config) {
        var defaults=config.getRoot().getDefaults();
        var section=configuredSection(config,defaults,"orders.haul");
        if (section==null || !section.getBoolean("enabled",true)) return HaulConfig.NONE;
        return new HaulConfig(
            true,
            section.getInt("min-batch",256),
            section.getInt("max-batch",640),
            section.getInt("bale-size",64),
            section.getBoolean("bales-enabled",true),
            section.getInt("surplus-threshold-percent",70),
            section.getInt("deficit-threshold-percent",40),
            section.getLong("cooldown-hours",24)*3600L,
            section.getInt("routes-per-village",2),
            section.getInt("hours",60),
            section.getInt("max-distance",4096),
            section.getInt("established-threshold",3),
            section.getInt("established-reward-bonus-percent",25),
            section.getInt("established-batch-bonus-percent",25),
            section.getInt("established-service-discount-percent",15),
            section.getInt("distance-bonus-per-100-blocks",10),
            section.getInt("max-distance-bonus-percent",60));
    }

    static EndgameConfig endgameConfig(ConfigurationSection config) {
        var defaults=config.getRoot().getDefaults();
        var section=configuredSection(config,defaults,"orders.endgame");
        if (section==null) return EndgameConfig.NONE;
        boolean requireDragon=section.getBoolean("require-dragon",true);
        String milestoneKey=section.getString("milestone-key",EndgameConfig.DEFAULT_MILESTONE);
        var tiers=new ArrayList<EndgameConfig.TierEstimate>();
        for (var row:section.getMapList("repeatable-tiers")) {
            String id=row.get("id") instanceof String s?s.trim():"";
            String title=row.get("title") instanceof String s?s.trim():id;
            int tier=row.get("tier") instanceof Number n?n.intValue():3;
            int reward=row.get("reward-emeralds") instanceof Number n?n.intValue():8;
            var needs=new TreeMap<String,Integer>();
            if (row.get("needs") instanceof Map<?,?> rawNeeds) {
                for (var ne:rawNeeds.entrySet()) {
                    String k=String.valueOf(ne.getKey()).trim();
                    String norm=MaterialGroups.isGroup(k)?MaterialGroups.normalizeKey(k):material(k).name();
                    int q=ne.getValue() instanceof Number num?Math.max(1,num.intValue()):64;
                    needs.put(norm,q);
                }
            }
            if (!id.isEmpty() && !needs.isEmpty()) tiers.add(new EndgameConfig.TierEstimate(id,title,tier,needs,reward));
        }
        var civic=endgameCandidates(section.getMapList("civic-orders"),"civic-");
        var dragon=endgameCandidates(section.getMapList("dragon-orders"),"dragon-");
        var upkeep=new TreeMap<String,Integer>();
        var upSec=section.getConfigurationSection("fortification-upkeep");
        if (upSec!=null) for (String k:upSec.getKeys(false)) upkeep.put(material(k).name(),Math.max(1,upSec.getInt(k)));
        return new EndgameConfig(requireDragon,milestoneKey,tiers,civic,dragon,upkeep);
    }

    private static List<OrderRotation.Candidate> endgameCandidates(List<Map<?,?>> rawList,String prefix) {
        var out=new ArrayList<OrderRotation.Candidate>();
        int idx=0;
        for (var row:rawList) {
            String id=row.get("id") instanceof String s?s.trim():(prefix+(idx++));
            String title=row.get("title") instanceof String s?s.trim():id;
            String rawItem=row.get("item") instanceof String s?s.trim():"";
            if (rawItem.isEmpty()) continue;
            String item=MaterialGroups.isGroup(rawItem)?MaterialGroups.normalizeKey(rawItem):material(rawItem).name();
            String reward=row.get("reward") instanceof String s?material(s.trim()).name():"EMERALD";
            int goal=row.get("goal") instanceof Number n?Math.max(1,n.intValue()):64;
            int amount=row.get("amount") instanceof Number n?Math.max(1,n.intValue()):4;
            int hours=row.get("hours") instanceof Number n?Math.max(1,n.intValue()):48;
            int stock=row.get("stock") instanceof Number n?Math.max(goal,n.intValue()):goal*2;
            String reason=row.get("reason") instanceof String s?s.trim():"Пізній контракт громади";
            out.add(new OrderRotation.Candidate(prefix+id,
                new Spec(title,Spec.Kind.SUPPLY,item,"","",goal,reward,amount,hours,false,reason),stock));
        }
        return out;
    }

    static VillageVoices villageVoices(ConfigurationSection config) {
        var section=configuredSection(config,config.getRoot().getDefaults(),"orders.voices");
        if (section==null) return VillageVoices.DEFAULT;
        var map=new EnumMap<VillageVoices.Role,Map<VillageVoices.Situation,List<String>>>(VillageVoices.Role.class);
        for (String roleKey:section.getKeys(false)) {
            var rSec=section.getConfigurationSection(roleKey);
            if (rSec==null) continue;
            var role=VillageVoices.Role.parse(roleKey);
            var bySit=new EnumMap<VillageVoices.Situation,List<String>>(VillageVoices.Situation.class);
            for (String sitKey:rSec.getKeys(false)) {
                VillageVoices.Situation sit;
                try { sit=VillageVoices.Situation.valueOf(sitKey.trim().toUpperCase(Locale.ROOT)); }
                catch (IllegalArgumentException ex) { continue; }
                var lines=rSec.getStringList(sitKey);
                if (!lines.isEmpty()) bySit.put(sit,lines);
            }
            if (!bySit.isEmpty()) map.put(role,bySit);
        }
        return new VillageVoices(map);
    }
    /** Words for goods the administrator has not described come from the defaults, if the material is the same. */
    private static Services.Voice voice(ConfigurationSection config, ConfigurationSection defaults, String path, Map<String,Integer> stock) {
        var usual = defaults == null ? null : defaults.getConfigurationSection(path+".stock");
        boolean same = usual != null && usual.getKeys(false).equals(stock.keySet());
        var own = config.isSet(path+".lacking") ? config.getConfigurationSection(path+".lacking") : null;
        if (own == null && config.isSet(path+".lacking"))
            throw new IllegalArgumentException("Перевірте "+path+".lacking: потрібно {ПРЕДМЕТ: \"текст\"}.");
        var texts = new HashMap<String,String>();
        for (String item : stock.keySet()) {
            String text = phrase(config,path+".lacking."+item);
            if (!text.isEmpty()) texts.put(item,text);
        }
        if (own != null) for (String name : own.getKeys(false)) {
            String item = material(name).name();
            if (!stock.containsKey(item)) throw new IllegalArgumentException("Перевірте "+path+".lacking: "+item+" немає в stock.");
            texts.put(item,phrase(config,path+".lacking."+name));
        }
        // An empty text means that the administrator wants the general words.
        texts.values().removeIf(String::isEmpty);
        return new Services.Voice(same || config.isSet(path+".working") ? phrase(config,path+".working") : "",Map.copyOf(texts));
    }
    private static String phrase(ConfigurationSection config, String path) {
        String text = Objects.requireNonNullElse(config.getString(path),"").trim();
        if (text.length() > 64 || text.contains("\n") || text.contains("§"))
            throw new IllegalArgumentException("Перевірте "+path+": один рядок до 64 символів.");
        return text;
    }

    private static Services.Specialization specialization(ConfigurationSection s) {
        if (s == null || !s.getBoolean("enabled")) return Services.Specialization.NONE;
        boolean strict = s.getBoolean("strict", false);
        int specEm = between(s,"specialty-emerald-percent",10,400);
        int specCp = between(s,"specialty-copies-percent",10,400);
        int specTm = between(s,"specialty-time-percent",10,400);
        int offEm = between(s,"off-specialty-emerald-percent",10,400);
        int offCp = between(s,"off-specialty-copies-percent",10,400);
        var biomes = new EnumMap<VillageTrade, Services.Specialty>(VillageTrade.class);
        var list = s.getConfigurationSection("biomes");
        if (list != null) for (String key : list.getKeys(false)) {
            VillageTrade trade;
            try {
                trade = VillageTrade.valueOf(key.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Невідомий біом у orders.services.scriptorium.specialization.biomes: "+key);
            }
            var entry = list.getConfigurationSection(key);
            if (entry == null) throw new IllegalArgumentException("Некоректна секція біому у specialization.biomes: "+key);
            String title = required(entry,"title");
            String summary = required(entry,"summary");
            var enchants = new LinkedHashSet<String>();
            for (String raw : entry.getStringList("enchantments")) {
                String normalized = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
                if (!normalized.isEmpty()) enchants.add(normalized);
            }
            if (enchants.isEmpty()) throw new IllegalArgumentException(
                "У orders.services.scriptorium.specialization.biomes."+key+".enchantments має бути хоча б один чар.");
            biomes.put(trade, new Services.Specialty(title, summary, Set.copyOf(enchants)));
        }
        return new Services.Specialization(strict, specEm, specCp, specTm, offEm, offCp, biomes);
    }

    /** A key that is missing here and in the defaults is an error too: a forgotten price must not make the goods free. */
    private static int between(ConfigurationSection section, String key, int least, int most) {
        int value = section.getInt(key);
        if (!section.isInt(key) || value < least || value > most)
            throw new IllegalArgumentException("Перевірте "+section.getCurrentPath()+"."+key+": ціле число від "+least+" до "+most+".");
        return value;
    }

    /** Emeralds are the fee and burn, so they cannot also be a material. */
    private static Map<String,Integer> items(ConfigurationSection config, ConfigurationSection defaults, String path) {
        var section = configuredSection(config,defaults,path);
        if (section == null) throw new IllegalArgumentException("Перевірте "+path+": потрібно {ПРЕДМЕТ: кількість} або {}, якщо матеріалів немає.");
        var items = new TreeMap<String,Integer>();
        for (String name : section.getKeys(false)) {
            String item = material(name).name();
            if (item.equals(Services.EMERALD)) throw new IllegalArgumentException("Смарагди задаються окремо, а не в "+path+".");
            items.put(item, between(section,name,1,2304));
        }
        return Collections.unmodifiableMap(items);
    }

    private static ConfigurationSection configuredSection(ConfigurationSection config, ConfigurationSection defaults, String path) {
        if (config.isSet(path)) return config.getConfigurationSection(path);
        return defaults == null ? null : defaults.getConfigurationSection(path);
    }

}
