#!/usr/bin/env bash
# 一键端到端验证：默认访问 http://127.0.0.1:8080
# 用法：先启动服务（docker compose up --build 或 mvn spring-boot:run），再执行 ./verify.sh
# 依次验证：派工/开炉基线 64 断言 + 厚度有限返工 70 断言。
set -euo pipefail
cd "$(dirname "$0")"
export FAB_BASE="${FAB_BASE:-http://127.0.0.1:8080}"

PY="${PYTHON:-python3}"
if ! "$PY" -c 'import sys' >/dev/null 2>&1; then
  PY="/opt/python-3.12/bin/python3"
fi

for i in $(seq 1 40); do
  if curl -fsS -m 2 -X POST "$FAB_BASE/api/auth/login" \
      -H 'Content-Type: application/json' \
      -d '{"username":"admin","password":"admin123"}' >/dev/null 2>&1; then
    echo "服务可用：$FAB_BASE"
    break
  fi
  echo "等待服务启动... ($i/40)"
  sleep 2
done

echo "============================================================"
echo "[1/2] 派工/开炉执行基线 e2e-verify.py"
echo "============================================================"
"$PY" e2e-verify.py "$@"

echo "============================================================"
echo "[2/2] 厚度有限返工 rework-verify.py"
echo "============================================================"
"$PY" rework-verify.py
