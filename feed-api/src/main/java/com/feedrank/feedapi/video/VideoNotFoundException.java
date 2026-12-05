package com.feedrank.feedapi.video;

public class VideoNotFoundException extends RuntimeException {

    public VideoNotFoundException(long videoId) {
        super("Video " + videoId + " not found");
    }
}
