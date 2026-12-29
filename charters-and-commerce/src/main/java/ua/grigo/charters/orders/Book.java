package ua.grigo.charters.orders;

/**
 * An enchanted book with one enchantment. Accounts keep it under {@link #key()} next to plain material names.
 * A copy made by a scriptorium works like any other book but cannot serve as a sample.
 */
record Book(String enchantment,int level,boolean copy) {
    private static final String PREFIX="ENCHANTED_BOOK|";
    Book(String enchantment,int level) { this(enchantment,level,false); }
    Book {
        if (enchantment.isEmpty() || enchantment.indexOf('|')>=0 || level<1) throw new IllegalArgumentException("Некоректна книга.");
    }
    String key() { return PREFIX+enchantment+"|"+level+(copy?"|copy":""); }
    Book asCopy() { return new Book(enchantment,level,true); }
    static boolean is(String key) { return key.startsWith(PREFIX); }
    static Book parse(String key) {
        String[] parts=key.substring(PREFIX.length()).split("\\|");
        return new Book(parts[0],Integer.parseInt(parts[1]),parts.length>2);
    }
}
