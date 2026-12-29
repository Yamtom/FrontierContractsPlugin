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

    String village() {
        return switch (this) {
            case PLAINS -> "рівнинне село";
            case DESERT -> "пустельне село";
            case SAVANNA -> "саванове село";
            case SNOWY -> "засніжене село";
            case TAIGA -> "тайгове село";
        };
    }

    private String id() { return "region-"+name().toLowerCase(java.util.Locale.ROOT); }

    OrderRotation.Candidate purchase(int desiredStock) {
        return new OrderRotation.Candidate(id()+"-buy",
            new Spec(label+" для села",Spec.Kind.SUPPLY,item,"","",quantity,payment,price,48,false,reason),desiredStock);
    }

    List<OrderRotation.Candidate> catalog() {
        return List.of(
            purchase(quantity*4),
            new OrderRotation.Candidate(id()+"-sell",
                new Spec("Обмін місцевих запасів · "+label,Spec.Kind.SUPPLY,payment,"","",price,item,quantity,48,
                    false,"Поповнюємо запаси сільської комори"),price*4));
    }
}
