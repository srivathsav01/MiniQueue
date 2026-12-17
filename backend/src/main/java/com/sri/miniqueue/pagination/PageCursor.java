package com.sri.miniqueue.pagination;

import com.sri.miniqueue.exception.CustomException;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.UUID;

/**
 * Where a page of messages ends: the (published_at, id) of its last message. The next page
 * is everything strictly older than that, so messages published while someone is paging
 * never shift the pages or cause repeats, unlike LIMIT/OFFSET.
 *
 * Sent to clients as an opaque string (base64url), so they pass it back without depending
 * on what is inside, and the format can change later.
 */
public record PageCursor(LocalDateTime publishedAt, UUID id) {

    /** Sorts after every real message: the "cursor" of the first page. */
    public static final PageCursor FIRST_PAGE =
            new PageCursor(LocalDateTime.of(9999, 12, 31, 23, 59, 59), new UUID(-1L, -1L));

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;

    public String encode() {
        String raw = publishedAt + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** Null or blank: the first page. Anything that isn't a cursor we issued: 400. */
    public static PageCursor decode(String cursor) throws CustomException {
        if (cursor == null || cursor.isBlank()) {
            return FIRST_PAGE;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int bar = raw.indexOf('|');
            return new PageCursor(LocalDateTime.parse(raw.substring(0, bar)), UUID.fromString(raw.substring(bar + 1)));
        } catch (IllegalArgumentException | DateTimeParseException | IndexOutOfBoundsException e) {
            throw new CustomException("Invalid cursor; pass back the next_cursor of the previous page unchanged");
        }
    }

    public static int checkLimit(int limit) throws CustomException {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new CustomException("limit must be between 1 and " + MAX_LIMIT);
        }
        return limit;
    }
}