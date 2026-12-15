# تطبيق أندرويد — نظام فحص اليدين والتعقيم الذكي (Kotlin)

بديل كامل ومستقل لواجهة اللابتوب (`hand_inspection_app.py`) يعمل على أندرويد **بدون إنترنت** ويتصل مباشرة بكاميرا `ESP32-CAM` (`HandInspection_CAM` · `192.168.4.1`).

## المزايا
- **المرحلة 1 (كشف الأمراض الجلدية):** تشغيل نموذج `YOLOv11m` (`veritaderm.onnx`) عبر **ONNX Runtime** للفئات الـ 8 مع تنبيه بصري وصوتي (فحص حي أو لقطة واحدة).
- **المرحلة 2 (قياس التعقيم بالـ UV):** خوارزمية `uv_snapshot.py` كاملة بلغة Kotlin (فصل اليد + قناع التوهج + معايرة `HSV` حية + عتبة `80%`) دون الحاجة لحزمة OpenCV.
- **اتصال ESP32-CAM:** بث `MJPEG` مباشر، تبديل تلقائي أو يدوي بين الضوء الأبيض و`UV` والإطفاء، تغيير الدقة (`QVGA/VGA/SVGA`)، وربط تلقائي بشبكة الواي فاي بدون إنترنت.
- **اختبار سريع وحفظ التقارير:** زر «فحص صورة» لتجربة التطبيق من صور الهاتف قبل تشغيل الكاميرا، وحفظ/مشاركة الصور وتقارير `JSON`.

## خطوات تجميع ملف الـ APK مجاناً عبر GitHub Actions

### 1) رفع المشروع إلى GitHub
1. أنشئ حساباً على [github.com](https://github.com) واضغط **New repository** (يمكنك اختيار **Public** لدقائق غير محدودة، أو **Private**).
2. فكّ ضغط ملف `HandInspectionAndroid.zip`.
3. **الطريقة الأسهل (عبر المتصفح):** اضغط **uploading an existing file** داخل المستودع الجديد، ثم اسحب **جميع محتويات** مجلد `HandInspectionAndroid` (تأكد من وجود مجلد `.github` ضمنها) واضغط **Commit changes**.
   - **أو عبر Git من الطرفية داخل المجلد:**
     ```bash
     git init
     git add .
     git commit -m "Initial Android project"
     git branch -M main
     git remote add origin https://github.com/USERNAME/REPO.git
     git push -u origin main
     ```

### 2) تنزيل ملف الـ APK الجاهز
1. افتح تبويب **Actions** داخل المستودع على GitHub.
2. ستجد مهمة **Build Android APK** تعمل تلقائياً (تستغرق عادةً 3–5 دقائق).
3. بعد ظهور علامة الصح الخضراء، افتح المهمة وانزل إلى قسم **Artifacts** واضغط على **HandInspection-APK** لتنزيل `HandInspection-debug.apk`.
4. انقل الملف لهاتفك وثبّته (مع السماح بالتثبيت من مصادر غير معروفة).

### 3) تجهيز نموذج الذكاء الاصطناعي (مرة واحدة)
1. ضع ملف `veritaderm.pt` داخل مجلد `HandInspectionAndroid` على اللابتوب.
2. شغّل `scripts/export_model.bat` (أو نفّذ `python scripts/export_model.py --weights veritaderm.pt --out veritaderm.onnx --no-simplify`).
3. انسخ ملف `veritaderm.onnx` الناتج إلى هاتفك.
4. افتح التطبيق واضغط **استيراد نموذج veritaderm.onnx من الهاتف** (سيُحفظ داخل التطبيق ولن تحتاج لاستيراده مجدداً).

> **بديل اختياري لدمج النموذج داخل الـ APK نفسه:** ارفع `veritaderm.pt` إلى **GitHub Releases** في مستودعك، ثم من تبويب **Actions → Build Android APK → Run workflow** الصق رابط التنزيل المباشر في خانة `model_url`؛ سيحوّل GitHub النموذج ويدمجه تلقائياً داخل الـ APK.
