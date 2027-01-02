package ua.grigo.charters.orders;

import java.util.List;
import java.util.Map;

/** What the administrator configured. Every decision made from it belongs to {@link OrderEngine}. */
record OrderRotation(String pool, int slots, List<Candidate> candidates, Income income, long staleSeconds,
                     long carpentrySeconds, Upkeep upkeep, Recipe carpentry, Candidate plankTrade, VillageLife life) {
    record Recipe(String id,String input,int consumed,String output,int produced) {}
    static final Recipe CARPENTRY=new Recipe("spruce_planks","SPRUCE_LOG",4,"SPRUCE_PLANKS",16);
    static final int DEFAULT_PLANK_TRADE_STONE=16;
    static final long DEFAULT_CARPENTRY_SECONDS=300;
    static Candidate plankTradeFor(Recipe recipe, int stoneGoal) {
        return new Candidate("region-taiga-planks",
            new Spec("Бруківка за ялинові дошки",Spec.Kind.SUPPLY,"COBBLESTONE","","",stoneGoal,
                recipe.output(),recipe.produced(),48,false,"Муляр лагодить підмурок майстерні"),
            Math.max(stoneGoal * 3, 48));
    }
    private static final Candidate PLANK_TRADE=plankTradeFor(CARPENTRY, DEFAULT_PLANK_TRADE_STONE);
    record CarpentrySetup(int seconds, Recipe recipe, Candidate plankTrade) {}
    static CarpentrySetup configuredCarpentry(boolean enabled, int seconds, int inputLogs, int outputPlanks, int plankStone) {
        if (enabled && (seconds < 1 || inputLogs < 1 || outputPlanks < 1 || plankStone < 1)) {
            throw new IllegalArgumentException(
                "Перевірте orders.rotation.carpentry: batch-seconds, input-logs, output-planks і plank-trade-stone мають бути додатними.");
        }
        var recipe = new Recipe(CARPENTRY.id(), CARPENTRY.input(), Math.max(1, inputLogs),
            CARPENTRY.output(), Math.max(1, outputPlanks));
        return new CarpentrySetup(enabled ? seconds : 0, recipe, plankTradeFor(recipe, Math.max(1, plankStone)));
    }
    static String resolveReason(boolean explicitReason, String configuredReason, String defaultReason) {
        return explicitReason ? (configuredReason == null ? "" : configuredReason)
            : (defaultReason == null ? "" : defaultReason);
    }
    /** What a settlement produces on its own, once per period and only up to the cap. */
    record Income(long periodSeconds, Map<String,Stock> items) {}
    record Stock(int amount, int cap) {}
    /**
     * What a settlement uses up on its own, once per period: percent of each stock goal, and never below keepPercent
     * of it. Without it a settlement that has met every goal would never ask for anything again.
     */
    record Upkeep(long periodSeconds, int percent, int keepPercent) {
        static final Upkeep NONE = new Upkeep(0,0,0);
    }
    record SpecialItem(String title, String target, int goal, String reason) {
        SpecialItem(String title,String target,int goal) { this(title,target,goal,""); }
    }
    /** Lists are indexed by rank, the first entry for the first rank; a short list repeats its last entry. */
    record Personal(long everySeconds, List<Integer> sizes, List<Integer> bonusPercent,
                    int specialRank, long specialEverySeconds, String specialReward, List<Integer> specialAmounts,
                    int reservePercent, List<SpecialItem> specialItems, Trust trust) {
        /**
         * What grows with the ranks. perPlayer: the elder's requests of one player in all settlements during
         * specialEverySeconds, 0 for any number. bookRank: from here on the request also brings a book of the local
         * school, 0 for never. reserve: the share of the fund by rank; empty leaves reservePercent for everyone.
         */
        record Trust(int perPlayer, int bookRank, List<Integer> reserve, Ventures ventures) {
            static final Trust NONE = new Trust(0,0,List.of(),Ventures.NONE);
        }
        /** More would ask for whole chests of iron at the last ranks. */
        static final int MOST_SCALE = 4;
        Personal(long everySeconds, List<Integer> sizes, List<Integer> bonusPercent,
                 int specialRank, long specialEverySeconds, String specialReward, List<Integer> specialAmounts,
                 int reservePercent, List<SpecialItem> specialItems) {
            this(everySeconds, sizes, bonusPercent, specialRank, specialEverySeconds, specialReward, specialAmounts,
                reservePercent, specialItems, Trust.NONE);
        }
        int reserve(int rank) { return trust.reserve().isEmpty() ? reservePercent : at(trust.reserve(),rank); }
        Personal(long everySeconds, List<Integer> sizes, List<Integer> bonusPercent,
                 int specialRank, long specialEverySeconds, String specialReward, List<Integer> specialAmounts,
                 int reservePercent) {
            this(everySeconds, sizes, bonusPercent, specialRank, specialEverySeconds, specialReward, specialAmounts,
                reservePercent, List.of());
        }
        static final Personal NONE = new Personal(0,List.of(),List.of(),0,0,"",List.of(),0,List.of());
        static int at(List<Integer> list,int rank) { return list.get(Math.min(rank,list.size())-1); }
    }

    OrderRotation(String pool, int slots, List<Candidate> candidates) {
        this(pool,slots,candidates,new Income(0,Map.of()),0);
    }
    OrderRotation(String pool,int slots,List<Candidate> candidates,Income income,long staleSeconds) {
        this(pool,slots,candidates,income,staleSeconds,DEFAULT_CARPENTRY_SECONDS);
    }
    OrderRotation(String pool,int slots,List<Candidate> candidates,Income income,long staleSeconds,long carpentrySeconds) {
        this(pool,slots,candidates,income,staleSeconds,carpentrySeconds,Upkeep.NONE);
    }
    OrderRotation(String pool,int slots,List<Candidate> candidates,Income income,long staleSeconds,
                  long carpentrySeconds,Upkeep upkeep) {
        this(pool,slots,candidates,income,staleSeconds,carpentrySeconds,upkeep,CARPENTRY,PLANK_TRADE,VillageLife.NONE);
    }
    boolean hasCarpentry(VillageTrade trade) {
        return trade==VillageTrade.TAIGA && carpentrySeconds>0 && !candidates.isEmpty();
    }
    record Workshop(OrderStore.Batch batch,long logs,long planks,long reserved) {}
    enum WorkshopState { WAITING_LOGS, PREPARING, WORKING, READY }
    record WorkshopStatus(WorkshopState state, String headline, String detail, String actionBar) {}
    static String formatDuration(long seconds) {
        if (seconds<60) return "менше хвилини";
        long days=seconds/86400, hours=seconds%86400/3600, minutes=seconds%3600/60;
        if (days>0) return days+" д "+hours+" год";
        return hours>0 ? hours+" год "+minutes+" хв" : minutes+" хв";
    }
    static WorkshopStatus describeWorkshop(Workshop workshop,int needed,long nowEpochSeconds) {
        var batch=workshop.batch();
        if (batch!=null) {
            String left=formatDuration(Math.max(0,batch.readyAt()-nowEpochSeconds));
            return new WorkshopStatus(WorkshopState.WORKING,
                "У роботі · "+left,
                "Очікуємо дощок: "+batch.produced(),
                "Майстерня: "+left);
        }
        if (workshop.planks()+workshop.reserved()>0) {
            long total=workshop.planks()+workshop.reserved();
            return new WorkshopStatus(WorkshopState.READY,
                "Готово · ялинові дошки",
                "Вільно: "+workshop.planks()+" · На оплату: "+workshop.reserved(),
                "Майстерня: готово ("+total+" дощок)");
        }
        if (workshop.logs()>=needed) {
            return new WorkshopStatus(WorkshopState.PREPARING,
                "Готується до роботи",
                "Ялинові колоди: "+Math.min(needed,workshop.logs())+"/"+needed,
                "Майстерня: запуск партії");
        }
        return new WorkshopStatus(WorkshopState.WAITING_LOGS,
            "Очікує матеріалів",
            "Ялинові колоди: "+Math.min(needed,workshop.logs())+"/"+needed,
            "");
    }
    record Candidate(String id, Spec spec, int desiredStock) {
        boolean regional() { return id.startsWith("region-"); }
    }
}
