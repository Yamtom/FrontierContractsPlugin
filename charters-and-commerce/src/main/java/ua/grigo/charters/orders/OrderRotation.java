package ua.grigo.charters.orders;

import java.util.List;
import java.util.Map;

/** What the administrator configured. Every decision made from it belongs to {@link OrderEngine}. */
record OrderRotation(String pool, int slots, List<Candidate> candidates, Income income, long staleSeconds,
                     VillageLife life) {
    OrderRotation(String pool,int slots,List<Candidate> candidates,Income income,long staleSeconds) {
        this(pool,slots,candidates,income,staleSeconds,VillageLife.NONE);
    }
    OrderRotation(String pool, int slots, List<Candidate> candidates) {
        this(pool,slots,candidates,new Income(0,Map.of()),0);
    }
    /** What a settlement produces on its own, once per period and only up to the cap. */
    record Income(long periodSeconds, Map<String,Stock> items) {}
    record Stock(int amount, int cap) {}
    record Candidate(String id, Spec spec, int desiredStock) {}
    record SpecialItem(String title, String target, int goal) {}
    /** Lists are indexed by rank, the first entry for the first rank; a short list repeats its last entry. */
    record Personal(long everySeconds, List<Integer> sizes, List<Integer> bonusPercent,
                    int specialRank, long specialEverySeconds, String specialReward, List<Integer> specialAmounts,
                    int reservePercent, List<SpecialItem> specialItems) {
        Personal(long everySeconds, List<Integer> sizes, List<Integer> bonusPercent,
                 int specialRank, long specialEverySeconds, String specialReward, List<Integer> specialAmounts,
                 int reservePercent) {
            this(everySeconds, sizes, bonusPercent, specialRank, specialEverySeconds, specialReward, specialAmounts,
                reservePercent, List.of());
        }
        static final Personal NONE = new Personal(0,List.of(),List.of(),0,0,"",List.of(),0,List.of());
        static int at(List<Integer> list,int rank) { return list.get(Math.min(rank,list.size())-1); }
    }
}
