-- Registry delivery chain (known deviation, see design.md 数据模型): packages delivered by
-- REGISTRY_SYNC tasks are keyed by registry_sync_task ids, so the delivery-chain task_id
-- foreign keys to github_sync_task are relaxed. Task existence and lease ownership are
-- validated by the lease services (GithubSyncLeaseService / RegistrySyncLeaseService)
-- before any write; the columns stay UUID and every other constraint is unchanged,
-- including uq_github_package_admission_attempt and uq_github_sync_ingestion_path.
-- github_sync_staged_upload carries no task_id foreign key (it references the admission),
-- and github_sync_task's kind CHECK stays untouched: registry tasks never appear there.

ALTER TABLE github_sync_package_admission
    DROP CONSTRAINT github_sync_package_admission_task_id_fkey;

ALTER TABLE github_sync_package_ingestion
    DROP CONSTRAINT github_sync_package_ingestion_task_id_fkey;

ALTER TABLE github_sync_path_result
    DROP CONSTRAINT github_sync_path_result_task_id_fkey;
