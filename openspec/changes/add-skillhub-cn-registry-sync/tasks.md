# 注册表上游同步（skillhub.cn）实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 把 skillhub.cn 作为注册表型上游来源：Java 调度全量目录扫描批次，Go 执行元数据入库 + 差异驱动的包采集，复用现有包准入/上传/摄入/审核/发布链路。

**Architecture:** Java（`skillhub-github-sync` 模块）新增 `REGISTRY_SYNC` 任务类型、独立 `registry_*` 表与调度器，发布路径加注册表分支；Go 同容器新增注册表工作池与 `internal/registry` 包。差异判定放在 Java 的"技能检查"端点（准入前），包交付完全复用 `deliverPackage` 管线（哨兵坐标：`repository_id`=registry_source 行 id、`commit_sha`=内容 SHA-256 前 40 hex、`skill_path`=上游 slug）。

**Tech Stack:** Java 21 / Spring / Flyway / Jdbc（现有栈，无新依赖）；Go 1.27.3 stdlib；web 端 TanStack Query + openapi-typescript 生成类型。

**Spec:** `openspec/changes/add-skillhub-cn-registry-sync/design.md`（含 proposal.md 与 specs/registry-upstream-sync/spec.md；本计划从 design 出发，冲突以 design 为准）

## Global Constraints

- 迁移从 **V147** 起步（当前最高 V146）；只新增，不改已应用迁移。
- 协议向后兼容：所有新增请求/响应字段 optional（Jackson NON_NULL 语义）；`GithubSyncTaskKind` 只追加 `REGISTRY_SYNC`。
- `registry_source` 初始 `PAUSED`；迁移不启用任何采集。
- `/internal/github-sync/v1` 只接受采集服务身份（现有 `SKILLHUB_GITHUB_SYNC_SERVICE_TOKENS` 机制，不改）。
- REGISTRY_SYNC 纳入平台暂停：领取要求含 `platform-pause/v1`，复用 `github_platform_collection_control`（为 `skillhub-cn` namespace 插控制行）。
- 哨兵坐标固定：`repository_id` = `registry_source.id`（BIGINT 正数满足 CHECK），`commit_sha` = 包内容 SHA-256 hex 前 40 位（与 `SkillPublishService` 合成版本的 `substring(0,40)` 一致），`skill_path` = 上游 slug。
- Go 对上游的两类主机名单：API 请求限 `SKILLHUB_GITHUB_SYNC_REGISTRY_ALLOWED_HOSTS`，下载 302 目标限 `SKILLHUB_GITHUB_SYNC_REGISTRY_DOWNLOAD_ALLOWED_HOSTS`；任务负载 URL 不直接信任。
- 审计：摄入行记录 `registry_slug/registry_namespace/registry_version` + Java 按来源配置推导的下载端点 URL。
- 不新增 Maven/Go 依赖；Go 不直连数据库；用户可见文案进 i18n（en/zh/ko/ru 四份）；generated types 只重新生成不手改。
- 验证口径：`make test-backend-app`（含 -am）；Go 用 `go test ./...`（不访问公网，全部 stub）。

## Review Focus

1. **扫描中上游页面变动**（顺序churn、total 漂移）：页区间批次必须可重扫、整轮扫描结束无缺页 —— Task 8 的 `TestFetchPageToleratesReordering` + Task 5 调度器以 `total` 快照切页。
2. **下载 302 跳到非白名单主机**：必须拒绝而不是跟随 —— Task 8 的 `TestDownloadRejectsForeignRedirect`。
3. **上游 `version` 缺失/非法**：哨兵坐标与发布不得因此失败，`sourceVersion` 可空 —— Task 4 的 `TestAdmitSkillWithoutVersion`。
4. **同批重扫/任务重放导致重复摄入**：幂等唯一键 `(task_id, commit_sha, skill_path)` 必须吸收 —— Task 10 互操作用例断言重复回报落 `NO_CHANGE`。
5. **超限包**（>100 MiB / >100 文件）：落 `NOT_DOWNLOADABLE` 延后，批次继续 —— Task 8 的 `TestDownloadEnforcesSizeBudget` + Task 10 断言。

---

