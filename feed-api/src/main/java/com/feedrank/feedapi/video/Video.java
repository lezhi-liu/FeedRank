package com.feedrank.feedapi.video;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Row of the {@code videos} table. Written by the offline importer; read-only here. */
@Entity
@Table(name = "videos")
public class Video {

    @Id
    @Column(name = "video_id")
    private Long videoId;

    @Column(name = "author_id", nullable = false)
    private Long authorId;

    @Column(name = "video_type", nullable = false, columnDefinition = "text")
    private String videoType;

    @Column(name = "upload_date", nullable = false)
    private LocalDate uploadDate;

    @Column(name = "upload_type", nullable = false, columnDefinition = "text")
    private String uploadType;

    @Column(name = "visible_status", nullable = false)
    private Short visibleStatus;

    @Column(name = "duration_ms")
    private Integer durationMs;

    @Column(name = "server_width", nullable = false)
    private Integer serverWidth;

    @Column(name = "server_height", nullable = false)
    private Integer serverHeight;

    @Column(name = "music_id", nullable = false)
    private Long musicId;

    @Column(name = "music_type")
    private Short musicType;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "tags", nullable = false, columnDefinition = "integer[]")
    private Integer[] tags;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, columnDefinition = "text")
    private VideoStatus status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Video() {
    }

    public Long getVideoId() { return videoId; }
    public Long getAuthorId() { return authorId; }
    public String getVideoType() { return videoType; }
    public LocalDate getUploadDate() { return uploadDate; }
    public String getUploadType() { return uploadType; }
    public Short getVisibleStatus() { return visibleStatus; }
    public Integer getDurationMs() { return durationMs; }
    public Integer getServerWidth() { return serverWidth; }
    public Integer getServerHeight() { return serverHeight; }
    public Long getMusicId() { return musicId; }
    public Short getMusicType() { return musicType; }
    public Integer[] getTags() { return tags; }
    public VideoStatus getStatus() { return status; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
