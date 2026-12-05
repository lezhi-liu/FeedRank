package com.feedrank.feedapi.video;

import java.time.LocalDate;
import java.util.List;

/**
 * Public view of a video. Internal columns (status, visible_status, timestamps) are not exposed.
 * Serialized as snake_case (spring.jackson.property-naming-strategy).
 */
public record VideoResponse(
        long videoId,
        long authorId,
        Integer durationMs,
        List<Integer> tags,
        String videoType,
        String uploadType,
        LocalDate uploadDate,
        int width,
        int height,
        long musicId,
        Short musicType) {

    public static VideoResponse from(Video v) {
        return new VideoResponse(
                v.getVideoId(),
                v.getAuthorId(),
                v.getDurationMs(),
                List.of(v.getTags()),
                v.getVideoType(),
                v.getUploadType(),
                v.getUploadDate(),
                v.getServerWidth(),
                v.getServerHeight(),
                v.getMusicId(),
                v.getMusicType());
    }
}
