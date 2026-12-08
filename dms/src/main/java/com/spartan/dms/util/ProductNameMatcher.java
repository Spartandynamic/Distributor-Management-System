package com.spartan.dms.util;

import java.util.Arrays;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Staff portal product per-um DMS product per-um oru maadhiri ezhudhala
 * (eg: "SALT PISTA(100GM)" vs "Salted Pista(100 grams)-001-MRP:-540").
 * Indha class rendaiyum oru common key-ah maathum: words (spelling sari panni,
 * "brisk"/MRP suffix eduthu) + weight in grams. Key same-na adhe product.
 */
public final class ProductNameMatcher {

    private ProductNameMatcher() {
    }

    private static final Pattern MRP_SUFFIX = Pattern.compile("-\\s*\\d{2,3}\\s*-\\s*mrp.*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern WEIGHT = Pattern.compile("(\\d+)\\s*(g|gm|gms|gram|grams)\\b", Pattern.CASE_INSENSITIVE);

    // Spelling / naming differences seen between the staff portal list and DMS products
    private static final Map<String, String> WORD_FIX = Map.ofEntries(
            Map.entry("alamond", "almond"),
            Map.entry("paper", "pepper"),
            Map.entry("salted", "salt"),
            Map.entry("mexician", "mexican"),
            Map.entry("protien", "protein"),
            Map.entry("driey", "dried"),
            Map.entry("dry", "dried"),
            Map.entry("kasmir", "kashmir"),
            Map.entry("pumkin", "pumpkin"),
            Map.entry("yellow", "green"),
            Map.entry("raisin", "raisins"),
            Map.entry("museli", "muesli"),
            Map.entry("muesil", "muesli"),
            Map.entry("anjer", "anjeer"),
            Map.entry("afgan", "afghan"),
            Map.entry("blackberry", "black berry"),
            Map.entry("panchamevaa", "panchmeva"),
            Map.entry("panchameva", "panchmeva")
    );

    /** Returns a comparable key like "almond california#100", or null if nothing usable. */
    public static String key(String name) {
        if (name == null) return null;
        String s = MRP_SUFFIX.matcher(name.trim()).replaceAll("");
        s = s.toLowerCase().replace("&", " and ");

        String weight = "";
        Matcher m = WEIGHT.matcher(s);
        if (m.find()) {
            weight = String.valueOf(Integer.parseInt(m.group(1)));
            s = WEIGHT.matcher(s).replaceAll(" ");
        }

        s = s.replaceAll("[^a-z ]", " ");
        String fixed = Arrays.stream(s.trim().split("\\s+"))
                .filter(w -> !w.isBlank())
                .map(w -> WORD_FIX.getOrDefault(w, w))
                .collect(Collectors.joining(" "));

        TreeSet<String> words = new TreeSet<>(Arrays.asList(fixed.split("\\s+")));
        words.remove("brisk");
        words.remove("");
        // "Full Cashew Nut" (DMS) == "Full Cashew" (portal)
        if (words.contains("cashew")) words.remove("nut");
        if (words.isEmpty()) return null;
        return String.join(" ", words) + "#" + weight;
    }

    public static boolean same(String a, String b) {
        String ka = key(a);
        return ka != null && ka.equals(key(b));
    }
}
