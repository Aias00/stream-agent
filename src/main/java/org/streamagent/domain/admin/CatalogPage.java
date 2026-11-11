package org.streamagent.domain.admin;

import org.streamagent.domain.access.ApiProblem;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;

/** Bounded keyset pages; cursors are scoped to their collection and filter. */
public record CatalogPage<T>(List<T> items, String nextCursor) {
    public CatalogPage {
        items = List.copyOf(items);
    }

    public static void requireLimit(int limit) {
        if (limit < 1 || limit > 100) throw new ApiProblem(400, "INVALID_PAGE_LIMIT");
    }

    public static String cursor(String scope, String... keys) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(
                        (scope + "|" + String.join("|", keys)).getBytes(StandardCharsets.US_ASCII));
    }

    public static String[] position(String cursor, String scope, int keys) {
        if (cursor == null) return null;
        try {
            if (!cursor.matches("[A-Za-z0-9_-]{1,512}")) throw new IllegalArgumentException();
            String[] parts =
                    new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII)
                            .split("\\|", -1);
            if (parts.length != keys + 1 || !parts[0].equals(scope))
                throw new IllegalArgumentException();
            for (int i = 1; i < parts.length; i++)
                if (!parts[i].matches("[A-Za-z0-9_.-]{1,100}"))
                    throw new IllegalArgumentException();
            return Arrays.copyOfRange(parts, 1, parts.length);
        } catch (IllegalArgumentException invalid) {
            throw new ApiProblem(400, "INVALID_PAGE_CURSOR");
        }
    }

    public static <T> CatalogPage<T> of(List<T> rows, int limit, Function<T, String> cursor) {
        var page = rows.subList(0, Math.min(limit, rows.size()));
        return new CatalogPage<>(page, rows.size() > limit ? cursor.apply(page.getLast()) : null);
    }
}
