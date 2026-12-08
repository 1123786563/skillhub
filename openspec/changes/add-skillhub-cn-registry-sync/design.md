# 注册表上游来源同步（skillhub.cn）技术设计

## 目标与非目标

**目标**：把 skillhub.cn 作为持续同步的上游来源；先做全站技能元数据 + 安装包采集，经现有摄入/扫描/审核管线发布。

**非目标（首期不做）**：TEAM 范围来源；付费技能包；与 GitHub 来源的自动绑定（`upstream_url` 命中也不绑，各自独立同步，靠内容指纹 NO_CHANGE 去重兜底）；skillsets / MCP 插件；自动审核通过；元数据目录暴露给公开搜索；GitHub 侧任何行为变化。

**反对目标**：绕过任务模型的旁路采集；无审计的发布；对上游的请求风暴。

## 备选方案

- **A（选定）：扩展现有任务模型**。Java 加来源类型与 `REGISTRY_SYNC` 任务，Go 加注册表工作池，复用租约、准入、上传、摄入、审核发布全链路。代价是双端改动与内部协议扩展；收益是审计、暂停、续跑、审核全在现有控制面内，符合"发布必须留审计"的硬规则。
- **B（否决）：独立采集器绕过任务模型**。改动小，但无租约、无审计、无暂停控制，增量与重采无处挂靠，违反项目核心规则。
- **泛化重构（否决）**：把 github-sync 模块抽象成通用"上游同步"框架。远超本次需求，风险大。

## 上游事实（2026-12-08 实测）

- API 基址 `https://api.skillhub.cn`，无鉴权、无反爬，curl 直连返回 JSON；主站 `skillhub.cn` 为 SPA，对非浏览器请求返回 HTML 回退，不要打主站。
- 列表：`GET /api/skills?page=&pageSize=` → `{code:0, data:{skills:[...], total}}`。`total` 约 25.7 万；实测 pageSize 上限 100（200 被拒），无游标分页参数。
- **排序与时间戳不可依赖（增量设计的关键约束）**：`sortBy=updated_at` 无稳定次序——同秒重复请求顺序不同、毫秒时间戳跨页重复且无 tie-break；且 `updated_at` 在记录间持续前移（间隔 20 秒的两次请求，榜首记录全部换成新值，含创建于数月前的技能），它不是内容更新时间。因此增量不能依赖上游排序或时间戳水位，必须全量扫描后本侧对比。
- 技能记录字段：`slug`、`namespace{canonicalName,publicSlug,handle}`、`name`、`description`、`description_zh`、`category/subCategories/tags/labels`、`downloads/installs/stars/score`、`verified`、`version`、`source`、`upstream_url`、`upstream_owner_login`、`publisher/ownerName`、`homepage`、`iconUrl`、`created_at/updated_at/last_synced_at`（毫秒 epoch）。
- 安装包：`GET /api/v1/download?slug=&namespace=` → 302 → 腾讯 COS 公开 ZIP URL（含内部数字 id 与 version，如 `.../skills/<id>/<slug>/<version>.zip`；该 id 不在列表元数据中，必须跟随 302，不能自行拼 URL）。抽样包为根目录 `SKILL.md` 的小包，与现有校验政策兼容；全量大小/文件数分布待试运行测量。
- 合规：主站 robots.txt 对爬虫 Disallow `/api/`、`/ajax/`；本设计只请求 api 子域的公开 JSON 接口并限速（见下）。是否需要与腾讯侧正式知会/合作属业务决策，不在本设计内解决。

## 总体结构

沿用"Java 管一切状态、Go 只做执行器"的现有分工。

