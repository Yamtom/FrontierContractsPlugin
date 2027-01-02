package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

record RegionalEconomy(Map<VillageTrade,Profile> profiles,List<Need> events,int maxDistance,int routeSlots,int hours,
                       int smithsForForge,Map<String,VillageTrade> overrides,HaulConfig haul) {
    RegionalEconomy(Map<VillageTrade,Profile> profiles,List<Need> events,int maxDistance,int routeSlots,int hours,
                    int smithsForForge,Map<String,VillageTrade> overrides) {
        this(profiles,events,maxDistance,routeSlots,hours,smithsForForge,overrides,HaulConfig.NONE);
    }
    RegionalEconomy(Map<VillageTrade,Profile> profiles,List<Need> events,int maxDistance,int routeSlots,int hours) {
        this(profiles,events,maxDistance,routeSlots,hours,0,Map.of(),HaulConfig.NONE);
    }
    static final RegionalEconomy NONE=new RegionalEconomy(Map.of(),List.of(),0,0,0);

    record Need(String item,int target,int lot,String reward,int purchase,int freight,String reason) {
        OrderRotation.Candidate fallback() {
            return new OrderRotation.Candidate("economy-"+item.toLowerCase(java.util.Locale.ROOT),
                new Spec("Поповнення запасів",Spec.Kind.SUPPLY,item,"","",lot,reward,purchase,48,false,reason),target);
        }
    }

    record Production(OrderRotation.Recipe recipe,Map<String,Integer> extraInputs,int seconds,int goal,String project) {}

    record Profile(OrderRotation.Income income,Map<String,Integer> exports,List<Need> imports,Production production) {}

    Profile profile(OrderStore store,String pool) throws SQLException {
        if (pool==null || profiles.isEmpty()) return null;
        var trade=trade(store,pool);
        return trade==null?null:profiles.get(trade);
    }

    VillageTrade trade(OrderStore store,String pool) throws SQLException {
        if (pool==null) return null;
        var trade=store.villageTrade(pool);
        if (trade==null) return null;
        var override=overrides.get(pool);
        if (override!=null) return override;
        if (smithsForForge>0 && trade==VillageTrade.PLAINS && store.hasForge(pool)) return VillageTrade.DESERT;
        return trade;
    }

    void produce(OrderStore store,String pool,Profile profile,ToIntFunction<String> capacity) throws SQLException {
        var production=profile.production();
        if (production==null || store.pendingBatch(pool)!=null) return;
        if (!production.project().isEmpty()) {
            var project=store.project(pool,production.project());
            if (project==null || !project.done()) return;
        }
        var recipe=production.recipe();
        var room=store.room(pool,recipe.output(),capacity.applyAsInt(recipe.output()));
        if (recipe.produced()>room.free() || room.stock()+room.taken()+recipe.produced()>production.goal()) return;
        if (store.quantity(OrderStore.fund(pool),recipe.input())<recipe.consumed()) return;
        for (var input:production.extraInputs().entrySet())
            if (store.quantity(OrderStore.fund(pool),input.getKey())<input.getValue()) return;
        store.startBatch(pool,recipe,production.seconds(),production.extraInputs());
    }

    void dispatch(OrderStore store,String destination,List<Need> needs,List<VillageLife.Mood> moods,
                  ToIntFunction<String> capacity) throws SQLException {
        dispatch(store,destination,needs,moods,capacity,0);
    }

    void dispatch(OrderStore store,String destination,List<Need> needs,List<VillageLife.Mood> moods,
                  ToIntFunction<String> capacity,int extraSlots) throws SQLException {
        int totalSlots=routeSlots+Math.max(0,extraSlots);
        if (totalSlots==0 || needs.isEmpty()) return;
        long slots=totalSlots-store.activeRoutes(destination);
        if (slots<=0) return;
        var arrival=store.villageBell(destination);
        if (arrival==null) return;
        var bells=store.allVillageBells();
        for (var need:needs) {
            if (store.hasActiveRoute(destination,need.item())) continue;
            int limit=capacity.applyAsInt(need.item());
            int target=VillageLife.demand(moods,need.item(),need.target());
            if (limit>0) target=Math.min(target,limit);
            var fallback=untouchedFallback(store,destination,need);
            long ignored=fallback==null?0:fallback.id();
            long missing=target-store.projectedStock(destination,need.item(),ignored);
            var room=store.room(destination,need.item(),limit);
            long space=room.free();
            if (limit>0 && fallback!=null) space+=fallback.spec().goal();
            long funds=store.quantity(OrderStore.fund(destination),need.reward());
            if (fallback!=null && fallback.spec().reward().equals(need.reward())) funds+=fallback.spec().amount();
            long lots=Math.min(Math.min(missing,space)/need.lot(),funds/need.freight());
            if (lots<1) continue;
            String source=null;
            double bestDistance=maxDistance;
            for (var entry:bells.entrySet()) {
                var departure=entry.getValue();
                if (entry.getKey().equals(destination) || !arrival.world().equals(departure.world())) continue;
                double distance=Math.hypot((double)arrival.x()-departure.x(),(double)arrival.z()-departure.z());
                if (distance<48 || distance>bestDistance) continue;
                if (distance==bestDistance && source!=null && entry.getKey().compareTo(source)>0) continue;
                var supplier=profile(store,entry.getKey());
                if (supplier==null || !supplier.exports().containsKey(need.item())) continue;
                long surplus=store.quantity(OrderStore.fund(entry.getKey()),need.item())-supplier.exports().get(need.item());
                if (surplus<need.lot()) continue;
                source=entry.getKey();
                bestDistance=distance;
            }
            if (source==null) continue;
            var supplier=profile(store,source);
            long spare=store.quantity(OrderStore.fund(source),need.item())-supplier.exports().get(need.item());
            int take=(int)Math.min(Math.min(lots,spare/need.lot()),4);
            double distance=Math.hypot((double)arrival.x()-bells.get(source).x(),(double)arrival.z()-bells.get(source).z());
            boolean established=haul.enabled() && store.isEstablishedRoute(source,destination,haul.establishedThreshold());
            int reward=haul.enabled() ? haul.rewardFor(take*need.freight(),distance,established) : take*need.freight();
            if (reward>funds) reward=(int)Math.max(take*need.freight(),funds);
            if (fallback!=null) store.cancel(fallback.id());
            String label=name(store,source)+" → "+name(store,destination);
            if (established) label="★ "+label;
            var spec=new Spec(label,Spec.Kind.DELIVER,need.item(),
                point(bells.get(source)),point(arrival),take*need.lot(),need.reward(),reward,hours,false,need.reason());
            store.publishRoute(source,destination,spec,limit);
            store.markRoutePublished(source,destination,need.item());
            if (--slots==0) return;
        }
    }

    /**
     * Auto-generates large inter-village {@code DELIVER} caravan routes (256–640 units, multiples of
     * {@link HaulConfig#baleSize()}) between villages with known bells based on surplus/deficit ratios
     * ({@code >70% / <40%}) or cross-biome pairing, respecting cooldowns and established route bonuses.
     */
    int dispatchInterVillageHauls(OrderStore store,String destination,Map<String,Integer> goals,
                                  ToIntFunction<String> capacity,ItemValues values,int extraSlots) throws SQLException {
        if (!haul.enabled() || haul.routesPerVillage()<=0) return 0;
        long slots=haul.routesPerVillage()+Math.max(0,extraSlots)-store.activeRoutes(destination);
        if (slots<=0) return 0;
        var arrival=store.villageBell(destination);
        if (arrival==null) return 0;
        var dstTrade=trade(store,destination);
        var bells=store.allVillageBells();
        long now=store.time();
        int created=0;

        for (var goalEntry:goals.entrySet()) {
            if (slots<=0) break;
            String item=goalEntry.getKey();
            if (MaterialGroups.isGroup(item)) continue;
            int dstGoal=Math.max(1,goalEntry.getValue());
            long dstProjected=store.projectedStock(destination,item,0);
            int dstPct=(int)(dstProjected*100L/dstGoal);
            if (dstPct>haul.deficitThresholdPercent()) continue;
            int limit=capacity.applyAsInt(item);
            var room=store.room(destination,item,limit);
            long space=limit>0 ? room.free() : Math.max(haul.maxBatch(),(long)dstGoal-dstProjected);
            if (space<haul.minBatch()) continue;

            String bestSource=null;
            double bestDistance=haul.maxDistance();
            boolean bestCrossBiome=false;
            long bestSpare=0;
            for (var entry:bells.entrySet()) {
                String candidate=entry.getKey();
                if (candidate.equals(destination)) continue;
                var dep=entry.getValue();
                if (!arrival.world().equals(dep.world())) continue;
                double dist=Math.hypot((double)arrival.x()-dep.x(),(double)arrival.z()-dep.z());
                if (dist<48 || dist>haul.maxDistance()) continue;
                if (store.hasActiveRouteBetween(candidate,destination,item)) continue;
                long last=store.lastRoutePublished(candidate,destination,item);
                if (haul.cooldownSeconds()>0 && last>0 && now-last<haul.cooldownSeconds()) continue;
                long srcStock=store.quantity(OrderStore.fund(candidate),item);
                int srcGoal=Math.max(1,dstGoal);
                int srcPct=(int)(srcStock*100L/srcGoal);
                var srcTrade=trade(store,candidate);
                boolean crossBiome=srcTrade!=null && dstTrade!=null && srcTrade!=dstTrade;
                if (srcPct<haul.surplusThresholdPercent() && !crossBiome) continue;
                long keep=srcGoal/2L;
                long spare=srcStock-keep;
                if (spare<haul.minBatch()) continue;
                if (bestSource==null || (crossBiome && !bestCrossBiome) || (crossBiome==bestCrossBiome && dist<bestDistance)) {
                    bestSource=candidate;
                    bestDistance=dist;
                    bestCrossBiome=crossBiome;
                    bestSpare=spare;
                }
            }
            if (bestSource==null) continue;
            boolean established=store.isEstablishedRoute(bestSource,destination,haul.establishedThreshold());
            int batch=haul.batchSize(bestSpare,space,established);
            if (batch<haul.minBatch()) continue;

            String rewardItem="EMERALD";
            long fundEmeralds=store.quantity(OrderStore.fund(destination),rewardItem);
            int unitWorth=(values!=null && values.unit(item)!=null) ? values.unit(item) : 1;
            int emeraldWorth=values!=null ? values.emeraldUnits() : 16;
            int baseFreight=Math.max(2,(int)Math.round((double)unitWorth*batch/(emeraldWorth*4.0)));
            int reward=haul.rewardFor(baseFreight,bestDistance,established);
            if (fundEmeralds<reward) {
                rewardItem="COBBLESTONE";
                long cobble=store.quantity(OrderStore.fund(destination),rewardItem);
                int cobbleReward=Math.max(4,batch/8);
                reward=haul.rewardFor(cobbleReward,bestDistance,established);
                if (cobble<reward) continue;
            }

            String label=name(store,bestSource)+" → "+name(store,destination);
            if (established) label="★ "+label;
            String reason=established
                ? "Налагоджений караван · +" + haul.establishedRewardBonusPercent() + "% до плати"
                : (bestCrossBiome ? "Міжбіомний караван · тюки по " + haul.baleSize() + " шт." : "Великий вантажний рейс між селами");
            var spec=new Spec(label,Spec.Kind.DELIVER,item,
                point(bells.get(bestSource)),point(arrival),batch,rewardItem,reward,haul.hours(),false,reason);
            store.publishRoute(bestSource,destination,spec,limit);
            store.markRoutePublished(bestSource,destination,item);
            created++;
            slots--;
        }
        return created;
    }

    private static OrderStore.Order untouchedFallback(OrderStore store,String pool,Need need) throws SQLException {
        long id=store.lastRotationOrder(pool,need.fallback().id());
        if (id==0) return null;
        var order=store.order(id);
        return order.state().equals("OPEN") && order.end()>store.time() && order.done()==0?order:null;
    }

    private static String point(OrderStore.BellPos pos) {
        return new Templates.Point(pos.world(),pos.x(),pos.y(),pos.z(),12).encode();
    }

    private static String name(OrderStore store,String pool) throws SQLException {
        String name=store.villageName(pool);
        return name==null?OrderStore.villageLabel(pool):name;
    }
}
