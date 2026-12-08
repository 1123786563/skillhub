# 1Panel 本地应用包

`apps/skillhub/` 是 SkillHub 的 1Panel v2 本地应用包，结构与 1Panel 本地应用目录一致：

```
apps/skillhub/
├── data.yml            # 应用元数据（JSON）
├── README.md           # 安装与运维说明
├── logo.png
└── 0.2.29/             # 版本目录，目录名 = 应用版本
    ├── data.yml        # 安装表单字段（JSON）
    ├── docker-compose.yml
    └── scripts/        # init.sh（生成密钥、建宿主机目录）、keys.tsv、state.txt
```

## 校验

从仓库根目录运行（需要 `docker compose` 与 `jq`，只渲染 Compose，不启动服务）：

```sh
make check-1panel        # 或 bash scripts/ci/check-1panel.sh
```

校验内容包括：Compose 结构断言（panel 网络、回环端口、容器名、标签）、表单字段
唯一性与 fixtures 渲染、`init.sh` 语法与幂等（两次生成 `config/generated.env` 内容
一致）、渲染结果的运行时断言（Spring profile、健康检查端点、env_file 插值出的
64 位十六进制密钥等）。

## 同步到服务器

把核验过的应用目录同步到 1Panel 服务器 `/opt/1panel/resource/apps/local/skillhub/`，
在应用商店点「同步本地应用」后安装或升级实例。

注意：服务器上已安装实例的 `/opt/1panel/apps/local/skillhub/skillhub/` 是 1Panel
安装时的工作目录，可能带有运维手工修复（历史上曾有 `*.pre-storagefix-*` 备份）。
升级前先对比资源目录与安装目录的 Compose 差异，确认手工修复已被本包吸收，否则
升级会用资源目录覆盖安装目录导致回退。