```
Java skillhub-github-sync 模块                    Go github-sync-go
┌──────────────────────────────┐                ┌─────────────────────────┐
│ registry_source   来源配置/启停 │                │ registry 工作池          │
│ registry_skill   元数据目录+水位│  REGISTRY_SYNC │  分页拉列表 → 目录入库    │
│ registry_sync_task 批次/游标/租约│ <────────────> │  下载 ZIP(302→COS)      │
│ 调度器(独立 interval)          │  claim/report  │  复用准入→预签名PUT→回报  │
│ 摄入=复用现有(注册表坐标)       │  upload ticket │                         │
│ 审核/发布=复用，绑定路径扩展    │                │                         │
└──────────────────────────────┘                └─────────────────────────┘
```

## 数据模型（新增表，均在 `skillhub-github-sync` 模块）

- `registry_source`：上游注册表来源。字段：baseUrl（`https://api.skillhub.cn`）、状态（ENABLED/PAUSED，默认 PAUSED）、namespace 归属（`@skillhub-cn`，不可删除平台 namespace，建库时迁移创建）、调度节奏、每次批次页数上限。首期只有一行 skillhub.cn；表结构按"注册表来源"建模但不做多余抽象。
- `registry_skill`：元数据目录，一上游技能一行。键：source + upstream namespace canonicalName + slug。存映射后的稳定元数据字段 + 原始 JSON + `version` + 本侧首次/最近扫描时间。用途：每轮全量扫描的差异基线（新增/变更判定）、包采集调度、审计对照。downloads/stars 等churn指标只覆盖、不参与变更判定。不建公开索引，不接搜索。
- `registry_sync_task`：目录扫描批次任务。字段：页区间（`pageFrom/pageTo`，pageSize 固定 100）、游标（最后完成页号）、状态、租约、失败原因。全量扫描不依赖上游排序稳定，中断续跑即重扫该页。租约/心跳/结算复用 `GithubSyncLeaseService` 的模式；若服务与 GitHub 坐标强耦合，则同模块并列实现 `RegistrySyncTaskRepository`，不反向耦合两套坐标。
- 摄入记录：复用现有同步摄入表；其 GitHub 坐标列（`repository_id`/`commit_sha`/`skill_path` 均为 NOT NULL 且构成逐包幂等唯一键）以注册语义的哨兵坐标填充：`repository_id` = 注册表来源坐标行，`commit_sha` = 包内容 SHA-256（内容寻址，幂等键语义不变），`skill_path` = 上游 slug。另存注册表坐标列（namespace/slug/version）与上游下载端点 URL（由 Java 按来源配置推导，不采信 Go 上送的任意 URL）。发布/绑定不是零改动：`github_source_skill_binding` 为 GitHub 形状，注册表技能需要并列的来源绑定路径，`expectedSkillId` 解析按注册表坐标进行。
- 已知偏差（V148）：交付链表（`github_sync_package_admission`、`github_sync_package_ingestion`、`github_sync_path_result`）的 `task_id` 外键至 `github_sync_task` 已放宽删除——注册表任务的 `task_id` 引用 `registry_sync_task`，`registry_sync_task` 是注册任务的唯一事实来源（不在 `github_sync_task` 建影子行，`kind` CHECK 保持不动）。任务存在性与租约归属由应用层校验：两个租约服务（`GithubSyncLeaseService` / `RegistrySyncLeaseService`）在准入/签发/回报 SQL 中按 task_id 匹配两张任务表的活动租约，其余约束（含 V82 逐包幂等唯一键）不变。附带偏差：共享交付链语句（`issue`/`readReport` 等）中的租约校验改为非锁定读（Postgres 无法穿透 UNION 锁定任务行，改为 `FOR UPDATE OF admission[, upload]`），校验与写入之间存在 TOCTOU 窗口——回报可能对一条刚过期并被接管的租约提交；可接受因为回报路径幂等（重复回报坍缩为既有摄入行）、逐包唯一键兜底、接管本身受租约到期时间门控，且注册表准入路径仍在自己的任务行上持锁。另一已接受偏差（评审裁定 R9）：`skillhub-github-sync` 模块以 test scope 引入 `spring-boot-starter-test`（仅为复用既有测试基建编写单元测试，不进入生产类路径），作为全局约束"不新增 Maven 依赖"的例外。

