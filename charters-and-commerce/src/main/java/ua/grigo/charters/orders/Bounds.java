package ua.grigo.charters.orders;

import java.util.List;

/** Bounds of configured numbers, kept free of Bukkit so they can be tested. */
final class Bounds {
    private Bounds() {}

    /** A missing value, a fraction or a text would otherwise be read as 0 without a word. */
    static int whole(Object value,String path,int least,int most) {
        if (!(value instanceof Integer n) || n<least || n>most)
            throw new IllegalArgumentException("Перевірте "+path+": ціле число від "+least+" до "+most+".");
        return n;
    }

    static List<Integer> wholeList(Object value,String path,int least,int most) {
        if (!(value instanceof List<?> list) || list.isEmpty())
            throw new IllegalArgumentException("Перевірте "+path+": потрібен непорожній список чисел.");
        return list.stream().map(entry->whole(entry,path,least,most)).toList();
    }
}
