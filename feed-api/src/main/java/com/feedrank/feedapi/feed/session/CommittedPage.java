package com.feedrank.feedapi.feed.session;

import java.util.List;

/**
 * A page as committed to {@code sess:{sid}}: the video ids in serving order, the popular version they
 * came from, and whether more candidates remained. Only ids are stored; a retry re-reads the videos
 * from PostgreSQL, so metadata is current and videos hidden since then are dropped.
 */
public record CommittedPage(int format, String popularVersion, List<Long> videoIds, boolean hasMore) {

    public static final int FORMAT_V1 = 1;

    public static CommittedPage of(String popularVersion, List<Long> videoIds, boolean hasMore) {
        return new CommittedPage(FORMAT_V1, popularVersion, List.copyOf(videoIds), hasMore);
    }
}
