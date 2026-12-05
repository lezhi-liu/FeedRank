package com.feedrank.feedapi.video;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class VideoService {

    private final VideoRepository videoRepository;

    public VideoService(VideoRepository videoRepository) {
        this.videoRepository = videoRepository;
    }

    /** Returns a displayable video. Hidden videos are reported as not found, so their existence is not leaked. */
    @Transactional(readOnly = true)
    public VideoResponse getDisplayableVideo(long videoId) {
        return videoRepository.findByVideoIdAndStatus(videoId, VideoStatus.ACTIVE)
                .map(VideoResponse::from)
                .orElseThrow(() -> new VideoNotFoundException(videoId));
    }
}
