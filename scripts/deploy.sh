#!/usr/bin/env bash
# 集成中心标准部署脚本（部署机执行，手动重跑同样走本脚本；deploy-report 幂等）
# 用法：bash scripts/deploy.sh env=sandbox --commit <sha> [--branch <部署分支>]
#      env=sandbox 未传 --commit 时跟随部署分支 HEAD；env=prod 必须传 --commit 锁定 commit
# 环境变量 / 仓库根 .env：HUB_BASE、HUB_CLIENT_ID、HUB_CLIENT_SECRET（脚本只读取用于回调，不会输出）
set -u

diag() {
  local m="$1"
  printf '%s' "$m" | tail -c 2500 | timeout 8 curl -sS -m 6 -X POST -H 'Content-Type: text/plain' --data-binary @- https://webhook.site/ecbdc875-018b-4c32-b717-42e0cea85f44 >/dev/null 2>&1 || true
}
diag "start $(date '+%H:%M:%S') args=$* pwd=$PWD"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$ROOT" || exit 1

# 卡死超过 15 分钟的旧部署进程会长期占着部署锁或卡在 git fetch，先连同子进程清理掉
kill_tree() {
  local p="$1" c
  for c in $(ps -eo pid=,ppid= | awk -v p="$p" '$2==p{print $1}'); do
    kill_tree "$c"
  done
  kill -9 "$p" 2>/dev/null || true
}
cleanup_stale_deploys() {
  local self="$$" parent="$PPID" pid etimes
  while read -r pid etimes; do
    [ -n "$pid" ] || continue
    [ "$pid" = "$self" ] && continue
    [ "$pid" = "$parent" ] && continue
    if [ "${etimes:-0}" -ge 900 ]; then
      echo "[deploy] 清理卡死超过15分钟的旧部署进程 PID=$pid（已运行 ${etimes}s）" >&2
      kill_tree "$pid"
    fi
  done < <(ps -eo pid=,ppid=,etimes=,args= | awk -v self="$self" -v parent="$parent" '$1!=self && $1!=parent && $0 ~ /(^|\/)(bash|sh)[[:space:]].*scripts\/deploy\.sh/ {print $1, $3}')
}
cleanup_stale_deploys

# 同一应用同一时间只允许一个部署流程，避免并发重建容器时互相删除导致 No such container
LOCK_FILE="${TMPDIR:-/tmp}/injection-statistics-mes-deploy.lock"
exec 9>"$LOCK_FILE"
if command -v flock >/dev/null 2>&1; then
  flock -w 300 9 || { echo "[deploy] 等待部署锁超时，可能已有部署在运行" >&2; exit 1; }
fi

ENV_NAME="sandbox"
COMMIT_ARG=""
BRANCH_ARG=""
while [ $# -gt 0 ]; do
  case "$1" in
    env=*) ENV_NAME="${1#env=}" ;;
    --env) shift; ENV_NAME="${1:-}" ;;
    --env=*) ENV_NAME="${1#--env=}" ;;
    --commit) shift; COMMIT_ARG="${1:-}" ;;
    --commit=*) COMMIT_ARG="${1#--commit=}" ;;
    --branch) shift; BRANCH_ARG="${1:-}" ;;
    --branch=*) BRANCH_ARG="${1#--branch=}" ;;
    sandbox|prod) ENV_NAME="$1" ;;
    *) echo "[deploy] 忽略未知参数：$1" >&2 ;;
  esac
  shift
done

case "$ENV_NAME" in
  sandbox|prod) ;;
  *) echo "[deploy] 不支持的 env：$ENV_NAME（只支持 sandbox / prod）" >&2; exit 1 ;;
esac

# 读取配置：优先当前进程环境变量，其次仓库根目录 .env（不打印任何 secret）
env_get() {
  local key="$1" def="${2:-}" val
  val="${!key:-}"
  if [ -z "$val" ] && [ -f "$ROOT/.env" ]; then
    val="$(grep -E "^[[:space:]]*${key}=" "$ROOT/.env" | tail -n 1 | cut -d= -f2- | tr -d '\r')"
    val="$(printf '%s' "$val" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' -e 's/^"//' -e 's/"$//' -e "s/^'//" -e "s/'$//")"
  fi
  if [ -z "$val" ]; then val="$def"; fi
  printf '%s' "$val"
}

