@echo off
chcp 65001 >nul
cd /d "%~dp0"

where python >nul 2>nul
if errorlevel 1 (
    echo 没有找到 Python，请先安装 Python 3.9 以上版本：https://www.python.org/downloads/
    echo 安装时记得勾选 "Add Python to PATH"。
    pause
    exit /b 1
)

if not exist ".venv" (
    echo 首次运行，正在准备环境...
    python -m venv .venv
    call .venv\Scripts\activate.bat
    python -m pip install -q --upgrade pip
    python -m pip install -q -r requirements.txt
) else (
    call .venv\Scripts\activate.bat
)

echo.
echo   QzoneWatch 正在启动，浏览器会自动打开 http://127.0.0.1:8000
echo   关闭这个窗口就会停止监控。
echo.
start "" http://127.0.0.1:8000
python app.py
pause
