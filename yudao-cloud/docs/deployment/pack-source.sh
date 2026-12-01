#!/usr/bin/env bash
# 打包发布提交的项目源码，同时带上当前这套安装文档与公开模板。
set -euo pipefail
umask 077
src=${1:?第一个参数为含前后端目录的项目根目录}
archive=${2:?第二个参数为新的压缩包绝对路径}
[[ "$archive" = /* && ! -e "$archive" ]] || { echo '请指定尚不存在的绝对文件路径'; exit 1; }
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
for repo in yudao-cloud yudao-ui-admin-vben; do
  git_root=$(git -C "$src/$repo" rev-parse --show-toplevel)
  prefix=$(git -C "$src/$repo" rev-parse --show-prefix)
  tree=HEAD
  if [[ -n "$prefix" ]]; then tree="HEAD:${prefix%/}"; fi
  paths=(.)
  if [[ "$repo" = yudao-cloud ]]; then
    paths+=(':(exclude)config/application-local.yaml'
            ':(exclude,glob)**/src/main/resources/application-local.yaml'
            ':(exclude,glob)**/src/main/resources/application-dev.yaml')
  fi
  git -C "$git_root" archive --prefix="$repo/" "$tree" -- "${paths[@]}" | tar -xf - -C "$stage"
  printf '%s %s\n' "$repo" "$(git -C "$src/$repo" rev-parse HEAD)"
done
test -s "$stage/yudao-cloud/pom.xml"
test -s "$stage/yudao-cloud/sql/postgresql/datahub-center.sql"
test -s "$stage/yudao-ui-admin-vben/pnpm-lock.yaml"
manual=yudao-cloud/docs/deployment
mkdir -p "$stage/$manual"/{docker,ds}
# 只叠加手册及其模板，现场配置、连接绑定、证书和镜像留在各自部署环境。
cd "$src/$manual"
for f in *.md *.py *.sh docker/*.yaml docker/*.sh docker/*.conf docker/*.Dockerfile \
         ds/Dockerfile ds/*.yaml ds/*.sh ds/*.py; do
  [[ -f "$f" ]] && cp -p "$f" "$stage/$manual/$f"
done
test -f "$stage/$manual/prepare-platform.py"
test -f "$stage/$manual/docker/compose.yaml"
tar -czf "$stage/package.tar.gz" -C "$stage" yudao-cloud yudao-ui-admin-vben
cp "$stage/package.tar.gz" "$archive"