## 任务协议扩展（`/internal/github-sync/v1`，向后兼容）

- `kind` 枚举新增 `REGISTRY_SYNC`；能力标记新增 `registry-sync/v1`（仿 `official-discovery/v1`：旧 Go 不领取新任务，Java 不向无能力实例下发）。REGISTRY_SYNC 按现有合同纳入平台采集安全暂停：领取要求 `platform-pause/v1`，平台暂停时与 GitHub 任务同规则停发与确认，Go 暂停流程复用。claim/renew/report/upload 票据流程不变。
- 逐包回报新增可选字段 `sourceVersion`（上游 version 字符串，仅作审计坐标）。GitHub 任务不填，语义不变。OpenAPI 与 `docs/api/github-sync-internal.md` 同步更新。
- REGISTRY_SYNC 任务负载：`pageFrom/pageTo/pageSize`。无水位字段（增量见"调度与增量"）。
- 新延后原因：`UPSTREAM_UNAVAILABLE`（5xx/网络，短退避重试）、`PAYWALLED`（下载 402/403，批次内不重试）、`NOT_DOWNLOADABLE`（其他下载失败）。复用现有容量类原因语义。

## 调度与增量

上游排序与时间戳不可依赖（见上游事实），增量采用"全量扫描 + 本侧差异"：

- 新调度器（独立 `SKILLHUB_GITHUB_SYNC_REGISTRY_SCHEDULER_INTERVAL_MS`，默认 60000，仿现有调度器）：来源 ENABLED 且无在途批次时开启一轮目录扫描，按 `total/100` 切页区间批次（每批默认 50 页）。
- 每轮扫描把目录记录与 `registry_skill` 基线对比（稳定字段 + version）；新增或变更的技能生成包采集工作，未变更技能跳过下载。包采集与目录扫描解耦，各自串行。
- 全量一轮元数据约 2.6 千请求（pageSize=100，限速 500ms ≈ 21 分钟），包下载另计；扫描周期由管理员配置，首轮后按轮次推进。
- 批次间串行（单来源同时至多一个在途批次）；反压复用现有机制思想：审核积压或容量阻塞时暂停新批次。
- 启停：管理员 API（来源 PAUSED/ENABLED）+ 管理页展示扫描进度、包队列与最近结果。Web 改动限一节，复用现有 github-sync 管理页模式。

## Go 采集管线（新 `internal/registry` 包 + `worker` 池扩展）

- 工作池：`SKILLHUB_GITHUB_SYNC_REGISTRY_WORKERS`（默认 1），claimLoop 同现有模式，kind=`REGISTRY_SYNC`；`/metrics` 增加对应计数；就绪探针加入该池。
- 列表拉取：GET `api.skillhub.cn/api/skills`，固定 pageSize=100，按页推进并落检查点；响应解析失败记 `UPSTREAM_UNAVAILABLE`。
- 请求限速：同任务内请求间最小间隔（`SKILLHUB_GITHUB_SYNC_REGISTRY_MIN_REQUEST_INTERVAL`，默认 500ms）；失败退避固定序列（1/2/4/8/15 分钟，仿现有进程退避）；出站走与 GitHub 相同的代理环境变量。无配额接口，不做余额观测。
- 下载：跟随 302 到 COS 下载 ZIP；大小预算复用现有包工作区/上传上限政策，SHA-256 现算；`X-SkillHub-*` 类头信息不存在，包内容校验完全依赖现有 Java 端 ZIP/SKILL.md 校验。
- 上传与回报：完全复用现有准入→预签名 PUT→逐包回报；`sourceTag` 留空，`sourceVersion` 填上游 version。
- 元数据入库：每页解析出的技能记录随逐包回报或批次回报上送（协议新增可选 `skills` 摘要负载，或包回报带全量记录；实现取包回报附带上送，避免新接口）——**留给 builder 权衡：** 元数据上送走逐包回报扩展还是独立批次回报字段，以实现简单、可重放为准。

