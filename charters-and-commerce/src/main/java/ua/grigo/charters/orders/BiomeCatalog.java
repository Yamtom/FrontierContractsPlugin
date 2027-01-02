package ua.grigo.charters.orders;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Configurable catalog of biome-specific trade goods loaded from {@code orders.biome-trades.<BIOME>}.
 * Falls back to {@link VillageTrade#catalog()} when a biome has no configured entries.
 */
record BiomeCatalog(Map<VillageTrade, List<OrderRotation.Candidate>> entries) {
    BiomeCatalog {
        var copy = new EnumMap<VillageTrade, List<OrderRotation.Candidate>>(VillageTrade.class);
        if (entries != null) {
            for (var e : entries.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                    copy.put(e.getKey(), List.copyOf(e.getValue()));
                }
            }
        }
        entries = Map.copyOf(copy);
    }

    static final BiomeCatalog DEFAULT = new BiomeCatalog(Map.of());

    record Entry(String label, String item, int quantity, String payment, int price, String reason,
                 boolean buyAndSell, int desiredStock) {
        Entry {
            if (item == null || item.isBlank() || payment == null || payment.isBlank()) {
                throw new IllegalArgumentException("Biome trade item and payment must be set.");
            }
            item = item.trim().toUpperCase(Locale.ROOT);
            payment = payment.trim().toUpperCase(Locale.ROOT);
            quantity = Math.max(1, quantity);
            price = Math.max(1, price);
            desiredStock = desiredStock > 0 ? desiredStock : quantity * 4;
            label = (label == null || label.isBlank()) ? item : label.trim();
            reason = reason == null ? "" : reason.trim();
        }
    }

    static List<OrderRotation.Candidate> candidatesFor(VillageTrade trade, int index, Entry entry) {
        String base = "region-" + trade.name().toLowerCase(Locale.ROOT) + "-" + index + "-"
            + entry.item().replace("#", "grp_").toLowerCase(Locale.ROOT);
        var list = new ArrayList<OrderRotation.Candidate>(2);
        list.add(new OrderRotation.Candidate(base + "-buy",
            new Spec(entry.label() + " для села", Spec.Kind.SUPPLY, entry.item(), "", "",
                entry.quantity(), entry.payment(), entry.price(), 48, false, entry.reason()),
            entry.desiredStock()));
        // A single item cannot be made smaller, so such goods are only bought.
        if (entry.buyAndSell() && entry.quantity()>1) {
            list.add(new OrderRotation.Candidate(base + "-sell",
                new Spec("Обмін запасів · " + entry.label(), Spec.Kind.SUPPLY, entry.payment(), "", "",
                    entry.price(), entry.item(), VillageTrade.returned(entry.quantity()), 48, false, "Поповнюємо запаси сільської комори"),
                Math.max(entry.price() * 4, entry.desiredStock())));
        }
        return list;
    }

    List<OrderRotation.Candidate> forTrade(VillageTrade trade) {
        if (trade == null) return List.of();
        var configured = entries.get(trade);
        return (configured != null && !configured.isEmpty()) ? configured : trade.catalog();
    }

    List<OrderRotation.Candidate> allCandidates() {
        var all = new ArrayList<OrderRotation.Candidate>();
        for (VillageTrade trade : VillageTrade.values()) {
            all.addAll(forTrade(trade));
        }
        return List.copyOf(all);
    }

    int resourceCount(VillageTrade trade) {
        var configured = entries.get(trade);
        if (configured != null && !configured.isEmpty()) {
            return (int) configured.stream().filter(c -> c.id().endsWith("-buy")).count();
        }
        return 1;
    }

    int totalResourceCount() {
        int sum = 0;
        for (VillageTrade t : VillageTrade.values()) sum += resourceCount(t);
        return sum;
    }
}