### Task 1: 迁移 V147 — namespace、来源、目录、任务表

**Files:**
- Create: `server/skillhub-app/src/main/resources/db/migration/V147__registry_upstream_source.sql`
- Modify: `server/skillhub-github-sync/src/main/java/com/iflytek/skillhub/githubsync/GithubSyncTaskKind.java`（追加 `REGISTRY_SYNC`）
- Test: `server/skillhub-app/src/test/java/com/iflytek/skillhub/db/RegistryUpstreamSourceMigrationTest.java`

**Interfaces:**
- Produces: 表 `registry_source(id BIGINT IDENTITY, base_url VARCHAR(512) NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'PAUSED', scan_interval_minutes INT NOT NULL DEFAULT 1440, batch_pages INT NOT NULL DEFAULT 50, created_at/updated_at)`；`registry_skill(id BIGINT IDENTITY, source_id BIGINT NOT NULL, upstream_namespace VARCHAR(256) NOT NULL, slug VARCHAR(256) NOT NULL, name VARCHAR(512), description TEXT, description_zh TEXT, version VARCHAR(64), category VARCHAR(64), tags_json JSONB, raw_json JSONB NOT NULL, stable_digest CHAR(64) NOT NULL, first_seen_at/last_seen_at TIMESTAMPTZ NOT NULL, UNIQUE(source_id, upstream_namespace, slug))`；`registry_sync_task(id UUID PK, source_id, page_from INT, page_to INT, page_size INT NOT NULL DEFAULT 100, cursor_page INT, status VARCHAR(24), worker_id VARCHAR(128), lease_generation BIGINT, lease_token_hash VARCHAR(128), lease_expires_at TIMESTAMPTZ, failure_reason VARCHAR(48), retry_at TIMESTAMPTZ, platform_pause_version BIGINT, platform_pause_generation BIGINT, platform_pause_token_hash VARCHAR(128), platform_stop_ack_at TIMESTAMPTZ, created_at/updated_at)`；`github_sync_package_ingestion` 追加可空列 `registry_namespace VARCHAR(256), registry_slug VARCHAR(256), registry_version VARCHAR(64), upstream_download_url TEXT`；namespace 行 slug=`skillhub-cn`（type CATALOG，仿 V76）、系统发布账号、`github_platform_collection_control` 控制行。

- [ ] **Step 1: 写失败测试**（仿 `GithubCatalogNamespaceMigrationTest` 的迁移断言方式）：断言 namespace `skillhub-cn` 存在、三张表存在、`registry_source` 无行或全为 `PAUSED`、ingestion 表新列可空、`GithubSyncTaskKind.valueOf("REGISTRY_SYNC")` 不抛异常。
- [ ] **Step 2:** `cd server && ./mvnw -q -pl skillhub-app -am '-Dtest=RegistryUpstreamSourceMigrationTest' -Dsurefire.failIfNoSpecifiedTests=false test` → 期望 FAIL（迁移不存在）。
- [ ] **Step 3: 写迁移 + 枚举值**（DDL 按上面 Interfaces；namespace/账号/控制行仿 V76/V119 的 INSERT 形状）。
- [ ] **Step 4:** 同 Step 2 命令 → 期望 PASS。
- [ ] **Step 5: Commit** `feat(db): add registry upstream source tables and skillhub-cn namespace`

### Task 2: Java registry 领域对象与仓储

**Files:**
- Create: `server/skillhub-github-sync/src/main/java/com/iflytek/skillhub/githubsync/RegistrySource.java`、`RegistrySkill.java`、`RegistrySyncTask.java`（record，含租约字段）、`RegistrySourceRepository.java`、`RegistrySkillRepository.java`、`RegistrySyncTaskRepository.java`
- Create: `server/skillhub-infra/src/main/java/com/iflytek/skillhub/infra/jpa/JdbcRegistrySourceRepository.java`、`JdbcRegistrySkillRepository.java`、`JdbcRegistrySyncTaskRepository.java`
- Test: `server/skillhub-infra/src/test/java/com/iflytek/skillhub/infra/jpa/JdbcRegistrySyncTaskRepositoryTest.java`