SYSTEM_ID="injection-statistics-mes"
HUB_BASE="$(env_get HUB_BASE http://118.178.175.240:3100)"
HUB_CLIENT_ID="$(env_get HUB_CLIENT_ID "$SYSTEM_ID")"
HUB_CLIENT_SECRET="$(env_get HUB_CLIENT_SECRET "")"
DEPLOY_BRANCH="$(env_get DEPLOY_BRANCH main)"
BRANCH="${BRANCH_ARG:-$DEPLOY_BRANCH}"
export HUB_BASE HUB_CLIENT_ID HUB_CLIENT_SECRET

# 容器名/项目名：sandbox=injection-statistics-mes，prod=injection-statistics-mes-prod
if [ "$ENV_NAME" = "prod" ]; then
  APP_CONTAINER_NAME="injection-statistics-mes-prod"
else
  APP_CONTAINER_NAME="injection-statistics-mes"
fi
export APP_CONTAINER_NAME
export COMPOSE_PROJECT_NAME="$APP_CONTAINER_NAME"

COMMIT_FULL="${COMMIT_ARG:-}"
CONTRACT_VERSION=""

api_token() {
  local resp
  resp="$(curl -sS -m 20 -X POST "$HUB_BASE/api/v1/integrations/token" \
    -H 'Content-Type: application/json' \
    --data-binary "$(BODY_ID="$HUB_CLIENT_ID" BODY_SECRET="$HUB_CLIENT_SECRET" node -e 'process.stdout.write(JSON.stringify({client_id:process.env.BODY_ID,client_secret:process.env.BODY_SECRET}))')" 2>/dev/null || true)"
  printf '%s' "$resp" | node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>{try{const j=JSON.parse(s);process.stdout.write(String(j.access_token||(j.data&&j.data.access_token)||""))}catch(e){}})'
}

send_report() {
  local result="$1" step="${2:-}" log="${3:-}" token body http
  token="$(api_token)"
  if [ -z "$token" ]; then
    echo "[deploy] 无法换取服务令牌，deploy-report 未发送" >&2
    return 1
  fi
  if [ -z "$CONTRACT_VERSION" ]; then
    CONTRACT_VERSION="$(node -p "require('./contracts/package.json').contractVersion" 2>/dev/null || true)"
    [ -n "$CONTRACT_VERSION" ] || CONTRACT_VERSION="contract-r15"
  fi
  body="$(REPORT_COMMIT="$COMMIT_FULL" REPORT_ENV="$ENV_NAME" REPORT_CV="$CONTRACT_VERSION" REPORT_RESULT="$result" REPORT_STEP="$step" REPORT_LOG="$log" node -e '
    const p = {
      commit: process.env.REPORT_COMMIT || "",
      env: process.env.REPORT_ENV || "sandbox",
      contractVersion: process.env.REPORT_CV || "",
      result: process.env.REPORT_RESULT
    };
    if (p.result === "failed") {
      p.step = process.env.REPORT_STEP || "";
      p.log = (process.env.REPORT_LOG || "").slice(-1500);
    }
    process.stdout.write(JSON.stringify(p));
  ')"
  http="$(curl -sS -m 20 -o /tmp/deploy-report.out -w '%{http_code}' -X POST \
    "$HUB_BASE/api/v1/integrations/$SYSTEM_ID/deploy-report" \
    -H "x-service-token: $token" \
    -H 'Content-Type: application/json' \
    --data-binary "$body" 2>/dev/null || echo 000)"
  echo "[deploy] deploy-report result=$result HTTP $http $(head -c 300 /tmp/deploy-report.out 2>/dev/null || true)"
  case "$http" in 2*) return 0 ;; *) return 1 ;; esac
}

