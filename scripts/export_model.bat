@echo off
chcp 65001 >nul
cd /d "%~dp0.."
set "WEIGHTS="
if exist "veritaderm.pt" set "WEIGHTS=veritaderm.pt"
if not defined WEIGHTS if exist "scripts\veritaderm.pt" set "WEIGHTS=scripts\veritaderm.pt"
if not defined WEIGHTS (
    echo [خطأ] ضع ملف veritaderm.pt داخل مجلد HandInspectionAndroid (أو داخل scripts) ثم أعد التشغيل.
    pause
    exit /b 1
)
python -m pip show onnx >nul 2>&1
if errorlevel 1 (
    echo جاري تثبيت مكتبة onnx...
    python -m pip install onnx
)
python "scripts\export_model.py" --weights "%WEIGHTS%" --out "veritaderm.onnx" --imgsz 640 --opset 17 --no-simplify
echo.
pause
