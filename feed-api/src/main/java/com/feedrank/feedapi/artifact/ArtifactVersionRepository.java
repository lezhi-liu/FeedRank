package com.feedrank.feedapi.artifact;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ArtifactVersionRepository extends JpaRepository<ArtifactVersion, String> {

    /** At most one row per kind is active (partial unique index in V2). */
    Optional<ArtifactVersion> findByKindAndActiveTrue(String kind);
}
