package com.iflytek.skillhub.task;

import com.iflytek.skillhub.githubsync.GithubSyncIngestionRepository;
import com.iflytek.skillhub.githubsync.GithubSyncUploadRepository;
import com.iflytek.skillhub.storage.ObjectStorageService;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GithubSyncStagedUploadCleanupTaskTest {
    private final GithubSyncUploadRepository uploads = mock(GithubSyncUploadRepository.class);
    private final GithubSyncIngestionRepository ingestions = mock(GithubSyncIngestionRepository.class);
    private final ObjectStorageService storage = mock(ObjectStorageService.class);
    private final GithubSyncStagedUploadCleanupTask task = new GithubSyncStagedUploadCleanupTask(
            uploads, ingestions, storage, Duration.ofHours(1));

    @Test
    void keepsClaimingWhileTheBacklogFillsWholeBatches() {
        List<GithubSyncUploadRepository.CleanupUpload> full = uploads(100);
        when(uploads.claimCleanup(any(), any(), anyInt())).thenReturn(full, full, uploads(40));
        when(ingestions.claimCleanup(any(), any(), anyInt())).thenReturn(List.of());

        task.cleanup();

        verify(uploads, times(3)).claimCleanup(any(), any(), eq(100));
        verify(storage, times(240)).deleteObject("github-sync/staging/upload.zip");
        verify(uploads, times(240)).markCleaned(any(), any());
    }

    @Test
    void boundsWhatOneRunRemoves() {
        when(uploads.claimCleanup(any(), any(), anyInt())).thenReturn(uploads(100));
        when(ingestions.claimCleanup(any(), any(), anyInt())).thenReturn(ingestions(100));

        task.cleanup();

        verify(uploads, times(GithubSyncStagedUploadCleanupTask.MAX_BATCHES_PER_RUN)).claimCleanup(any(), any(), anyInt());
        verify(ingestions, times(GithubSyncStagedUploadCleanupTask.MAX_BATCHES_PER_RUN)).claimCleanup(any(), any(), anyInt());
        verify(storage, times(200 * GithubSyncStagedUploadCleanupTask.MAX_BATCHES_PER_RUN)).deleteObject(any());
        verify(ingestions, times(100 * GithubSyncStagedUploadCleanupTask.MAX_BATCHES_PER_RUN)).markCleaned(any(), any());
    }

    @Test
    void leavesAFailedDeleteForALaterRunAndStillCleansTheRestOfTheBatch() {
        GithubSyncUploadRepository.CleanupUpload broken =
                new GithubSyncUploadRepository.CleanupUpload(UUID.randomUUID(), "github-sync/staging/broken.zip");
        GithubSyncUploadRepository.CleanupUpload fine =
                new GithubSyncUploadRepository.CleanupUpload(UUID.randomUUID(), "github-sync/staging/fine.zip");
        when(uploads.claimCleanup(any(), any(), anyInt())).thenReturn(List.of(broken, fine));
        when(ingestions.claimCleanup(any(), any(), anyInt())).thenReturn(List.of());
        doThrow(new IllegalStateException("storage unavailable")).when(storage).deleteObject("github-sync/staging/broken.zip");

        task.cleanup();

        verify(uploads, never()).markCleaned(eq(broken.uploadId()), any());
        verify(uploads).markCleaned(eq(fine.uploadId()), any());
    }

    private static List<GithubSyncUploadRepository.CleanupUpload> uploads(int count) {
        return IntStream.range(0, count)
                .mapToObj(index -> new GithubSyncUploadRepository.CleanupUpload(UUID.randomUUID(), "github-sync/staging/upload.zip"))
                .toList();
    }

    private static List<GithubSyncIngestionRepository.CleanupIngestion> ingestions(int count) {
        return IntStream.range(0, count)
                .mapToObj(index -> new GithubSyncIngestionRepository.CleanupIngestion(UUID.randomUUID(), "github-sync/staging/ingestion.zip"))
                .toList();
    }
}
