## 产品介绍

SkillHub 的 1Panel 本地应用部署包，包含四个服务：服务端（skillhub-server）、网页端
（skillhub-web）、安全扫描器（skillhub-skill-scanner）和可选的 GitHub 采集执行器
（skillhub-github-sync）。PostgreSQL 与 Redis 使用面板已有实例，通过 `1panel-network`
接入；对象存储默认使用本机磁盘目录，可切换 S3 兼容存储（需修改 Compose 补充
`SKILLHUB_STORAGE_S3_*` 变量）。

## 安装前准备

1. 在面板「数据库」的目标 PostgreSQL 实例上新建数据库（默认 `skillhub`）和普通业务账号
   （默认 `skillhub_app`），不授予超级用户权限。本包使用独立业务字段，避开 1Panel
   自动建号申请超级用户权限的流程。
2. 在目标 Redis 实例上配置 ACL 账号和密码，确定 database 编号（成都约定 SkillHub 使用 4）。
3. 确认四个镜像可拉取，默认 `ghcr.io/iflytek/skillhub-{server,web,scanner,github-sync}:v0.2.29`。
   私有环境先导入或镜像化后再填写实际镜像引用。
4. 公网入口由面板已安装的 OpenResty 反代到本机回环端口（默认 `127.0.0.1:18982`）。
   OpenResty 需覆盖（而非追加）`X-Forwarded-Proto` 并保留完整公网 Host。

## 参数要点

- 公网访问地址：填最终 HTTPS 地址（如 `https://skillhub.persaas.cn`，无尾斜杠），
  影响 OAuth 回调、设备授权链接和页面展示的 CLI 安装命令。
- 匿名下载 Cookie 密钥：留空时由 `scripts/init.sh` 自动生成，保存在应用目录
  `config/generated.env`（权限 0600）。升级沿用原文件；重复安装不会覆盖。
- 引导管理员：首次安装开启并设置密码；完成初始化后可在参数页关闭。
- HTTPS 会话 Cookie 与信任反代协议头默认开启，前提是 Web 端口只绑定本机回环且由
  OpenResty 提供 TLS。如改为直连暴露，请把两项改回 `false`。
- 同步服务密钥：Java 与 Go 共享的至少 32 字符随机串，留空则 GitHub 采集无法启动。

## 升级

同步完整版本目录到服务器 `/opt/1panel/resource/apps/local/skillhub/`，在应用商店点
「同步本地应用」，再升级已安装实例并沿用原有参数。升级前备份数据库和存储目录
（服务端启动会自动执行 Flyway 迁移，回退镜像不等于回退数据库）。

## 健康验证

- 容器内：`wget -qO- http://127.0.0.1:8080/actuator/health`（服务端，含 DB/Redis 检查）。
- 宿主机：`curl -f http://127.0.0.1:18982/api/v1/site-presentation`（网页端 + API 链路）。
- 公网：登录页与 `/registry/skill.md` 返回 200。
