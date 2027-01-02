package ua.grigo.charters.orders;

import java.util.List;

enum VillageTrade {
    PLAINS("Морква", "CARROT", 8, "WHEAT", 4, "Фермер готує грядки до засіву"),
    DESERT("Кактуси", "CACTUS", 8, "COBBLESTONE", 8, "Ткачеві бракує зеленого барвника"),
    SAVANNA("Акацієві колоди", "ACACIA_LOG", 4, "OAK_LOG", 4, "Майстри лагодять дах комори"),
    SNOWY("Снігові блоки", "SNOW_BLOCK", 4, "COBBLESTONE", 8, "Рибалка охолоджує свіжий улов"),
    TAIGA("Ялинові колоди", "SPRUCE_LOG", 4, "COBBLESTONE", 12, "Теслям потрібна деревина для дощок");

    private final String label, item, payment, reason;
    private final int quantity, price;

    VillageTrade(String label, String item, int quantity, String payment, int price, String reason) {
        this.label=label;
        this.item=item;
        this.quantity=quantity;
        this.payment=payment;
        this.price=price;
        this.reason=reason;
    }

    private String id() { return "region-"+name().toLowerCase(java.util.Locale.ROOT); }

    String biomeLabel() {
        return switch (this) {
            case PLAINS -> "Рівнини";
            case DESERT -> "Пустеля";
            case SAVANNA -> "Савана";
            case SNOWY -> "Засніжені рівнини";
            case TAIGA -> "Тайга";
        };
    }

    /**
     * What the settlement gives when it sells the same goods back. It is less than it takes for the same price, or the
     * two cards would pass one load round and round and every turn would earn reputation.
     */
    static final int RETURN_PERCENT=75;
    static int returned(int quantity) { return Math.max(1,quantity*RETURN_PERCENT/100); }

    OrderRotation.Candidate purchase(int desiredStock) {
        return new OrderRotation.Candidate(id()+"-buy",
            new Spec(label+" для села",Spec.Kind.SUPPLY,item,"","",quantity,payment,price,48,false,reason),desiredStock);
    }

    List<OrderRotation.Candidate> catalog() {
        return List.of(
            purchase(quantity*4),
            new OrderRotation.Candidate(id()+"-sell",
                new Spec("Обмін місцевих запасів · "+label,Spec.Kind.SUPPLY,payment,"","",price,item,returned(quantity),48,
                    false,"Поповнюємо запаси сільської комори"),price*4));
    }
}
