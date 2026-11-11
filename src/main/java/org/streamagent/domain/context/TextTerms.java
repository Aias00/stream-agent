package org.streamagent.domain.context;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

public final class TextTerms {
    private static final Pattern WORDS = Pattern.compile("[\\p{L}\\p{N}_]+");

    private TextTerms() {}

    public static Map<String, Integer> frequencies(String text) {
        var result = new HashMap<String, Integer>();
        var matcher =
                WORDS.matcher(
                        Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String word = matcher.group();
            StringBuilder latin = new StringBuilder();
            int previous = -1;
            for (int cp : word.codePoints().toArray()) {
                if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                    if (!latin.isEmpty()) {
                        add(result, latin.toString());
                        latin.setLength(0);
                    }
                    add(result, new String(Character.toChars(cp)));
                    if (previous >= 0) add(result, new String(new int[] {previous, cp}, 0, 2));
                    previous = cp;
                } else {
                    previous = -1;
                    latin.appendCodePoint(cp);
                }
            }
            if (!latin.isEmpty()) add(result, latin.toString());
        }
        return result;
    }

    private static void add(Map<String, Integer> result, String term) {
        result.merge(term, 1, Integer::sum);
    }

    public static int characters(String text) {
        return text.codePointCount(0, text.length());
    }

    public static String truncate(String text, int limit) {
        return characters(text) <= limit
                ? text
                : text.substring(0, text.offsetByCodePoints(0, limit));
    }

    public static String hash(String text) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
