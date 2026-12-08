## Why

SkillHub 需要扩充市场 SKU：skillhub.cn（腾讯）是中文 AI Skills 社区，其公开 JSON API（`api.skillhub.cn`，无鉴权）提供全站约 25.7 万个技能的元数据与安装包下载。把它作为持续同步的上游来源，可批量引入经过对方安全审核的技能，走 SkillHub 自己的摄入、扫描与审核流程发布。

## What Changes

- 新增注册表型上游来源 `@skillhub-cn`：平台管理员可启停，默认关闭。来源归属不可删除的平台 namespace，与 `@github` 并列。
- Java（`skillhub-github-sync` 模块）新增 `REGISTRY_SYNC` 任务类型：全量目录扫描批次调度、本侧差异控制包采集增量，复用现有租约、包准入、预签名上传、逐包回报、摄入、扫描与审核流程；发布绑定路径按注册表来源扩展。
- Go 采集服务新增注册表工作池（能力标记 `registry-sync/v1`）：分页拉取元数据入库目录，逐技能下载安装包（302 → 对方 COS 公开 ZIP），复用现有上传与回报管线；请求间限速可配。
- 元数据完整记录保存为内部目录（`registry_skill`），用作每轮扫描的差异基线、去重与审计对照；首期不直接暴露给公开搜索。上游排序与时间戳经实测不可依赖（`updated_at` 持续churn、无稳定 tie-break），故增量靠全量扫描 + 本侧对比，不依赖上游游标。
- 付费或不可下载技能按独立延后原因处理，不重试风暴。带 `upstream_url` 的技能首期不自动绑定 GitHub 来源。

## Capabilities

### New Capabilities

- `registry-upstream-sync`：注册表型上游来源的登记、调度、采集执行、包处理审计与元数据目录。

### Modified Capabilities

无。任务领取/回报协议为向后兼容扩展（新增任务 kind 与能力标记、逐包回报可选 `sourceVersion` 字段）；现有 GitHub 执行、来源管理与审核能力行为不变。

## Impact

- **后端与数据**：新增来源配置、技能目录、注册表任务与批次进度表；摄入来源身份增加注册表坐标（namespace/slug/version）；管理 API 与管理页新增来源启停与进度展示。
- **服务与部署**：Go 服务同一容器内新增工作池与环境变量；无新容器。Java 与 Go 须配套升级（能力标记协商保证混跑安全）；上线后由管理员显式启用来源。
- **Web**：GitHub 同步管理区新增注册表来源一节（启停、批次进度、最近结果）。
- **安全与合规**：`api.skillhub.cn` 为对方公开 JSON API；对主站 robots.txt（Disallow `/api/`）的适用性做记录，采数仅走 api 子域并限速。所有包经现有扫描与独立审核后才可能发布；每个摄入包保留上游 URL 与版本审计记录。
