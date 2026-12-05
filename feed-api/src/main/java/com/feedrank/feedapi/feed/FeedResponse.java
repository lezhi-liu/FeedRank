package com.feedrank.feedapi.feed;

import com.feedrank.feedapi.video.VideoResponse;
import java.util.List;

/**
 * Body of {@code GET /v1/feed}: {"request_id", "popular_version", "items", "next_cursor", "degraded",
 * "degraded_reason"}. Not personalized: the candidates are the active popular list, deduplicated per session.
 *
 * <p>{@code next_cursor} is null when no unseen candidates remain, or when the page was served without a
 * session ({@code degraded = true}, {@code degraded_reason = "SESSION_STORE_UNAVAILABLE"}).
 * Impression ids and model_version are added only when those features exist.
 */
public record FeedResponse(
        String requestId,
        String popularVersion,
        List<VideoResponse> items,
        String nextCursor,
        boolean degraded,
        String degradedReason) {

    public static final String SESSION_STORE_UNAVAILABLE = "SESSION_STORE_UNAVAILABLE";
}
