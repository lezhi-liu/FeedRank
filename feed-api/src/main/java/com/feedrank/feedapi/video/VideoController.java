package com.feedrank.feedapi.video;

import jakarta.validation.constraints.Pattern;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/videos")
public class VideoController {

    /**
     * Decimal digits only. Binding straight to {@code long} would go through {@code Long.decode},
     * which accepts "0x10" (hex), "010" (octal 8) and "-1". 18 digits always fits in a long.
     */
    static final String VIDEO_ID_PATTERN = "\\d{1,18}";

    private final VideoService videoService;

    public VideoController(VideoService videoService) {
        this.videoService = videoService;
    }

    @GetMapping("/{id}")
    public VideoResponse getVideo(
            @PathVariable("id")
            @Pattern(regexp = VIDEO_ID_PATTERN, message = "video id must be a non-negative decimal integer (max 18 digits)")
            String id) {
        return videoService.getDisplayableVideo(Long.parseLong(id));
    }
}
