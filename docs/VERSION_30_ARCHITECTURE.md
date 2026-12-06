# Surveying Pro — Version 30 Rebuild

## هدف
بازسازی مستقل هسته برنامه با حفظ گردش‌کارهای نقشه‌برداری و افزودن موتور هندسی تشخیص محدوده و HATCH. شاخه `version-30-rebuild` از `main` جدا شده تا نسخه فعلی دست‌نخورده بماند.

## اصول غیرقابل مذاکره
- هیچ قابلیت موجودی بدون جایگزین و آزمون رگرسیون حذف نشود.
- مختصات نقشه‌برداری با دقت Double نگهداری شوند؛ تبدیل به مختصات صفحه فقط در لایه نمایش انجام شود.
- خواندن فایل‌های بزرگ و پردازش هندسه خارج از UI thread باشد.
- ابزارهای ویرایش باید روی یک مدل داده مشترک کار کنند و Undo/Redo داشته باشند.
- HATCH از هندسه مرز مستقل باشد؛ مرزها برای مساحت، انتخاب ناحیه و سطح نیز قابل استفاده‌اند.
- کد یا الگوریتم برگرفته از پروژه ثالث فقط پس از بررسی مجوز و منشأ استفاده شود.

## معماری هدف
1. **domain/model**: Entityهای نوع‌دار (Point, Line, Arc, Circle, Polyline, Ellipse, Spline/NURBS, BlockReference, Hatch)، لایه‌ها، شناسه پایدار و مختصات Double.
2. **geometry/kernel**: فاصله و projection، تقاطع، محاسبه bulge، tessellation کنترل‌شده، tolerance و spatial index.
3. **topology/boundary**: ساخت گراف از قطعات، اتصال با Gap Tolerance، استخراج حلقه‌ها، تشخیص outer loop و island/hole، انتخاب با نقطه داخل.
4. **hatch**: solid/pattern، angle/scale/origin/spacing، clipping خطوط الگو به حلقه‌ها، islands و رنگ.
5. **io**: DXF streaming، ساختار DWG adapter مستقل (پس از تعیین parser و مجوز)، GSI import/export و ذخیره پروژه.
6. **interaction/tools**: انتخاب پنجره‌ای و مکث دوثانیه‌ای، Move/Copy/Align/Delete/Color/Dimension، Snap، Pan/Zoom، Undo/Redo.
7. **survey**: ارتباط USB-Serial/RS232، تنظیم baud، parser زنده GSI، GNSS/موقعیت گوشی و طراحی سطح/برش‌و‌خاک.
8. **render/ui**: نمایش CAD دوبعدی، cursor مستقل از انگشت، لایه‌ها و ابزارهای جمع‌شونده.

## قابلیت‌های موردنیاز نسخه ۳۰
- DXF و هندسه‌های پایه و پیچیده، مدیریت نقشه‌ها و فایل‌های بزرگ
- HATCH و تشخیص مرز با حلقه‌های بسته، حفره‌ها و جزیره‌ها
- MOVE/COPY/ALIGN با حفظ منطق دو-نقطه‌ای فعلی و بدون مقیاس‌دهی
- انتخاب گروهی، تغییر رنگ، حذف و Dimension
- توتال‌استیشن Sanding 750 RL از مسیر USB-C OTG/RS232/PL2303، GSI زنده و حفظ ID/Description؛ baud قابل انتخاب از جمله 9600 و 19200
- نمایش موقعیت GPS گوشی، بدون ادعای RTK
- تعریف سطح از A/B با XYZ، شیب طولی، شیب عرضی، عرض چپ/راست و گزارش cut/fill
- Undo/Redo، چند نقشه، New Drawing، Paste at cursor و Paste at original coordinates

## مراحل و دروازه‌های پذیرش
- **30.0 foundation**: مدل Entity و تست‌های هندسی پایه؛ برنامه باید build شود.
- **30.1 topology**: حلقه‌ها، گپ، self-intersection، islands/holes و انتخاب نقطه‌ای.
- **30.2 hatch**: solid/pattern و clipping دقیق درون مرز.
- **30.3 CAD tools**: اتصال به render، selection، edit، Undo/Redo و regression برای Align.
- **30.4 survey IO**: GSI و USB serial، سپس GPS و surface.
- **30.5 release candidate**: تست فایل بزرگ، تست‌های واقعی DXF/GSI و ساخت APK.

## وضعیت شروع
مخزن فعلی در شاخه main یک پایه کوچک DXF viewer است؛ بنابراین این شاخه، بازسازی مستقل را آغاز می‌کند و ادعا نمی‌کند که همه قابلیت‌های نسخه‌های قبلی در سورس main موجودند. هر مرحله باید با build و آزمون واقعی تأیید شود.
