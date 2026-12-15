@echo off
chcp 65001 >nul
echo ============================================================
echo   تحويل veritaderm.pt إلى veritaderm.onnx لتطبيق الأندرويد
echo ============================================================
echo.
if not exist "veritaderm.pt" (
    echo [خطأ] ضع ملف veritaderm.pt بجانب هذا المجلد أولاً ثم أعد التشغيل.
    pause
    exit /b 1
)
python -m pip show onnx >nul 2>&1
if errorlevel 1 (
    echo جاري تثبيت مكتبة onnx...
    python -m pip install onnx
)
python "%~dp0export_model.py" --weights "veritaderm.pt" --out "veritaderm.onnx" --imgsz 640 --opset 17 --no-simplify
echo.
pause