**Interfaces:**
- Consumes: Task 1 的表。
- Produces（后续任务按这些签名调用）:
  - `JdbcRegistrySyncTaskRepository.claim(GithubSyncTaskKind kind /*==REGISTRY_SYNC*/, String workerId, String tokenHash, Instant now, Instant expiresAt, String[] capabilities) -> Optional<RegistrySyncTask>`（claim SQL 仿 `JdbcGithubSyncTaskRepository.CLAIM_SQL` L43-66：`kind=?` 查 `registry_sync_task`，required_capabilities = `registry-sync/v1` + platform join 的 `platform-pause/v1`，`<@ ?::text[]` 过滤）
  - `renew(UUID, long, Instant, Instant) -> Optional<Instant>`；`updateCursor(UUID, long, int)`；`complete(UUID, long, int /*lastPage*/, boolean complete)`；`fail(UUID, long, String reason, Instant retryAt)`；`countInProgress(UUID sourceId)`
  - `JdbcRegistrySkillRepository.upsert(RegistrySkillRecord) -> boolean changed`（按 `stable_digest` 判异，返回是否与基线不同）；`touch(UUID id, Instant now)`；`findByIdentity(UUID sourceId, String upstreamNamespace, String slug)`
  - `JdbcRegistrySourceRepository.findEnabled() -> List<RegistrySource>`；`updateStatus(UUID, String)`

- [ ] **Step 1: 写失败测试**：先看 `skillhub-infra/src/test/java/com/iflytek/skillhub/infra/jpa/` 里兄弟 Jdbc 仓储测试的挂载方式（容器/schema 初始化），照同一方式写：无能力实例 claim 领不到 REGISTRY_SYNC 任务；带 `["registry-sync/v1","platform-pause/v1"]` 能领；平台暂停行 paused=TRUE 后领不到；`upsert` 首次返回 changed=true、同 digest 返回 false、digest 变化返回 true。
- [ ] **Step 2:** 运行 → FAIL。
- [ ] **Step 3: 实现**三个 Jdbc 仓储 + 三个领域 record。`stable_digest` = Java 对规范化稳定字段 JSON（name/description/description_zh/version/category/tags）的 SHA-256 hex，算在 `RegistrySkillRecord` 工厂方法 `stableDigest()`。
- [ ] **Step 4:** 运行 → PASS。
- [ ] **Step 5: Commit** `feat(github-sync): registry source, skill catalog and sync task repositories`

### Task 3: 协议端点扩展（claim/registry-check/cursor/complete + sourceVersion）

**Files:**
- Modify: `server/skillhub-app/src/main/java/com/iflytek/skillhub/controller/GithubSyncInternalController.java`（L414 `ClaimedTaskResponse` 加 `registry` 字段；L366 后 kind 分支 `toResponse` 加 REGISTRY_SYNC 分支）
- Modify: `server/skillhub-app/src/main/java/com/iflytek/skillhub/service/GithubCredentialLeaseAppService.java`（claim 透传，确认无 kind 白名单拦截）
- Create: `server/skillhub-app/src/main/java/com/iflytek/skillhub/service/RegistrySyncLeaseAppService.java` + `server/skillhub-github-sync/.../RegistrySyncLeaseService.java`
- Modify: `server/skillhub-app/.../controller/GithubSyncUploadController.java`（`PackageReportRequest` L101 加 optional `sourceVersion`；`acceptReport` 写 ingestion 新列 + 推导 `upstream_download_url`）
- Test: `server/skillhub-app/src/test/java/com/iflytek/skillhub/controller/GithubSyncInternalControllerRegistryTest.java`

**Interfaces:**
- Consumes: Task 2 仓储签名。
- Produces（Go Task 7 依赖的 wire 契约）:
  - claim 响应新增 NON_NULL `registry: {baseUrl, pageFrom, pageTo, pageSize, cursorPage}`（仅 REGISTRY_SYNC 任务填充）。
  - 新端点 `POST /internal/github-sync/v1/tasks/{taskId}/registry-skill-check`，请求 `{lease, registrySkill:{namespace, slug, name, description, descriptionZh, version, category, tags[]}}`，响应 `{registrySkip: boolean, baselineChanged: boolean}`。
  - 新端点 `POST /internal/github-sync/v1/tasks/{taskId}/registry-cursor`，请求 `{lease, cursorPage}`，响应 `204`。
  - `POST .../packages/report` 请求新增 optional `sourceVersion`。
  - complete 复用现有 `/complete`：REGISTRY_SYNC 分支把 `pathCheckpoint` 解释为页号字符串，coverage COMPLETE/INCOMPLETE；`/fail` 复用，failure_reason ∈ `UPSTREAM_UNAVAILABLE/PAYWALLED/NOT_DOWNLOADABLE`（加进 `GithubSyncFailureReason` 枚举）。

