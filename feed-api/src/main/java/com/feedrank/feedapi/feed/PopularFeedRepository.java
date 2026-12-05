package com.feedrank.feedapi.feed;

import com.feedrank.feedapi.video.Video;
import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

/** Reads popular-list entries joined to the catalog. */
public interface PopularFeedRepository extends Repository<Video, Long> {

    /**
     * Displayable videos of one popular-list version in rank order, minus {@code excluded} (the session's
     * seen set). Hidden and excluded videos are filtered before the limit is applied. One statement for
     * the whole page, so there is no per-item lookup. {@code NOT IN (SELECT unnest(..))} lets PostgreSQL
     * use a hashed subplan, so a large seen set costs one hash probe per candidate row.
     */
    @Query(value = """
            SELECT v.* FROM popular_videos p
            JOIN videos v ON v.video_id = p.video_id
            WHERE p.version = :version AND v.status = 'ACTIVE'
              AND p.video_id NOT IN (SELECT unnest(CAST(:excluded AS bigint[])))
            ORDER BY p.rank
            LIMIT :limit""", nativeQuery = true)
    List<Video> findDisplayableByVersion(@Param("version") String version, @Param("excluded") Long[] excluded,
                                         @Param("limit") int limit);

    /** Displayable videos among {@code ids}, in any order; used to re-serve a committed page. */
    @Query(value = "SELECT v.* FROM videos v WHERE v.video_id = ANY(CAST(:ids AS bigint[])) AND v.status = 'ACTIVE'",
            nativeQuery = true)
    List<Video> findDisplayableByIds(@Param("ids") Long[] ids);
}
