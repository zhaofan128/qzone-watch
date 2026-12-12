#!/bin/bash
cd "$(dirname "$0")" || exit 1

if ! command -v python3 >/dev/null 2>&1; then
  echo "没有找到 python3，请先安装 Python 3.9 以上版本。"
  exit 1
fi

# 依赖是可选的：装了 flask/requests 就用，没装走标准库回退。
# 所以这里尽力装，装不上也不阻塞启动。
if command -v pip3 >/dev/null 2>&1; then
  pip3 install -q -r requirements.txt 2>/dev/null || true
elif python3 -m pip --version >/dev/null 2>&1; then
  python3 -m pip install -q -r requirements.txt 2>/dev/null || true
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

exec python3 app.py