- [ ] **Step 1: 写失败测试**（MockMvc 风格，仿现有 internal controller 测试）：REGISTRY_SYNC claim 返回 `registry` 块；无 `registry-sync/v1` 能力 claim 204/领不到；`registry-skill-check` 空基线返回 `registrySkip=false`；`registry-cursor` 持久化后 claim 续跑返回新 `cursorPage`；`packages/report` 带 `sourceVersion` 落库。
- [ ] **Step 2:** `cd server && make 目标或 ./mvnw -q -pl skillhub-app -am '-Dtest=GithubSyncInternalControllerRegistryTest' -Dsurefire.failIfNoSpecifiedTests=false test` → FAIL。
- [ ] **Step 3: 实现**：controller 分支 + 两个新端点 + `GithubSyncFailureReason` 三个值 + `acceptReport` 写新列（URL 推导：`{baseUrl}/api/v1/download?slug=..&namespace=..`，由 task→registry_source 取 baseUrl）。
- [ ] **Step 4:** 同 Step 2 → PASS。
- [ ] **Step 5: Commit** `feat(github-sync): REGISTRY_SYNC claim, skill-check, cursor and sourceVersion protocol`

### Task 4: 准入前差异门（registry-skill-check 服务）

**Files:**
- Create: `server/skillhub-github-sync/src/main/java/com/iflytek/skillhub/githubsync/RegistrySkillCheckService.java`
- Test: `server/skillhub-github-sync/src/test/java/com/iflytek/skillhub/githubsync/RegistrySkillCheckServiceTest.java`

**Interfaces:**
- Consumes: `JdbcRegistrySkillRepository.upsert/touch`（Task 2）。
- Produces: `RegistrySkillCheckService.check(UUID taskId, RegistrySkillPayload payload) -> CheckResult(boolean skip, boolean changed)`——命中基线且 digest 相同 → `skip=true` 且 `touch(last_seen_at)`；新技能或 digest 变化 → `upsert` 基线并 `skip=false`。

- [ ] **Step 1: 写失败测试**：`TestAdmitSkillWithoutVersion`（version=null 不抛异常、digest 稳定）；首查 skip=false；同负载二查 skip=true；version 变化后 skip=false。
- [ ] **Step 2:** 运行 → FAIL。
- [ ] **Step 3: 实现**（digest 复用 Task 2 的 `stableDigest()`）。
- [ ] **Step 4:** PASS。
- [ ] **Step 5: Commit** `feat(github-sync): registry skill baseline diff gate`

### Task 5: 调度器与启用开关

**Files:**
- Create: `server/skillhub-app/src/main/java/com/iflytek/skillhub/task/RegistryScanSchedulerTask.java`
- Modify: `server/skillhub-app/src/main/resources/application.yml`（`registry-scheduler-interval-ms: ${SKILLHUB_GITHUB_SYNC_REGISTRY_SCHEDULER_INTERVAL_MS:60000}`，加在 L187-205 的 github-sync 键区）
- Create: `server/skillhub-app/src/main/java/com/iflytek/skillhub/controller/admin/AdminRegistrySyncController.java`（`/api/v1/admin/github-sync/registry`，`@PreAuthorize("hasRole('SUPER_ADMIN')")`：`GET /source`、`PUT /source/status`、`GET /scans`）
- Test: `server/skillhub-app/src/test/java/com/iflytek/skillhub/task/RegistryScanSchedulerTaskTest.java`

