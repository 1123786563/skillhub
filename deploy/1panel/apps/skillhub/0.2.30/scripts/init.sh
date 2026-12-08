#!/usr/bin/env bash
set -euo pipefail
umask 077

mkdir -p config
generated=config/generated.env
if [[ -s scripts/keys.tsv && ( ! -s $generated || $(head -n1 "$generated") == "# placeholder"* ) ]]; then
  temporary=$(mktemp config/.generated.XXXXXX)
  trap 'rm -f "$temporary"' EXIT
  while IFS=$'\t' read -r key size; do
    case "$size" in
      *:base64) value=$(openssl rand -base64 "${size%:*}") ;;
      *) value=$(openssl rand -hex "$size") ;;
    esac
    printf '%s=${%s:-%s}\n' "$key" "$key" "$value"
  done < scripts/keys.tsv > "$temporary"
  if ! ln -f "$temporary" "$generated"; then
    [[ -s $generated && $(head -n1 "$generated") != "# placeholder"* ]]
  fi
fi

if [[ -s scripts/state.txt ]]; then
  name=$(docker compose config --environment | awk -F= '$1 == "CONTAINER_NAME" {print $2}')
  [[ $name =~ ^[a-zA-Z0-9][a-zA-Z0-9_.-]*$ ]]
  while IFS= read -r directory; do
    [[ $directory =~ ^[a-zA-Z0-9][a-zA-Z0-9_.-]*$ ]]
    target="/srv/persaas/state/1panel/$name/$directory"
    if [[ ! -d $target ]]; then
      case "$directory" in
        skillhub-storage) install -d -m 0750 -o 100 -g 101 "$target" ;;
        *) install -d -m 0750 "$target" ;;
      esac
    fi
  done < scripts/state.txt
fi