## 包身份、去重与发布

- 上游技能身份 = registry source + upstream namespace canonicalName + slug。市场版本沿用现有 GitHub 同步的合成版本方案（内容指纹派生）；`sourceVersion` 仅作审计坐标，不作为市场版本——上游 version 缺失、重复或非法时不需要发布侧特殊处理。
- 内容指纹与现有机制一致：同内容重采落 `NO_CHANGE`；新 version 或内容变化生成新同步待审项；旧审核被新目标替代的现有 revision 语义直接复用。
- 市场 namespace：包发布到 `@skillhub-cn` 平台 namespace 下（slug 冲突时沿用现有同步冲突处理）。
- 上游删除/下架：首期记录目录状态（最近采集时间不再前进），不自动删除已发布版本；下架策略后续单独评审。

## 安全与合规

- 只请求 `api.skillhub.cn` 公开 JSON API；Go 侧允许的主机名单校验仿 `ALLOWED_S3_HOSTS` 思路：API 请求限 `SKILLHUB_GITHUB_SYNC_REGISTRY_ALLOWED_HOSTS`（默认 `api.skillhub.cn`），302 跳转目标限 `SKILLHUB_GITHUB_SYNC_REGISTRY_DOWNLOAD_ALLOWED_HOSTS`（默认按实测配置该来源的 COS bucket 主机），任务负载中的 URL 不被直接信任，防止任意重定向收集。
- 无凭证：API 无鉴权；将来若需要 token，走现有凭证加密存储，不新造机制。
- 限速为合规姿态的一部分（默认 500ms 间隔 ≈ 每秒 ≤2 请求，全量元数据扫描约 2.6 千请求；安装包下载另计但同样限速）；业务上是否知会上游由负责人决策，docs 中记录该决策与 robots.txt 事实。
- 不采集个人身份信息；`publisher/ownerName` 按上游公开展示信息处理。

## 部署与回滚

- 无新容器；Java 与 Go 配套升级。安全顺序：先升 Java（不会产生 REGISTRY_SYNC 任务，旧 Go 不受影响），再升 Go，最后管理员启用来源。回滚：停用来源 + 回退 Go（能力标记保证旧 Go 不领新任务）。
- 新表迁移随 Java 正常迁移机制发布；启用来源前不产生业务数据。

## 验证

- Go 单元：列表解析与分页游标、扫描中断续跑、下载 302 跟随与大小预算、限速与退避、两类主机名单校验（stub 服务器）。
- Java 互操作（仿 `GithubSyncHttpIngestionInteropTest` 模式）：stub api.skillhub.cn 与 COS → claim REGISTRY_SYNC → 列表 → 差异判定 → 下载 → 上传 → 摄入 → Scanner 桩 → 批准 → 发布；同内容重采 `NO_CHANGE`；付费技能落 `PAYWALLED`；能力协商：无 `registry-sync/v1` 的实例不领取；平台暂停覆盖 REGISTRY_SYNC。
- Staging 手动小规模试运行：限定页区间（如前 2 页）+ 限量包下载，测量包大小/文件数/SKILL.md 布局分布与超限比例，验证全链路与审计记录后再放开。首期包政策沿用全局上限，超限包落 `NOT_DOWNLOADABLE`，不做每来源配额（已知限制）。

## 留给 builder 的实现权衡

- 租约服务是泛化复用还是并列实现（以不反向耦合两套坐标为准）。
- 元数据上送协议的落点（逐包回报扩展 vs 批次回报字段）。
- `registry_sync_task` 与现有任务表的关系（独立表 vs 现表加可空列）——倾向独立表，现有 GitHub 任务表 GitHub 字段过密。
- 管理页是复用现有页面加节还是新路由，遵循现有前端模式取最小改动。