**Interfaces:**
- Consumes: `JdbcRegistrySourceRepository.findEnabled/updateStatus`、`JdbcRegistrySyncTaskRepository.countInProgress/claim`（Task 2）。
- Produces: 调度循环——source ENABLED 且 `countInProgress==0` 时：以最近一轮记录的 `total`（无则先发 1 页探底）切 `ceil(total/100/50)` 个页区间批次插入 `registry_sync_task(status='PENDING')`。反压：复用 `GithubDiscoverySchedulerTask` 同款的审核积压/容量条件（读该类照搬其判断调用）。

- [ ] **Step 1: 写失败测试**：PAUSED 不建任务；ENABLED 建立正确页区间（total=300 → 1 批 [1,50]…按 50 页/批、pageSize=100 切）；已有在途批次不重复建；admin API 启停写状态。
- [ ] **Step 2:** FAIL。
- [ ] **Step 3: 实现**（调度器 + admin controller 仿 `AdminGithubSyncController` L84-87 形状）。
- [ ] **Step 4:** PASS。
- [ ] **Step 5: Commit** `feat(github-sync): registry scan scheduler and admin source controls`

### Task 6: 发布路径注册表分支

**Files:**
- Modify: `server/skillhub-app/src/main/java/com/iflytek/skillhub/service/GithubSyncPublicationAppService.java`（L50 `SOURCE_NOT_BOUND` 前加注册表分支；L268 附近 claim 结构带出 ingestion 新列）
- Modify: `server/skillhub-infra/src/main/java/com/iflytek/skillhub/infra/jpa/JdbcGithubSyncPublicationRepository.java`（claim 查询带出 registry 列）
- Test: `server/skillhub-app/src/test/java/com/iflytek/skillhub/service/GithubSyncRegistryPublicationTest.java`

**Interfaces:**
- Consumes: Task 1 的 ingestion 新列、Task 3 的 `acceptReport` 写入。
- Produces: `process(claim)`：`claim.registrySlug() != null` 时走注册表分支——发布 namespace 固定 `skillhub-cn`；不查 `github_source_binding`（不落 `SOURCE_NOT_BOUND`）；`expectedSkillId` = 同 `(registry_namespace, registry_slug)` 最近一条已发布摄入对应的 skill_id（查询历史摄入表）；其余调用原 `publishGithubSyncFromEntries(namespaceSlug, entries, visibility, ingestionId, contentSha256, expectedSkillId)` 不变。

- [ ] **Step 1: 写失败测试**：带 registry 坐标的摄入 → 处理后生成待审/发布且落 `@skillhub-cn`；同 slug 第二次内容变化摄入 → `expectedSkillId` 命中首个已发布 skill；无 registry 坐标摄入行为与现状一致（回归断言）。
- [ ] **Step 2:** FAIL。
- [ ] **Step 3: 实现**分支。
- [ ] **Step 4:** PASS。
- [ ] **Step 5: Commit** `feat(github-sync): publication path for registry ingestions`

### Task 7: Go controlplane 扩展

**Files:**
- Modify: `github-sync-go/internal/controlplane/platform.go`（加 `RegistrySyncCapability = "registry-sync/v1"`）
- Modify: `github-sync-go/internal/controlplane/client.go`（L261 `ClaimWithCapabilities` kind 白名单加 `"REGISTRY_SYNC"`；`ClaimedTask` 加 `Registry *RegistryTaskPayload`；新方法）
- Modify: `github-sync-go/internal/controlplane/upload.go`（L90 `ReportPackage` 加 `sourceVersion string` 参数）与 `github-sync-go/internal/worker/repository.go`（`deliverPackage` L311 加同名列参透传）
- Test: `github-sync-go/internal/controlplane/client_registry_test.go`

**Interfaces:**
- Produces（Task 8/9 消费）:
  - `type RegistryTaskPayload struct { BaseURL string; PageFrom, PageTo, PageSize, CursorPage int }`
  - `func (c *Client) CheckRegistrySkill(ctx, taskID string, lease LeaseProof, skill RegistrySkill) (skip bool, err error)`
  - `func (c *Client) ReportRegistryCursor(ctx, taskID string, lease LeaseProof, cursorPage int) error`
  - `type RegistrySkill struct { Namespace, Slug, Name, Description, DescriptionZh, Version, Category string; Tags []string }`（JSON tag 与 Task 3 wire 契约逐字一致）

