package com.ta3afi.common.web

import org.springframework.data.domain.Page

/**
 * Pagination convention for every list endpoint: `?page=0&size=20&sort=field,asc`
 * (zero-based, size capped at 100 by spring.data.web.pageable.max-page-size).
 * Sync endpoints also accept `updated_since=<ISO-8601 UTC>`.
 */
data class PageResponse<T>(
    val items: List<T>,
    val page: Int,
    val size: Int,
    val totalElements: Long,
    val totalPages: Int,
) {
    companion object {
        fun <E : Any, T> of(page: Page<E>, map: (E) -> T) =
            PageResponse(page.content.map(map), page.number, page.size, page.totalElements, page.totalPages)
    }
}
