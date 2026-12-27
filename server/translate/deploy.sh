#!/usr/bin/env bash
# 字幕翻译服务一键部署（支持非 root SFTP 上传到家目录后执行）。
#
# 用法（上传到 /home/ubuntu/subtitle-translate 为例）：
#   ssh ubuntu@144.24.81.84
#   cd ~/subtitle-translate
#   bash deploy.sh                 # 装在当前目录（推荐，无需 /opt 写权限）
#   sudo APP_DIR=/opt/subtitle-translate bash deploy.sh   # 可选：装到 /opt（目录不存在会自动建）
#
# 只有这些步骤会用 sudo：安装缺失的系统包、下载模型（若目录属主非当前用户）、写 systemd 单元并重启服务。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# 目标安装目录：默认就是脚本所在目录（SFTP 传哪装哪）
APP_DIR="${APP_DIR:-$SCRIPT_DIR}"

# 运行服务的用户：脚本以 sudo 运行则取 SUDO_USER（避免以 root 跑业务进程），否则取当前用户
if [ "$(id -u)" -eq 0 ]; then
  SERVICE_USER="${SUDO_USER:-ubuntu}"
  if ! id "$SERVICE_USER" >/dev/null 2>&1; then SERVICE_USER=root; fi
else
  SERVICE_USER="$(id -un)"
fi
echo "运行用户: $SERVICE_USER    安装目录: $APP_DIR"

# 0. 准备目录（目标目录不在当前用户名下时，仅创建/拷贝源码用 sudo）
if [ "$APP_DIR" != "$SCRIPT_DIR" ]; then
  sudo mkdir -p "$APP_DIR"
  sudo cp "$SCRIPT_DIR/translate_server.py" "$SCRIPT_DIR/translate.service" "$APP_DIR/"
fi

# 确保目录归属运行用户，后续创建 venv / 解压模型都不需要 sudo
sudo chown -R "$SERVICE_USER:$SERVICE_USER" "$APP_DIR"
cd "$APP_DIR"

SUDO=""
if [ "$(id -un)" != "$SERVICE_USER" ]; then
  SUDO="sudo -u $SERVICE_USER"
fi

# 1. 安装系统依赖（仅缺什么装什么）
# 注意：python3 -m venv --help 在缺 ensurepip 时也会返回 0，必须直接检测 import ensurepip
echo "[1/5] 检查 Python 与 venv"
PY=python3
if ! $PY -c "import ensurepip" >/dev/null 2>&1; then
  PY_VER_PKG="$($PY -c 'import sys; print(f"python{sys.version_info.major}.{sys.version_info.minor}-venv")')"
  echo "  缺少 ensurepip（$PY_VER_PKG），使用 sudo apt 安装"
  sudo env DEBIAN_FRONTEND=noninteractive apt-get update -y
  sudo env DEBIAN_FRONTEND=noninteractive apt-get install -y \
    python3-venv "$PY_VER_PKG" python3-pip curl || true
fi
command -v curl >/dev/null 2>&1 || { sudo apt-get update -y && sudo apt-get install -y curl; }

# 2. 创建 venv 并安装轻量依赖（ctranslate2 + sentencepiece，不拉 torch）
# 可重复执行：若 venv 与依赖已装好则直接跳过，不推倒重来
echo "[2/5] 创建虚拟环境并安装依赖"
if [ -x ./.venv/bin/python ] && $SUDO ./.venv/bin/python -c "import fastapi, uvicorn, ctranslate2, sentencepiece" >/dev/null 2>&1; then
  echo "  虚拟环境与依赖已就绪，跳过安装"
else
  $SUDO rm -rf "$APP_DIR/.venv"
  if $PY -c "import ensurepip" >/dev/null 2>&1; then
    $SUDO $PY -m venv .venv
  else
    echo "  ensurepip 仍不可用，使用 --without-pip + get-pip.py 兜底"
    $SUDO $PY -m venv --without-pip .venv
    curl -fsSL --max-time 120 -o /tmp/get-pip.py https://bootstrap.pypa.io/get-pip.py
    $SUDO ./.venv/bin/python /tmp/get-pip.py
    rm -f /tmp/get-pip.py
  fi
  $SUDO ./.venv/bin/python -m pip --version >/dev/null
  $SUDO ./.venv/bin/pip install --no-cache-dir --timeout 60 -U pip
  $SUDO ./.venv/bin/pip install --no-cache-dir --timeout 120 \
    "fastapi>=0.110" "uvicorn>=0.27" "ctranslate2>=4.0,<5" "sentencepiece>=0.2,<0.3"
