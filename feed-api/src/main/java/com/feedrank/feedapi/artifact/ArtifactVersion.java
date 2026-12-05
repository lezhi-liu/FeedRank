package com.feedrank.feedapi.artifact;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * Row of the {@code artifact_versions} table. Written by offline importers; read-only here.
 * The {@code metadata} JSONB column is not mapped: the API does not need it.
 */
@Entity
@Table(name = "artifact_versions")
public class ArtifactVersion {

    public static final String KIND_POPULAR = "popular";

    @Id
    @Column(name = "version", columnDefinition = "text")
    private String version;

    @Column(name = "kind", nullable = false, columnDefinition = "text")
    private String kind;

    @Column(name = "path", nullable = false, columnDefinition = "text")
    private String path;

    @Column(name = "checksum", nullable = false, columnDefinition = "text")
    private String checksum;

    @Column(name = "data_cutoff", nullable = false)
    private Instant dataCutoff;

    @Column(name = "generator", nullable = false, columnDefinition = "text")
    private String generator;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "activated_at")
    private Instant activatedAt;

    protected ArtifactVersion() {
    }

    public String getVersion() { return version; }
    public String getKind() { return kind; }
    public String getPath() { return path; }
    public String getChecksum() { return checksum; }
    public Instant getDataCutoff() { return dataCutoff; }
    public String getGenerator() { return generator; }
    public boolean isActive() { return active; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getActivatedAt() { return activatedAt; }
}
