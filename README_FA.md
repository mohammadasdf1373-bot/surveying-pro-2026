# Surveying Pro — نسخه آزمایشی 0.1

این پروژه یک نمونه اولیه اندروید برای دریافت رکوردهای GSI از توتال‌استیشن از طریق USB-OTG و مبدل USB به RS232 است.

## امکانات فعلی
- شناسایی مبدل‌های USB Serial با کتابخانه usb-serial-for-android
- دریافت متن سریال
- تشخیص رکوردهای GSI و استخراج Wordهای 81، 82 و 83
- نمایش نقاط معتبر روی صفحه و اتصال ترتیبی آن‌ها
- خروجی CSV و DXF ساده

## ساخت
پروژه را با Android Studio باز کنید و اجازه دهید Gradle همگام‌سازی شود. سپس از منوی Build گزینه Build APK(s) را بزنید.
خروجی معمولاً در `app/build/outputs/apk/debug/app-debug.apk` قرار می‌گیرد.

## نکات مهم پیش از استفاده میدانی
1. تنظیم سریال فعلی در کد 9600، 8 data bits، no parity، 1 stop bit است. اگر ترمینال قبلی با تنظیم دیگری کار کرده، همان مقدار را وارد کد کنید.
2. مقیاس کلمات مختصات و فاصله در این نسخه بر اساس نمونه ارسالی فرض شده است: 81/82/83/31 تقسیم بر 1000 و 21/22 تقسیم بر 1,000,000. این فرض باید با یک نقطه معلوم کنترل شود.
3. خروجی DXF در این نسخه نقاط و برچسب‌ها و یک پلی‌لاین باز بر اساس ترتیب برداشت می‌سازد؛ هنوز ابزار انتخاب عوارض، حذف نقطه، تنظیم ارتفاع متن و مدیریت چند لایه اضافه نشده است.
4. رکوردهایی که یکی از E/N/H را نداشته باشند یا مختصاتشان صفر باشد، به‌عنوان نقطه ثبت نمی‌شوند.
5. این نسخه نمونه اولیه است، نه نرم‌افزار نهایی تأییدشده برای برداشت ثبتی/اجرایی. قبل از استفاده کاری، مختصات خروجی را با داده کنترل‌شده در نرم‌افزار نقشه‌برداری مقایسه کنید.

## تنظیم ارتباط
در صورت نیاز در `MainActivity.kt` خط `setParameters(9600,8,...)` را مطابق Baud Rate واقعی دستگاه تغییر دهید.


## HATCH engine upgrade
- Multiple DXF HATCH definition lines (group 78 / 53 / 43-49) are retained and rendered.
- Pattern base, offset, rotation, scale and dash arrays are interpreted in WCS.
- Ellipse and spline boundary edges are sampled instead of discarded.
- Pattern generation is viewport-limited and bounded by line, segment and work caps.