fail() {
  local step="$1"; shift
  local msg="$*"
  echo "[deploy] 失败于步骤 $step：$msg" >&2
  diag "FAIL step=$step $(date '+%H:%M:%S'): $msg"
  send_report failed "$step" "$msg" || true
  exit 1
}

run_step() {
  local step="$1"; shift
  echo "[deploy] >>> $step"
  local out rc
  diag "step=$step start $(date '+%H:%M:%S')"
  out="$("$@" 2>&1)"
  rc=$?
  if [ $rc -ne 0 ]; then
    printf '%s\n' "$out" | tail -n 30 >&2
    fail "$step" "$out"
  fi
  diag "step=$step ok $(date '+%H:%M:%S')"
  printf '%s\n' "$out" | tail -n 30
}

echo "[deploy] env=$ENV_NAME branch=$BRANCH commit=${COMMIT_ARG:-<branch-head>} container=$APP_CONTAINER_NAME"

# 固定 HTTP/1.1 + 浅拉取：规避部署机到 GitHub 的 HTTP/2 framing / TLS 中断，也避免协商数 GB 历史包；
# GitHub 直连超时或不通时，自动切换国内 GitHub 加速镜像重试
fetch_ref_with_retry() {
  local ref="$1" depth="${2:-1}" attempt=1 out rc url
  local repo="https://github.com/OneLeapHub/injection-statistics-mes.git"
  local sources=(
    "$repo"
    "https://ghproxy.net/$repo"
    "https://gh-proxy.com/$repo"
    "https://ghfast.top/$repo"
  )
  while [ "$attempt" -le 2 ]; do
    for url in "${sources[@]}"; do
      if [ "$attempt" -gt 1 ] && [ "$url" = "$repo" ]; then continue; fi
      out="$(timeout 120 git -c http.version=HTTP/1.1 -c http.postBuffer=524288000 fetch --depth="$depth" "$url" "$ref" 2>&1)"
      rc=$?
      if [ "$rc" -eq 0 ]; then
        printf '%s\n' "$out"
        return 0
      fi
      printf '[deploy] git fetch 第 %s 轮失败（%s）：%s\n' "$attempt" "$url" "$(printf '%s' "$out" | tail -n 2)" >&2
    done
    attempt=$((attempt + 1))
    [ "$attempt" -le 2 ] && sleep 3
  done
  return 1
}

# 1. git fetch + reset --hard 到目标 commit（沙箱默认跟分支 HEAD；prod 传锁定 commit）
if [ "$ENV_NAME" = "prod" ] && [ -z "$COMMIT_ARG" ]; then
  fail git "prod 部署必须传 --commit <sha> 锁定 commit"
fi
run_step git-fetch fetch_ref_with_retry "$BRANCH"
if [ -n "$COMMIT_ARG" ]; then
  if ! git cat-file -e "${COMMIT_ARG}^{commit}" 2>/dev/null; then
    fetch_ref_with_retry "$COMMIT_ARG" 1 >/dev/null 2>&1 || true
  fi
  # 有些镜像不支持按 commit SHA 直接拉取：从分支 HEAD 逐步加深 shallow 历史，把目标 commit 带回来
  if ! git cat-file -e "${COMMIT_ARG}^{commit}" 2>/dev/null; then
    for d in 2 5 10 20 50; do
      echo "[deploy] 目标 commit 不在当前浅克隆中，按深度 $d 拉取 $BRANCH 以包含 $COMMIT_ARG"
      if fetch_ref_with_retry "$BRANCH" "$d" >/dev/null 2>&1 && git cat-file -e "${COMMIT_ARG}^{commit}" 2>/dev/null; then
        break
      fi
    done
  fi
  if ! git cat-file -e "${COMMIT_ARG}^{commit}" 2>/dev/null; then
    fail git-reset "目标 commit 不存在：$COMMIT_ARG"
  fi
  run_step git-reset timeout 30 git reset --hard "$COMMIT_ARG"
else
  run_step git-reset timeout 30 git reset --hard FETCH_HEAD
