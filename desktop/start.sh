#!/bin/bash
cd "$(dirname "$0")" || exit 1

if ! command -v python3 >/dev/null 2>&1; then
  echo "没有找到 python3，请先安装 Python 3.9 以上版本。"
  exit 1
fi

if [ ! -d ".venv" ]; then
  echo "首次运行，正在准备环境..."
  python3 -m venv .venv
  ./.venv/bin/pip install -q --upgrade pip
  ./.venv/bin/pip install -q -r requirements.txt
fi

echo ""
echo "  QzoneWatch 启动中： http://127.0.0.1:8000"
echo "  按 Ctrl+C 停止监控"
echo ""

# 尽量自动打开浏览器
if command -v open >/dev/null 2>&1; then
  (sleep 1.5; open "http://127.0.0.1:8000") &
elif command -v xdg-open >/dev/null 2>&1; then
  (sleep 1.5; xdg-open "http://127.0.0.1:8000") &
fi

exec ./.venv/bin/python app.py
