package com.iflytek.skillhub.dto;

import java.time.Instant;

public record SkillVersionResponse(
        Long id,
        String version,
        String status,
        String changelog,
        int fileCount,
        long totalSize,
        Instant publishedAt,
        boolean downloadAvailable,
        ComplianceSnapshotResponse complianceSnapshot,
        Long promotedFromSkillId,
        Long promotedFromVersionId,
        String promotedFromScopeKind,
        Long promotedByRequestId
) {
    public SkillVersionResponse(
            Long id,
            String version,
            String status,
            String changelog,
            int fileCount,
            long totalSize,
            Instant publishedAt,
            boolean downloadAvailable,
            ComplianceSnapshotResponse complianceSnapshot) {
        this(id, version, status, changelog, fileCount, totalSize, publishedAt, downloadAvailable, complianceSnapshot,
                null, null, null, null);
    }
}