fi

# 3. 准备模型（解压 Argos en_zh 模型包；优先用本地已上传的 .argosmodel）
echo "[3/5] 准备 en->zh 模型（约 70MB）"
MODEL_DIR="$APP_DIR/models/en_zh"
if [ -f "$MODEL_DIR/model/model.bin" ] && [ -f "$MODEL_DIR/sentencepiece.model" ]; then
  echo "  模型已存在，跳过下载"
else
  PKG_LOCAL="$APP_DIR/en_zh.argosmodel"
  if [ ! -f "$PKG_LOCAL" ]; then
    PKG_LOCAL="$SCRIPT_DIR/en_zh.argosmodel"
  fi
  TMP_PKG="$(mktemp -u /tmp/en_zh-XXXXXX.argosmodel)"
  if [ -f "$PKG_LOCAL" ]; then
    echo "  使用本地模型包: $PKG_LOCAL"
    sudo cp "$PKG_LOCAL" "$TMP_PKG"
    sudo chown "$SERVICE_USER" "$TMP_PKG"
  else
    echo "  下载模型包..."
    curl -fSL --retry 3 --max-time 600 -o "$TMP_PKG" \
      https://argos-net.com/v1/translate-en_zh-1_9.argosmodel
    chown "$SERVICE_USER" "$TMP_PKG" 2>/dev/null || sudo chown "$SERVICE_USER" "$TMP_PKG"
  fi
  $SUDO mkdir -p "$MODEL_DIR"
  # 用 env 传环境变量：$SUDO 为空时 `VAR=val` 不会被 bash 识别为赋值前缀
  $SUDO env TMP_PKG="$TMP_PKG" MODEL_DIR="$MODEL_DIR" ./.venv/bin/python - <<'PYEOF'
import os, shutil, zipfile
from pathlib import Path
tmp = os.environ["TMP_PKG"]
dst = Path(os.environ["MODEL_DIR"])
dst.mkdir(parents=True, exist_ok=True)
with zipfile.ZipFile(tmp) as z:
    root = z.namelist()[0].split("/")[0]  # 如 translate-en_zh-1_9
    for name in z.namelist():
        rel = name[len(root):].lstrip("/") if name.startswith(root + "/") else ""
        if rel in ("model/model.bin", "model/config.json", "model/shared_vocabulary.json",
                   "sentencepiece.model", "metadata.json"):
            target = dst / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            with z.open(name) as src, open(target, "wb") as out:
                shutil.copyfileobj(src, out)
print("extracted to", dst)
PYEOF
  rm -f "$TMP_PKG" 2>/dev/null || sudo rm -f "$TMP_PKG"
fi

# 4. 安装并启动 systemd 服务（按实际 APP_DIR / 用户生成单元）
echo "[4/5] 安装并启动 systemd 服务"
sed -e "s|@USER@|$SERVICE_USER|g" -e "s|@APP_DIR@|$APP_DIR|g" \
  translate.service | sudo tee /etc/systemd/system/translate.service >/dev/null
sudo systemctl daemon-reload
sudo systemctl enable translate >/dev/null 2>&1 || true
sudo systemctl restart translate
sleep 2

echo "服务状态："
sudo systemctl --no-pager --full status translate | head -12 || true

# 5. 本机接口验证
echo "[5/5] 本机接口测试"
curl -sS --max-time 5 http://127.0.0.1:8765/api/translate/health; echo
curl -sS --max-time 20 -X POST http://127.0.0.1:8765/api/translate \
  -H 'Content-Type: application/json' \
  -d '{"text":"Good morning, welcome to our program.","from":"en","to":"zh"}'; echo

cat <<EOF

本地服务已就绪。最后一步（把公网 /api/translate 转给它）任选一种：
  A) 自动（推荐）：sudo bash $APP_DIR/install-nginx.sh
  B) 手动：编辑 /etc/nginx/sites-available/ 下现有 server 块，
     粘贴 $APP_DIR/nginx-translate.conf 内容，然后 sudo nginx -t && sudo systemctl reload nginx

外网验证：curl -X POST http://144.24.81.84/api/translate -H 'Content-Type: application/json' -d '{"text":"Hello world","from":"en","to":"zh"}'
EOF