- [ ] **Step 1: 写失败测试**（httptest 仿 `lease_test.go`）：kind=REGISTRY_SYNC 的 claim 解析出 `Registry` 块；kind 白名单外被拒；`CheckRegistrySkill` 解析 `registrySkip`；`ReportPackage` 请求体含 `sourceVersion`。
- [ ] **Step 2:** `cd github-sync-go && go test ./internal/controlplane -run Registry -v` → FAIL。
- [ ] **Step 3: 实现**。`ReportPackage` 加参后同步更新现有调用方 `repository.go deliverPackage`（暂传 `""`，Task 9 接线真实值），保持 `go build ./...` 通过。
- [ ] **Step 4:** PASS；`go test ./...`、`go build ./...` 通过。
- [ ] **Step 5: Commit** `feat(go-sync): registry task claim, skill-check, cursor and sourceVersion client`

### Task 8: Go internal/registry 包（列表 + 下载）

**Files:**
- Create: `github-sync-go/internal/registry/list.go`、`download.go`
- Test: `github-sync-go/internal/registry/list_test.go`、`download_test.go`

**Interfaces:**
- Consumes: Task 7 的 `RegistrySkill`（解析目标结构）。
- Produces:
  - `func FetchPage(ctx context.Context, client *http.Client, baseURL string, page, pageSize int, allowedHosts []string) ([]RegistrySkill, int /*total*/, error)` —— GET `{baseURL}/api/skills?page=&pageSize=`，解析 `{code:0,data:{skills:[...],total}}`；主机不在名单 → error。
  - `func Download(ctx context.Context, client *http.Client, baseURL, namespace, slug string, downloadAllowedHosts []string, maxBytes int64, dir string) (*repository.Artifact, error)` —— GET `{baseURL}/api/v1/download?slug=&namespace=`，跟随 302 但校验目标主机 ∈ downloadAllowedHosts；超 maxBytes 中止并返回 `ErrTooLarge`；写临时 ZIP 并计算 SHA-256。**复用 `internal/repository.Artifact`（Path/SizeBytes/SHA256），不新造类型**（internal/registry → internal/repository 单向导入，无环）。
  - 错误分类辅助：`ClassifyDownloadError(err) -> "UPSTREAM_UNAVAILABLE" | "PAYWALLED" | "NOT_DOWNLOADABLE"`（402/403 → PAYWALLED；`ErrTooLarge` 与其他下载失败 → NOT_DOWNLOADABLE；网络/5xx → UPSTREAM_UNAVAILABLE）。

- [ ] **Step 1: 写失败测试**（httptest）：`TestFetchPageParsesSkills`（stub JSON 样本用实测字段）；`TestFetchPageRejectsForeignHost`；`TestFetchPageToleratesReordering`（两页有重复 updated_at 也能全量解析，无去重假设）；`TestDownloadFollowsWhitelistedRedirect`；`TestDownloadRejectsForeignRedirect`；`TestDownloadEnforcesSizeBudget`；402 → PAYWALLED 分类。
- [ ] **Step 2:** `go test ./internal/registry -v` → FAIL。
- [ ] **Step 3: 实现**（http.Client 自定义 `CheckRedirect` 做主机校验；限速由调用方 Task 9 控制，本包不做）。
- [ ] **Step 4:** PASS。
- [ ] **Step 5: Commit** `feat(go-sync): registry upstream list fetcher and package downloader`

### Task 9: Go 注册表工作池与入口配置

**Files:**
- Create: `github-sync-go/internal/worker/registry.go`（`ExecuteRegistry`、`ProcessRegistry`，续租守护复用 `executeLeasedTask`）
- Modify: `github-sync-go/internal/worker/pool.go`（`PoolConfig` 加 `Registry RegistryLimits` 与 `RegistryWorkers int`；`Run` 启动第三个池 kind="REGISTRY_SYNC"；`supportedCapabilities` 加 `RegistrySyncCapability`；`Counters` 加 Registry 组；`countClaim/countError/countActive/setReady` 分支）
- Modify: `github-sync-go/cmd/github-sync/main.go`（env：`SKILLHUB_GITHUB_SYNC_REGISTRY_WORKERS`(默认1)、`SKILLHUB_GITHUB_SYNC_REGISTRY_MIN_REQUEST_INTERVAL`(默认500ms)、`SKILLHUB_GITHUB_SYNC_REGISTRY_ALLOWED_HOSTS`(默认 `api.skillhub.cn`)、`SKILLHUB_GITHUB_SYNC_REGISTRY_DOWNLOAD_ALLOWED_HOSTS`(默认 `skillhub-1388575217.cos.accelerate.myqcloud.com`)；healthHandler 加 registry 计数与 Ready）
- Test: `github-sync-go/internal/worker/registry_test.go`

