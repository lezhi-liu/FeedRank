package com.feedrank.feedapi.feed;

import com.feedrank.feedapi.feed.session.CommittedPage;
import com.feedrank.feedapi.feed.session.FeedCursor;
import com.feedrank.feedapi.feed.session.FeedSessionStore;
import com.feedrank.feedapi.feed.session.SessionExpiredException;
import com.feedrank.feedapi.feed.session.SessionLookup;
import com.feedrank.feedapi.feed.session.SessionStoreUnavailableException;
import com.feedrank.feedapi.video.Video;
import com.feedrank.feedapi.video.VideoResponse;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Session paging over the popular list (design doc §5.1, without recall/ranking yet).
 * Each page is generated once, committed to the session, and returned unchanged on retry.
 */
@Service
public class FeedService {

    private static final Logger log = LoggerFactory.getLogger(FeedService.class);

    private final PopularCandidates candidates;
    private final FeedSessionStore sessions;

    public FeedService(PopularCandidates candidates, FeedSessionStore sessions) {
        this.candidates = candidates;
        this.sessions = sessions;
    }

    /**
     * First page: starts a new session. If Redis is unavailable the page is still served from PostgreSQL
     * (design doc §6), but without a session: no cursor, {@code degraded = true}.
     */
    public FeedResponse firstPage(String requestId, long userId, int limit) {
        PopularCandidates.Page page = candidates.nextPage(Set.of(), limit);
        CommittedPage committed = CommittedPage.of(page.popularVersion(), ids(page.videos()), page.hasMore());
        try {
            String sessionId = sessions.create(userId, committed);
            String next = page.hasMore() ? new FeedCursor(sessionId, 2).encode() : null;
            return response(requestId, page.popularVersion(), page.videos(), next, null);
        } catch (SessionStoreUnavailableException e) {
            log.warn("Session store unavailable; serving page 1 without a session", e);
            return response(requestId, page.popularVersion(), page.videos(), null, FeedResponse.SESSION_STORE_UNAVAILABLE);
        }
    }

    /**
     * The page {@code cursor} names. A committed page is re-served; the next page is generated from
     * candidates not yet seen in the session and committed, and if a concurrent request committed it
     * first, that page wins. Existing sessions cannot be served without Redis: 410 (design doc §6).
     */
    public FeedResponse page(String requestId, long userId, FeedCursor cursor, int limit) {
        try {
            return switch (sessions.lookup(userId, cursor)) {
                case SessionLookup.Committed(CommittedPage committed) -> serveCommitted(requestId, cursor, committed);
                case SessionLookup.Next(Set<Long> seen) -> generateAndCommit(requestId, userId, cursor, seen, limit);
            };
        } catch (SessionStoreUnavailableException e) {
            log.warn("Session store unavailable; cursor request cannot be served", e);
            throw new SessionExpiredException("feed session store unavailable; request the feed without a cursor");
        }
    }

    private FeedResponse generateAndCommit(String requestId, long userId, FeedCursor cursor, Set<Long> seen, int limit) {
        PopularCandidates.Page page = candidates.nextPage(seen, limit);
        CommittedPage ours = CommittedPage.of(page.popularVersion(), ids(page.videos()), page.hasMore());
        CommittedPage winner = sessions.commit(userId, cursor, ours);
        if (winner.equals(ours)) {
            return response(requestId, page.popularVersion(), page.videos(), nextCursor(cursor, ours), null);
        }
        log.info("Page {} was committed by a concurrent request; returning that page", cursor.page());
        return serveCommitted(requestId, cursor, winner);
    }

    /** Re-serves a committed page: same ids in the same order, minus videos hidden since it was committed. */
    private FeedResponse serveCommitted(String requestId, FeedCursor cursor, CommittedPage committed) {
        List<Video> videos = candidates.displayableInOrder(committed.videoIds());
        return response(requestId, committed.popularVersion(), videos, nextCursor(cursor, committed), null);
    }

    private static String nextCursor(FeedCursor cursor, CommittedPage page) {
        return page.hasMore() ? cursor.next().encode() : null;
    }

    private static List<Long> ids(List<Video> videos) {
        return videos.stream().map(Video::getVideoId).toList();
    }

    private static FeedResponse response(String requestId, String popularVersion, List<Video> videos,
                                         String nextCursor, String degradedReason) {
        List<VideoResponse> items = videos.stream().map(VideoResponse::from).toList();
        return new FeedResponse(requestId, popularVersion, items, nextCursor, degradedReason != null, degradedReason);
    }
}
