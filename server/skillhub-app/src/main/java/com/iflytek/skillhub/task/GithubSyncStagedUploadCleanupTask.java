package com.iflytek.skillhub.task;

import com.iflytek.skillhub.githubsync.GithubSyncUploadRepository;
import com.iflytek.skillhub.githubsync.GithubSyncIngestionRepository;
import com.iflytek.skillhub.storage.ObjectStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;

@Component
public class GithubSyncStagedUploadCleanupTask {
    private static final Logger log = LoggerFactory.getLogger(GithubSyncStagedUploadCleanupTask.class);
    /** The repositories' claim ceiling; a full batch means more objects are waiting. */
    static final int BATCH_SIZE = 100;
    /** A full sync stages skills faster than one batch per run removes, so a run keeps claiming up to this bound. */
    static final int MAX_BATCHES_PER_RUN = 10;

    private final GithubSyncUploadRepository uploads;
    private final GithubSyncIngestionRepository ingestions;
    private final ObjectStorageService storage;
    private final Duration signedUrlGrace;

    public GithubSyncStagedUploadCleanupTask(GithubSyncUploadRepository uploads,
            GithubSyncIngestionRepository ingestions, ObjectStorageService storage,
            @Value("${skillhub.github-sync.signed-upload-cleanup-grace:PT1H}") Duration signedUrlGrace) {
        if (signedUrlGrace.isNegative() || signedUrlGrace.compareTo(Duration.ofHours(24)) > 0) {
            throw new IllegalArgumentException("GitHub sync signed upload cleanup grace is invalid");
        }
        this.uploads = uploads;
        this.ingestions = ingestions;
        this.storage = storage;
        this.signedUrlGrace = signedUrlGrace;
    }

    @Scheduled(fixedDelayString = "${skillhub.github-sync.upload-cleanup-interval-ms:300000}")
    public void cleanup() {
        drain(this::cleanStagedUploads);
        drain(this::cleanTerminalIngestions);
    }

    private void drain(BooleanSupplier batch) {
        for (int claimed = 0; claimed < MAX_BATCHES_PER_RUN && batch.getAsBoolean(); claimed++) {
            // Each batch removes its own objects; only a full one leaves work for the next claim.
        }
    }

    /** @return whether the batch was full, i.e. more objects are waiting. */
    private boolean cleanStagedUploads() {
        List<GithubSyncUploadRepository.CleanupUpload> batch =
                uploads.claimCleanup(Instant.now(), signedUrlGrace, BATCH_SIZE);
        for (GithubSyncUploadRepository.CleanupUpload upload : batch) {
            try {
                storage.deleteObject(upload.objectKey());
                uploads.markCleaned(upload.uploadId(), Instant.now());
            } catch (RuntimeException exception) {
                log.warn("Could not clean up GitHub sync staged upload {}: {}",
                        upload.uploadId(), exception.getClass().getSimpleName());
            }
        }
        return batch.size() == BATCH_SIZE;
    }

    /** @return whether the batch was full, i.e. more objects are waiting. */
    private boolean cleanTerminalIngestions() {
        List<GithubSyncIngestionRepository.CleanupIngestion> batch =
                ingestions.claimCleanup(Instant.now(), signedUrlGrace, BATCH_SIZE);
        for (GithubSyncIngestionRepository.CleanupIngestion ingestion : batch) {
            try {
                storage.deleteObject(ingestion.objectKey());
                ingestions.markCleaned(ingestion.id(), Instant.now());
            } catch (RuntimeException exception) {
                log.warn("Could not clean up terminal GitHub sync ingestion {}: {}",
                        ingestion.id(), exception.getClass().getSimpleName());
            }
        }
        return batch.size() == BATCH_SIZE;
    }
}