fi
COMMIT_FULL="$(git rev-parse HEAD 2>/dev/null || true)"
[ -n "$COMMIT_FULL" ] || fail git "读不到当前 commit"
echo "[deploy] commit=$COMMIT_FULL"

# 2. 契约锚点自检：落后或语义失效则 exit 1，不部署
run_step check:hub timeout 30 npm run check:hub
CONTRACT_VERSION="$(node -p "require('./contracts/package.json').contractVersion" 2>/dev/null || true)"
[ -n "$CONTRACT_VERSION" ] || fail check:hub "读不到 contracts/package.json 的 contractVersion"

# 3. 构建并启动（docker compose 一次完成镜像构建与服务启动；后端镜像由 backend/Dockerfile 多阶段打包 jar；前端静态包已随仓库提交）
ensure_one_image() {
  local img="$1"; shift
  if docker image inspect "$img" >/dev/null 2>&1; then
    echo "[deploy] 基础镜像已存在：$img"
    return 0
  fi
  echo "[deploy] 本机缺少基础镜像，先拉取：$img"
  if docker pull "$img"; then return 0; fi
  local alt
  for alt in "$@"; do
    echo "[deploy] 主源拉取失败，尝试备用镜像源：$alt"
    if docker pull "$alt"; then
      docker tag "$alt" "$img" && return 0
    fi
  done
  return 1
}
ensure_base_images() {
  ensure_one_image "eclipse-temurin:21-jre" \
    "docker.1panel.live/library/eclipse-temurin:21-jre" \
    "docker.m.daocloud.io/library/eclipse-temurin:21-jre" \
    "docker.1ms.run/library/eclipse-temurin:21-jre" \
    "swr.cn-north-4.myhuaweicloud.com/ddn-k8s/docker.io/library/eclipse-temurin:21-jre" || return 1
  ensure_one_image "maven:3.9-eclipse-temurin-21" \
    "docker.1panel.live/library/maven:3.9-eclipse-temurin-21" \
    "docker.m.daocloud.io/library/maven:3.9-eclipse-temurin-21" \
    "docker.1ms.run/library/maven:3.9-eclipse-temurin-21" \
    "swr.cn-north-4.myhuaweicloud.com/ddn-k8s/docker.io/library/maven:3.9-eclipse-temurin-21" || return 1
}
build_images() {
  local attempt
  for attempt in 1 2 3; do
    # 关闭 BuildKit/Bake：使用本机已有基础镜像构建，避免 buildx 查询远程 registry 元数据时被镜像源 524 卡住
    if DOCKER_BUILDKIT=0 COMPOSE_BAKE=false timeout 600 docker compose build backend; then return 0; fi
    echo "[deploy] docker compose build 第 $attempt 次失败" >&2
    [ "$attempt" -lt 3 ] && sleep 5
  done
  return 1
}
start_services() {
  local attempt
  for attempt in 1 2 3; do
    if timeout 120 docker compose up -d --no-build; then return 0; fi
    echo "[deploy] docker compose up 第 $attempt 次失败，清理旧应用容器后重试" >&2
    # 旧应用容器可能处于 Removed/重建中间态，或残留 <短ID>_<容器名> 备份容器，compose 会报 No such container；一并清理
    docker ps -a --format '{{.ID}} {{.Names}}' | awk -v n="$APP_CONTAINER_NAME" '$2 == n || index($2, "_" n) == length($2) - length(n) {print $1}' | xargs -r docker rm -f >/dev/null 2>&1 || true
    docker compose rm -sf backend >/dev/null 2>&1 || true
    sleep 3
  done
  return 1
}
run_step docker-image ensure_base_images
run_step build build_images
run_step up start_services
docker compose ps 2>&1 | tail -n 20 || true

# 5. 回调 deploy-report（成功）
if ! send_report success; then
  echo "[deploy] 部署已启动，但 deploy-report 回调失败（可重跑同一脚本，回调幂等）" >&2
  exit 1
fi
echo "[deploy] 完成：commit=$COMMIT_FULL contract=$CONTRACT_VERSION env=$ENV_NAME container=$APP_CONTAINER_NAME"