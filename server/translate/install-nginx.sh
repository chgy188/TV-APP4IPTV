#!/usr/bin/env bash
# 自动把 /api/translate 反代配置插入到 nginx 实际生效的 server 块，带备份、nginx -t 校验、失败自动回滚。
# 用法：sudo bash install-nginx.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SNIPPET="$SCRIPT_DIR/nginx-translate.conf"

if [ "$(id -u)" -ne 0 ]; then
  echo "请用 sudo 运行：sudo bash $0" >&2
  exit 1
fi
if [ ! -f "$SNIPPET" ]; then
  echo "缺少 $SNIPPET" >&2
  exit 1
fi
if ! command -v python3 >/dev/null 2>&1; then
  echo "缺少 python3" >&2
  exit 1
fi

TMP_DUMP="$(mktemp)"
BAK_LIST="$(mktemp)"
trap 'rm -f "$TMP_DUMP" "$BAK_LIST"' EXIT

# 若 nginx 不在宿主机 PATH，看看是不是跑在 Docker 里
if ! command -v nginx >/dev/null 2>&1; then
  echo "宿主机未找到 nginx 命令。" >&2
  if command -v docker >/dev/null 2>&1 && docker ps --format '{{.Names}} ({{.Image}})' 2>/dev/null | grep -i nginx; then
    echo "检测到 Docker 里有 nginx 容器。请确认容器名后，把 nginx 配置目录挂载信息发我（docker inspect <容器>），或进容器内执行。" >&2
    docker ps --format '{{.Names}}  {{.Image}}  {{.Ports}}' >&2
  fi
  exit 1
fi

echo "=== 通过 nginx -T 读取实际生效配置 ==="
if ! nginx -T >"$TMP_DUMP" 2>&1; then
  echo "nginx -T 执行失败，输出如下：" >&2
  cat "$TMP_DUMP" >&2
  exit 1
fi

# python 插入配置；失败返回非 0 时不触发 set -e 直接退出，而是手动回滚
if SNIPPET="$SNIPPET" TMP_DUMP="$TMP_DUMP" BAK_LIST="$BAK_LIST" python3 - <<'PYEOF'
import os
import re
import shutil
import time
from pathlib import Path

snippet_lines = Path(os.environ["SNIPPET"]).read_text(encoding="utf-8").splitlines()
dump_lines = Path(os.environ["TMP_DUMP"]).read_text(encoding="utf-8", errors="replace").splitlines(keepends=True)

file_re = re.compile(r"^# configuration file (.+):$")
files: dict[str, list[str]] = {}
cur = None
for line in dump_lines:
    m = file_re.match(line.rstrip("\r\n"))
    if m:
        cur = m.group(1).strip()
        files.setdefault(cur, [])
    elif cur is not None:
        files[cur].append(line)

if not files:
    print("nginx -T 输出中没有 '# configuration file' 分段，原始输出前 30 行：")
    for l in dump_lines[:30]:
        print(l.rstrip())
    raise SystemExit(2)

print("nginx -T 加载的配置文件：")
for f in files:
    print("  -", f)

listen80_re = re.compile(r"\blisten\s+[^;]*\b80\b")
begin_marker = "# BEGIN subtitle translate"
end_marker = "# END subtitle translate"

bak_out = []
seen_real = set()

for fname, lines in files.items():
    path = Path(fname)
    if not path.exists() or not path.is_file():
        continue
    real_path = path.resolve()
    if real_path in seen_real:
        continue
    seen_real.add(real_path)

    raw = "".join(lines)
    if begin_marker in raw:
        continue

    # 去掉整行注释后再统计花括号深度
    blocks = []  # (insert_index, indent)
    gd = 0
    in_server = False
    server_entry_gd = 0
    server_has_80 = False
    insert_idx = None
    indent = "    "
    for i, line in enumerate(lines):
        code = line.split("#", 1)[0]
        delta = code.count("{") - code.count("}")
        if not in_server:
            if re.search(r"\bserver\s*\{", code):
                in_server = True
                server_entry_gd = gd
                server_has_80 = False
                indent = line[: len(line) - len(line.lstrip())] + "    "
                insert_idx = i + 1
                if listen80_re.search(code):
                    server_has_80 = True
                if delta < 0:
                    in_server = False
                elif delta == 0:
                    in_server = False
                gd += delta
                continue
        else:
            if listen80_re.search(code):
                server_has_80 = True
            gd += delta
            if gd <= server_entry_gd:
                if server_has_80 and insert_idx is not None:
                    blocks.append((insert_idx, indent))
                in_server = False
            continue
        gd += delta

    if not blocks:
        continue

    out = list(lines)
    for idx, ind in reversed(blocks):
        block_text = [f"{ind}{begin_marker} (managed by install-nginx.sh)\n"]
        for sl in snippet_lines:
            block_text.append((ind + sl + "\n") if sl.strip() else "\n")
        block_text.append(f"{ind}{end_marker}\n\n")
        out[idx:idx] = block_text

    backup = Path(str(real_path) + f".bak.{time.strftime('%Y%m%d%H%M%S')}")
    shutil.copy2(real_path, backup)
    real_path.write_text("".join(out), encoding="utf-8")
    bak_out.append(f"{backup}\t{real_path}")
    print(f"已插入 {len(blocks)} 个 server 块 -> {real_path}（备份：{backup.name}）")

Path(os.environ["BAK_LIST"]).write_text("\n".join(bak_out) + ("\n" if bak_out else ""), encoding="utf-8")

if not bak_out:
    print("未找到监听 80 端口的 server 块。请执行 sudo nginx -T | grep -n -E 'listen|server_name|server \\{' 把输出发我。")
    raise SystemExit(2)
PYEOF
then
  :
else
  echo "配置写入未完成（未做任何变更或已写入待校验）。"
  exit 1
fi

rollback() {
  echo "正在回滚 nginx 配置..." >&2
  while IFS=$'\t' read -r bak real; do
    if [ -n "$bak" ] && [ -f "$bak" ]; then
      cp "$bak" "$real"
      echo "  已还原 $real"
    fi
  done < "$BAK_LIST"
}

if nginx -t; then
  systemctl reload nginx
  echo "nginx 已重载，开始验证："
  echo -n "本机直连后端: "
  curl -sS --max-time 10 -X POST http://127.0.0.1:8765/api/translate \
    -H 'Content-Type: application/json' \
    -d '{"text":"Hello world","from":"en","to":"zh"}' || true
  echo
  echo -n "通过 nginx 访问: "
  curl -sS --max-time 15 -X POST http://127.0.0.1/api/translate \
    -H 'Content-Type: application/json' \
    -d '{"text":"Hello world","from":"en","to":"zh"}' || true
  echo
else
  rollback
  if nginx -t; then
    systemctl reload nginx
    echo "已回滚并恢复 nginx 正常服务。" >&2
  fi
  exit 1
fi
