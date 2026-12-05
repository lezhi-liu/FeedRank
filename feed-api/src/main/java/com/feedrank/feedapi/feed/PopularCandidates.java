package com.feedrank.feedapi.feed;

import com.feedrank.feedapi.artifact.ArtifactVersion;
import com.feedrank.feedapi.artifact.ArtifactVersionRepository;
import com.feedrank.feedapi.video.Video;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * PostgreSQL side of the feed: the popular recall channel and re-reading committed pages. Kept apart
 * from {@link FeedService} so database transactions never span a Redis call.
 */
@Component
public class PopularCandidates {

    /** Up to {@code limit} new videos, and whether at least one more unseen candidate remains. */
    public record Page(String popularVersion, List<Video> videos, boolean hasMore) {
    }

    private final ArtifactVersionRepository artifactVersionRepository;
    private final PopularFeedRepository popularFeedRepository;

    public PopularCandidates(ArtifactVersionRepository artifactVersionRepository, PopularFeedRepository popularFeedRepository) {
        this.artifactVersionRepository = artifactVersionRepository;
        this.popularFeedRepository = popularFeedRepository;
    }

    /**
     * The next {@code limit} displayable videos of the active popular list that are not in {@code seen}.
     * Fetches one extra row to learn whether more remain. REPEATABLE READ keeps the active-version lookup
     * and the entry read on one snapshot, even if an import switches the active version in between.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page nextPage(Collection<Long> seen, int limit) {
        ArtifactVersion version = artifactVersionRepository.findByKindAndActiveTrue(ArtifactVersion.KIND_POPULAR)
                .orElseThrow(PopularListNotLoadedException::new);
        List<Video> rows = popularFeedRepository.findDisplayableByVersion(
                version.getVersion(), seen.toArray(Long[]::new), limit + 1);
        boolean hasMore = rows.size() > limit;
        return new Page(version.getVersion(), hasMore ? rows.subList(0, limit) : rows, hasMore);
    }

    /** The videos of a committed page in its stored order; videos no longer displayable are left out. */
    @Transactional(readOnly = true)
    public List<Video> displayableInOrder(List<Long> videoIds) {
        if (videoIds.isEmpty()) {
            return List.of();
        }
        Map<Long, Video> byId = popularFeedRepository.findDisplayableByIds(videoIds.toArray(Long[]::new)).stream()
                .collect(Collectors.toMap(Video::getVideoId, Function.identity()));
        return videoIds.stream().map(byId::get).filter(Objects::nonNull).toList();
    }
}
