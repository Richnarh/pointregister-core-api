package com.pointregister.records;

import java.util.List;

/**
 * A page of a list. {@code nextCursor} is set only by "changed since" lists ({@code ?updatedSince=}, paged by cursor):
 * the {@code cursor} to send for the next page, null on the last page and on every page-numbered list.
 */
public record PagedResult<T>(List<T> pageResult, int page, int pageSize, long count, int totalPages, String nextCursor) {

    /** A page-numbered page (no cursor). */
    public PagedResult(List<T> pageResult, int page, int pageSize, long count, int totalPages) {
        this(pageResult, page, pageSize, count, totalPages, null);
    }
}
