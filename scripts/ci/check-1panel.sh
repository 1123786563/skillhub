#!/usr/bin/env bash
# 校验 1Panel 本地应用包：结构断言 + fixtures 渲染 + init.sh 幂等，不启动任何服务。
# 需要 docker compose 与 jq。
set -euo pipefail

root=$(cd "$(dirname "$0")/../.." && pwd)
workspace=$(mktemp -d)
trap 'rm -rf "$workspace"' EXIT
cp -R "$root/deploy/1panel/apps" "$workspace/apps"

for compose in "$workspace"/apps/*/*/docker-compose.yml; do
  app=$(basename "$(dirname "$(dirname "$compose")")")
  (
    cd "$(dirname "$compose")"
    bash -n scripts/init.sh

    # 包结构断言：panel 网络、唯一主容器、createdBy 标签、表单字段唯一且不含 PANEL_DB_NAME。
    jq -e --arg network "1panel-network" '
      .networks.panel == {external:true,name:$network} and
      ([.services[] | select(.container_name == "${CONTAINER_NAME}")] | length) == 1 and
      all(.services | to_entries[];
        .value.labels.createdBy == "Apps" and
        .value.networks != null)
    ' docker-compose.yml >/dev/null
    jq -e '
      [.additionalProperties.formFields[].envKey] |
      length == (unique | length) and index("PANEL_DB_NAME") == null
    ' data.yml >/dev/null

    # 由表单字段构造 fixture 安装参数并渲染（不拉取镜像、不启动容器）。
    jq -r '
      .additionalProperties.formFields[] |
      .envKey + "=" + (
        if .type == "service" then "fixture"
        elif .default != "" then (.default | tostring)
        elif .required then "fixture"
        else "" end)
    ' data.yml > .env
    printf '%s\n' 'CONTAINER_NAME=fixture' 'PANEL_DB_PORT=5432' 'HOST_IP=127.0.0.1' >> .env

    # fixture 渲染不创建宿主机状态目录。
    : > scripts/state.txt

    bash scripts/init.sh
    if [[ -f config/generated.env ]]; then
      cp config/generated.env config/initial.env
      bash scripts/init.sh
      cmp config/initial.env config/generated.env
    fi

    docker compose --env-file .env config --format json > resolved.json

    # 渲染结果断言：回环端口、交付 profile、健康检查、env_file 插值与关键接线。
    jq -e '
      .services["skillhub-web"].ports == [
        {host_ip:"127.0.0.1", protocol:"tcp", published:"18982", target:80, mode:"ingress"}
      ] and
      .services["skillhub-server"].environment.SPRING_PROFILES_ACTIVE == "docker" and
      (.services["skillhub-server"].healthcheck.test | index("http://127.0.0.1:8080/actuator/health") != null) and
      (.services["skillhub-server"].environment.SKILLHUB_DOWNLOAD_ANON_COOKIE_SECRET | test("^[0-9a-f]{64}$")) and
      .services["skillhub-server"].environment.SPRING_DATA_REDIS_DATABASE == "4" and
      .services["skillhub-server"].environment.SKILLHUB_SECURITY_SCANNER_URL == "http://skill-scanner:8000" and
      .services["skillhub-server"].environment.SKILLHUB_HANDOVER_ENABLED == "true" and
      .services["skillhub-web"].environment.SKILLHUB_TRUST_FORWARDED_PROTO == "true" and
      .services["skillhub-web"].environment.SKILLHUB_API_UPSTREAM == "http://server:8080" and
      (.services["skillhub-web"].depends_on["skillhub-server"].condition == "service_healthy") and
      (.services["skillhub-github-sync"].environment.SKILLHUB_GITHUB_SYNC_JAVA_URL == "http://server:8080/internal/github-sync/v1") and
      (.services["skillhub-github-sync"].tmpfs | index("/var/lib/skillhub-github-sync:size=805306368,mode=1777") != null) and
      (.services["skillhub-server"].volumes[0].source == "/srv/persaas/state/1panel/fixture/skillhub-storage") and
      (.services["skillhub-server"].volumes[0].bind.create_host_path == false)
    ' resolved.json >/dev/null

    # Compose 引用的 ./config/ 文件必须真实存在。
    while IFS= read -r file; do
      [[ -f $file ]] || { echo "$app missing $file" >&2; exit 1; }
    done < <(jq -r '[.services[].env_file[]? | strings] | unique[]' docker-compose.yml)

    printf 'PASS %s %s\n' "$app" "$(basename "$PWD")"
  )
done
