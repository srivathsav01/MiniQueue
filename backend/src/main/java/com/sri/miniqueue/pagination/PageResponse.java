package com.sri.miniqueue.pagination;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.sri.miniqueue.entity.Message;

import java.util.List;
import java.util.function.Function;

/**
 * One page of a listing. next_cursor is null on the last page; otherwise pass it back as
 * ?cursor= to get the next one.
 */
public record PageResponse<T>(List<T> items, @JsonProperty("next_cursor") String nextCursor) {

    /**
     * Builds a page from a query that fetched one row more than the limit: the extra row only
     * tells us that another page exists, and is not returned.
     */
    public static <T> PageResponse<T> of(List<Message> rowsPlusOne, int limit, Function<Message, T> mapper) {
        boolean more = rowsPlusOne.size() > limit;
        List<Message> page = more ? rowsPlusOne.subList(0, limit) : rowsPlusOne;
        String next = null;
        if (more) {
            Message last = page.get(page.size() - 1);
            next = new PageCursor(last.getPublishedAt(), last.getId()).encode();
        }
        return new PageResponse<>(page.stream().map(mapper).toList(), next);
    }
}