**Interfaces:**
- Consumes: Task 7 client 方法、Task 8 包函数、现有 `deliverPackage`（`repository.go` L311）。
- Produces: `ExecuteRegistry(ctx, control, task *controlplane.ClaimedTask, limits RegistryLimits) error`；`type RegistryLimits struct { MinRequestInterval time.Duration; MaxPackageBytes int64; AllowedHosts, DownloadAllowedHosts []string }`。
- 流程：`for page := CursorPage; page <= PageTo; page++` → `FetchPage` → 逐技能 `CheckRegistrySkill`（skip 则 continue）→ `Download` → `deliverPackage(task, admission{commitSHA: sha256[:40], skillPath: slug}, artifact, nil sourceTag, sourceVersion)` → `ReportRegistryCursor(page)`。失败语义：单技能 `PAYWALLED`/`NOT_DOWNLOADABLE` 记入本地失败列表并继续下一技能，任务末尾 `Complete`（coverage=INCOMPLETE，pathCheckpoint=最后完成页）；`UPSTREAM_UNAVAILABLE` 走 `/fail` 整任务短退避。限速：每次上游调用前 `time.Sleep` 到 `MinRequestInterval` 边界（不含 Java 调用）。

- [ ] **Step 1: 写失败测试**（httptest 伪装 Java + 上游两个 stub server，env 注入 baseURL）：`TestExecuteRegistrySkipsUnchangedSkills`（skip 后无下载请求发生）；`TestExecuteRegistryDeliversChangedSkill`（断言 deliverPackage 三连调用的 wire 形状：admission sha40、report sourceVersion）；`TestExecuteRegistryPersistsCursor`（中断后续跑从 cursorPage 开始）；`TestExecuteRegistryRateLimitsUpstreamCalls`（两次上游调用间隔 ≥ MinRequestInterval）；PAYWALLED 后批次继续。
- [ ] **Step 2:** `go test ./internal/worker -run Registry -v` → FAIL。
- [ ] **Step 3: 实现**。
- [ ] **Step 4:** PASS；`go test ./...`、`go build ./...` 全绿。
- [ ] **Step 5: Commit** `feat(go-sync): registry worker pool with rate limiting and cursor resume`

### Task 10: Java↔Go 互操作测试

**Files:**
- Modify: `server/skillhub-app/src/test/java/com/iflytek/skillhub/controller/GithubSyncHttpIngestionInteropTest.java`（新增 `@Test registrySyncEndToEndThroughJava`）
- Modify: `github-sync-go/internal/controlplane/testdata/httpinterop/main.go`（支持 REGISTRY_SYNC：从 `SKILLHUB_INTEROP_REGISTRY_BASE_URL` 等环境变量取上游 stub 地址，执行 Task 9 流程的精简版）
- Modify: 测试内用内置 stub server 模拟上游列表 + ZIP 下载 + 302（Java 测试里起 `com.sun.net.httpserver` 或项目现有 stub 设施）

**Interfaces:**
- Consumes: Task 1-9 全部。
- Produces: 端到端断言集。

