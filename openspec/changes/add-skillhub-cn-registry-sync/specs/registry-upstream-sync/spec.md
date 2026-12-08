## Purpose

定义注册表型上游来源（首个实例：skillhub.cn）的登记、调度、采集执行、包处理与元数据目录契约，使其与现有 GitHub 同步共用任务协议、摄入、扫描、审核与发布链路，且全程可审计、可暂停、可续跑。

## ADDED Requirements

### Requirement: 注册表来源 SHALL 受管理员启停并归属平台 namespace

系统 SHALL 提供注册表来源配置（上游基址、状态、节奏），默认 PAUSED，仅平台管理员可启用或暂停。启用的注册表来源 SHALL 归属不可删除的平台 namespace（`@skillhub-cn`）；来源停用 SHALL 停止生成新批次，且不影响已发布版本与在途摄入。

#### Scenario: 默认不开采
- **WHEN** 部署完成且管理员未启用注册表来源
- **THEN** 系统不创建任何注册表批次任务，不发起对上游的请求

#### Scenario: 管理员暂停来源
- **WHEN** 管理员将来源置为 PAUSED
- **THEN** 新批次不再生成，在途批次按当前检查点安全收尾或暂停
- **AND** 已发布版本保持可用

### Requirement: 调度 SHALL 以全量扫描与差异增量推进

调度器 SHALL 周期性全量分页拉取上游目录（不依赖上游排序或时间戳的稳定性），以页区间批次下发任务并持久化页游标；包采集增量 SHALL 以目录基线对比为准，仅新增或变更技能进入包采集。同一来源 SHALL 至多一个在途批次；审核积压或容量阻塞时 SHALL 暂停生成新批次。

#### Scenario: 首次全量
- **WHEN** 来源首次启用
- **THEN** 系统按上游 total 切分页区间批次并逐批执行，页游标持久化可续跑

#### Scenario: 未变更技能跳过下载
- **WHEN** 新一轮目录扫描发现某技能的稳定元数据与基线一致
- **THEN** 该技能不生成包采集工作，已发布版本不受影响
- **AND** 新增或元数据变更的技能进入包采集与现有审核流程

### Requirement: 执行端 SHALL 限速采集并按原因分类失败

Go 执行端领取 `REGISTRY_SYNC` 任务 SHALL 携带 `registry-sync/v1` 能力标记，且注册表采集 SHALL 受平台采集安全暂停（`platform-pause/v1`）约束，与 GitHub 任务同规则停发与确认；对上游的请求 SHALL 限制为目标主机名单（含下载 302 跳转目标）与可配最小间隔，出站失败按 `UPSTREAM_UNAVAILABLE` 短退避，付费或拒绝下载按 `PAYWALLED` 延后且批次内不重试。任务负载中的 URL SHALL NOT 被直接信任，请求主机必须校验。

#### Scenario: 旧执行端混跑
- **WHEN** 未上报 `registry-sync/v1` 能力的实例请求领取
- **THEN** 系统不向其下发注册表任务

#### Scenario: 平台暂停
- **WHEN** 管理员触发平台采集安全暂停
- **THEN** 注册表任务与 GitHub 任务一同停发，在途任务按现有确认语义安全收尾

#### Scenario: 付费技能
- **WHEN** 某技能下载返回付费或拒绝状态
- **THEN** 该包按 `PAYWALLED` 延后，批次继续处理其余技能，不触发重试风暴

### Requirement: 包处理 SHALL 复用摄入审核链路并保留上游审计坐标

注册表安装包 SHALL 走与 GitHub 采集相同的包准入、预签名上传、摄入校验、安全扫描、同步待审与发布事务。每个摄入包 SHALL 记录上游 namespace、slug、version 与上游下载端点（由来源配置推导）作为审计坐标；共享摄入表中 GitHub 形状的坐标列 SHALL 以注册哨兵语义填充，逐包幂等唯一键语义不变。同内容重采 SHALL 落 `NO_CHANGE`，新版本或内容变化 SHALL 生成新的同步待审项。无上游审计坐标的包 SHALL NOT 进入发布流程。

#### Scenario: 同内容重采
- **WHEN** 同一 slug 与 version 的包内容与已摄入记录一致
- **THEN** 系统落 `NO_CHANGE`，不新增版本或审核项

#### Scenario: 新版本发布
- **WHEN** 上游某技能发布新 version 且内容指纹变化
- **THEN** 生成新的同步待审项，旧审核被替代的现有 revision 语义适用

### Requirement: 元数据目录 SHALL 服务调度与审计且不直接公开

系统 SHALL 保存上游技能完整元数据为内部目录记录，含原始 JSON、版本、上游时间戳与本侧采集时间，用于增量水位、批次去重与审计对照。首期目录 SHALL NOT 直接暴露为公开搜索或市场数据；市场内容仍只来自经过审核的摄入包。

#### Scenario: 目录与市场分离
- **WHEN** 某技能仅完成元数据入库而安装包尚未通过审核
- **THEN** 公开市场不出现该技能，目录记录仅用于调度与对照