- [ ] **Step 1: 实现测试场景**：Go 子进程 claim REGISTRY_SYNC → 拉列表（stub 上游）→ `registry-skill-check` → 下载 → 上传 → 报告（含 sourceVersion）→ Java 摄入校验 → Scanner 桩安全 → 批准 → 发布到 `@skillhub-cn`。断言：ingestion 行哨兵坐标（repository_id=source.id、commit_sha 40 hex、skill_path=slug）+ `registry_version` + `upstream_download_url`；同内容第二次全轮落 `NO_CHANGE`；402 stub → `PAYWALLED` 延后；超限 stub → `NOT_DOWNLOADABLE`；无 `registry-sync/v1` 的 Go 子进程领不到该任务。
- [ ] **Step 2:** `cd server && SKILLHUB_GITHUB_SYNC_ARCHIVE_FIXTURE 未需——本用例直接走 stub` 运行：`./mvnw -q -pl skillhub-app -am '-Dtest=GithubSyncHttpIngestionInteropTest#registrySyncEndToEndThroughJava' -Dsurefire.failIfNoSpecifiedTests=false test`（需本机 Go 与 Docker，照该测试类现有前置）→ 调到 PASS。
- [ ] **Step 3: Commit** `test(github-sync): registry sync end-to-end interop through Java`

### Task 11: Admin Web（管理页一节）

**Files:**
- Modify: `web/src/api/client.ts`（`githubSyncAdminApi` L313 加 `registrySource`/`updateRegistrySource`/`registryScans`）
- Regenerate: `web/src/api/generated/schema.d.ts`（跑项目生成命令，不手改）
- Modify: `web/src/features/github-sync/`（新增 `github-sync-registry.tsx`，挂进 `github-sync-overview.tsx` 或路由页；@tanstack/react-query hooks 进 `use-github-sync-admin.ts`）
- Modify: `web/src/i18n/locales/{en,zh,ko,ru}.json`（`githubSync.registry*` 键）
- Test: 扩展 `web/src/i18n/github-sync-locale.test.ts`

**Interfaces:**
- Consumes: Task 5 的 admin API（OpenAPI 已由 Task 5 暴露）。

- [ ] **Step 1: 重新生成类型并写 locale 测试断言**（四语言键齐全）→ FAIL。
- [ ] **Step 2: 实现**组件：来源状态卡（ENABLED/PAUSED 切换按钮）+ 最近扫描列表（批次区间、游标、状态）。样式复用同目录现有组件与 `cn()`。
- [ ] **Step 3:** `cd web && npm test -- github-sync-locale` → PASS；`npm run build` 通过。
- [ ] **Step 4: Commit** `feat(web): registry source admin section for github sync`

### Task 12: 文档与 OpenAPI

**Files:**
- Modify: `docs/api/github-sync-internal.openapi.yaml`（`/tasks/claim` 响应 registry 块、两个新端点、report 的 sourceVersion、claim kind 枚举）
- Modify: `docs/api/github-sync-internal.md`（新增 `## 10. 注册表上游任务合同`：调用顺序、哨兵坐标语义、错误码、平台暂停适用）
- Modify: `github-sync-go/README.md`（registry 池 env 表行 + 一段接线状态）
- Modify: `docs/05-business-flows.md`（按 AGENTS 要求：业务流变化先读后补 registry 来源一节）
- Test: 文档交叉检查（AGENTS 高价值检查项）

- [ ] **Step 1:** 对照 Task 3/7 实现逐字段核对 OpenAPI 与 md（字段名、错误码、幂等语义）。
- [ ] **Step 2:** `grep -n "REGISTRY_SYNC" docs/ github-sync-go/README.md` 与源码枚举一致性人工核对；更新 `docs/05-business-flows.md`。
- [ ] **Step 3: Commit** `docs(github-sync): registry upstream task contract and business flow`

### Task 13: Staging 小规模试运行（人工授权后执行）

**Files:** 无代码；输出验证记录到本变更 `verification.md`。

- [ ] **Step 1:** staging 部署 Java+Go（同一 Compose profile），管理员 API 把 registry_source 置 ENABLED 前确认 `total` 快照逻辑。
- [ ] **Step 2:** 临时把批次切小（batch_pages=1）跑前 2 页：验证 claim→扫描→差异→下载→摄入→待审全链路、限速间隔生效（日志时间戳）、平台暂停能停 REGISTRY_SYNC。
- [ ] **Step 3:** 测量包大小/文件数/SKILL.md 布局分布与超限比例，写进 `verification.md`；据实决定是否调 `batch_pages`/限速。
- [ ] **Step 4:** 全量放开前由用户确认（业务知会上游的决策点）。
