package com.surveyingpro;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * uCAD-integrated LINE / POLELINE / AREA measurement controller.
 * All stored vertices are drawing-world coordinates; screen pixels are used
 * only for rendering and are converted through the native camera transform.
 * This view never calls or mutates the native CAD drawing engine.
 */
public final class IndependentMeasureOverlayView extends View {
    public interface Camera {
        double[] screenToWorld(float x, float y);
        float[] worldToScreen(double x, double y);
        String distanceUnitSuffix();
    }

    public interface Listener {
        void onStatus(String message);
    }

    private static final int MODE_IDLE = 0;
    private static final int MODE_LINE = 1;
    private static final int MODE_POLELINE = 2;
    private static final int MODE_AREA = 3;

    private static final class WorldPoint {
        final double x, y;
        WorldPoint(double x, double y) { this.x = x; this.y = y; }
    }

    private static final class Measurement {
        final List<WorldPoint> points;
        final int mode;
        Measurement(List<WorldPoint> points, int mode) {
            this.points = new ArrayList<>(points);
            this.mode = mode;
        }
    }

    private final Camera camera;
    private final Listener listener;
    private final List<Measurement> completed = new ArrayList<>();
    private final List<WorldPoint> current = new ArrayList<>();
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pointPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint areaFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int mode = MODE_IDLE;
    private WorldPoint preview;
    private boolean pointerDown;
    private boolean movedBeyondSlop;
    private boolean multiTouchBlocked;
    private float downX, downY;
    private final int touchSlop;

    public IndependentMeasureOverlayView(Context context, Camera camera, Listener listener) {
        super(context);
        this.camera = camera;
        this.listener = listener;
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setLayerType(View.LAYER_TYPE_HARDWARE, null);
        setWillNotDraw(false);
        setClickable(false);
        linePaint.setColor(0xFFFFC247);
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(dp(2.2f));
        linePaint.setStrokeCap(Paint.Cap.ROUND);
        linePaint.setStrokeJoin(Paint.Join.ROUND);
        pointPaint.setColor(0xFF35E6C2);
        pointPaint.setStyle(Paint.Style.FILL);
        textPaint.setColor(0xFFFFFFFF);
        textPaint.setTextSize(dp(12));
        textPaint.setFakeBoldText(true);
        textPaint.setShadowLayer(dp(3), 0, dp(1), 0xFF000000);
        haloPaint.setColor(0xCC102333);
        haloPaint.setStyle(Paint.Style.FILL);
        areaFillPaint.setColor(0x4435C9B0);
        areaFillPaint.setStyle(Paint.Style.FILL);
    }

    public boolean activateLine() {
        if (!cameraReady()) return false;
        if (mode != MODE_IDLE) { report("ابتدا فرمان جاری را پایان بده یا لغو کن."); return false; }
        current.clear();
        preview = null;
        mode = MODE_LINE;
        invalidate();
        report("LINE در بوم uCAD فعال شد؛ نقطه شروع و سپس نقطه پایان را روی نقشه لمس کن.");
        return true;
    }

    public boolean activatePolyline() {
        if (!cameraReady()) return false;
        if (mode != MODE_IDLE) { report("ابتدا فرمان جاری را پایان بده یا لغو کن."); return false; }
        current.clear();
        preview = null;
        mode = MODE_POLELINE;
        invalidate();
        report("POLELINE در بوم uCAD فعال شد؛ رأس‌ها را به‌ترتیب لمس کن و در پایان «پایان» را بزن.");
        return true;
    }

    public boolean activateArea() {
        if (!cameraReady()) return false;
        if (mode != MODE_IDLE) { report("ابتدا فرمان جاری را پایان بده یا لغو کن."); return false; }
        current.clear();
        preview = null;
        mode = MODE_AREA;
        invalidate();
        report("AREA در بوم uCAD فعال شد؛ مرز محدوده را به‌ترتیب لمس کن. حداقل سه رأس؛ سپس «پایان».");
        return true;
    }

    private boolean cameraReady() {
        if (camera == null) { report("اتصال مختصات نقشه آماده نیست."); return false; }
        return true;
    }

    public boolean isActive() { return mode != MODE_IDLE; }

    /**
     * The overlay is visual only in the view hierarchy. It deliberately declines
     * direct hit-testing so the native uCAD SurfaceView receives every map gesture.
     * NativeCadCanvasView forwards active measurement events back through this method.
     */
    @Override public boolean dispatchTouchEvent(MotionEvent event) { return false; }

    public boolean handleCanvasTouch(MotionEvent event) {
        return isActive() && onTouchEvent(event);
    }

    public void finishCurrent() {
        if (mode == MODE_IDLE) { report("فرمان LINE/POLELINE فعالی وجود ندارد."); return; }
        preview = null;
        int minimum = mode == MODE_AREA ? 3 : 2;
        if (current.size() < minimum) {
            report(mode == MODE_AREA ? "برای محاسبه مساحت حداقل سه رأس لازم است." : "برای نهایی‌کردن اندازه‌گیری حداقل دو نقطه لازم است.");
            invalidate();
            return;
        }
        if (mode == MODE_AREA && (!isSimplePolygon(current) || area(current) <= 1.0e-12)) {
            report("مرز مساحت معتبر نیست؛ تقاطع خودی یا مساحت صفر دارد. رأس‌ها را اصلاح کن یا Undo بزن.");
            invalidate();
            return;
        }
        completed.add(new Measurement(current, mode));
        double length = mode == MODE_AREA ? perimeter(current) : length(current);
        double area = area(current);
        String unit = camera.distanceUnitSuffix();
        int finishedMode = mode;
        current.clear();
        mode = MODE_IDLE;
        invalidate();
        if (finishedMode == MODE_AREA) {
            report("AREA نهایی شد؛ مساحت = " + format(area) + " " + unit + "² | محیط = "
                    + format(length) + " " + unit + ". محدوده به‌صورت لایه نمایشی است و داخل DWG ذخیره نشده است.");
        } else {
            report((finishedMode == MODE_LINE ? "LINE" : "POLELINE") + " نهایی شد؛ طول = "
                    + format(length) + " " + unit + ". این اندازه‌گیری به‌صورت لایه نمایشی است و هنوز داخل DWG ذخیره نمی‌شود.");
        }
    }

    public void cancelCurrent() {
        if (mode == MODE_IDLE) {
            report("فرمان فعالی برای لغو وجود ندارد.");
            return;
        }
        current.clear();
        preview = null;
        pointerDown = false;
        movedBeyondSlop = false;
        multiTouchBlocked = false;
        mode = MODE_IDLE;
        invalidate();
        report("فرمان جاری لغو شد؛ اندازه‌گیری‌های نهایی قبلی حفظ شدند.");
    }

    public void undo() {
        if (mode == MODE_IDLE || current.isEmpty()) {
            report("رأس فعالی برای Undo وجود ندارد.");
            return;
        }
        current.remove(current.size() - 1);
        preview = null;
        invalidate();
        report("آخرین رأس حذف شد؛ تعداد رأس‌ها: " + current.size());
    }

    public void clearAll() {
        completed.clear();
        current.clear();
        preview = null;
        mode = MODE_IDLE;
        invalidate();
        report("اندازه‌گیری‌های مستقل پاک شدند.");
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (mode == MODE_IDLE) return false;
        int action = event.getActionMasked();

        if (action == MotionEvent.ACTION_CANCEL) {
            pointerDown = false;
            movedBeyondSlop = false;
            multiTouchBlocked = false;
            preview = null;
            invalidate();
            return true;
        }

        // A second finger must never be mistaken for another survey vertex.
        // This overlay intentionally keeps the active command isolated from native
        // map gestures; cancel/finish the command before panning or pinching the map.
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            multiTouchBlocked = true;
            pointerDown = false;
            preview = null;
            invalidate();
            report("برای جابه‌جایی یا بزرگ‌نمایی نقشه، ابتدا فرمان را پایان بده یا لغو کن.");
            return true;
        }
        if (action == MotionEvent.ACTION_POINTER_UP) return true;
        if (event.getPointerCount() != 1) return true;

        if (action == MotionEvent.ACTION_DOWN) {
            pointerDown = true;
            movedBeyondSlop = false;
            multiTouchBlocked = false;
            downX = event.getX();
            downY = event.getY();
            preview = toWorld(downX, downY);
            invalidate();
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (pointerDown && !multiTouchBlocked) {
                float dx = event.getX() - downX;
                float dy = event.getY() - downY;
                if (dx * dx + dy * dy > touchSlop * touchSlop) movedBeyondSlop = true;
                preview = toWorld(event.getX(), event.getY());
                invalidate();
            }
            return true;
        }
        if (action == MotionEvent.ACTION_UP) {
            pointerDown = false;
            if (multiTouchBlocked) {
                multiTouchBlocked = false;
                movedBeyondSlop = false;
                preview = null;
                invalidate();
                return true;
            }
            if (movedBeyondSlop) {
                movedBeyondSlop = false;
                preview = null;
                invalidate();
                report("حرکت انگشت تشخیص داده شد؛ رأسی ثبت نشد. برای ثبت رأس فقط لمس کوتاه انجام بده.");
                return true;
            }
            WorldPoint p = toWorld(event.getX(), event.getY());
            preview = null;
            if (p != null) {
                current.add(p);
                if (mode == MODE_LINE && current.size() == 2) {
                    completed.add(new Measurement(current, MODE_LINE));
                    double value = length(current);
                    current.clear();
                    mode = MODE_IDLE;
                    report("LINE کامل شد؛ فاصله = " + format(value) + " " + camera.distanceUnitSuffix() + ".");
                } else if (mode == MODE_AREA) {
                    report("AREA | رأس مرز ثبت شد: " + current.size() + " | محیط موقت: "
                            + format(perimeter(current)) + " " + camera.distanceUnitSuffix()
                            + " | برای محاسبه، حداقل سه رأس و سپس «پایان».");
                } else {
                    report("POLELINE | رأس ثبت شد: " + current.size() + " | طول فعلی: "
                            + format(lengthWithPreview()) + " " + camera.distanceUnitSuffix());
                }
            } else {
                report("تبدیل محل لمس به مختصات نقشه ناموفق بود؛ دوباره تلاش کن.");
            }
            invalidate();
            return true;
        }
        return true;
    }

    private WorldPoint toWorld(float x, float y) {
        try {
            double[] p = camera.screenToWorld(x, y);
            if (p == null || p.length < 2 || !Double.isFinite(p[0]) || !Double.isFinite(p[1])) return null;
            return new WorldPoint(p[0], p[1]);
        } catch (Throwable ignored) { return null; }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        for (Measurement m : completed) drawMeasurement(canvas, m.points, null, m.mode);
        if (!current.isEmpty() || preview != null) drawMeasurement(canvas, current, preview, mode);
    }

    private void drawMeasurement(Canvas canvas, List<WorldPoint> points, WorldPoint dynamic, int drawMode) {
        Path path = new Path();
        boolean started = false;
        List<float[]> screen = new ArrayList<>();
        for (WorldPoint p : points) {
            float[] s = project(p);
            if (s == null) continue;
            screen.add(s);
            if (!started) { path.moveTo(s[0], s[1]); started = true; }
            else path.lineTo(s[0], s[1]);
        }
        float[] dynamicScreen = dynamic == null ? null : project(dynamic);
        if (dynamicScreen != null) {
            if (!started) path.moveTo(dynamicScreen[0], dynamicScreen[1]);
            else path.lineTo(dynamicScreen[0], dynamicScreen[1]);
        }
        int areaPreviewCount = points.size() + (dynamic == null ? 0 : 1);
        if (drawMode == MODE_AREA && areaPreviewCount >= 3) {
            path.close();
            canvas.drawPath(path, areaFillPaint);
        }
        if (started || dynamicScreen != null) {
            canvas.drawPath(path, linePaint);
            for (float[] s : screen) drawVertex(canvas, s[0], s[1]);
            if (dynamicScreen != null) drawVertex(canvas, dynamicScreen[0], dynamicScreen[1]);
        }

        // Show each accepted segment length (and the live preview segment) separately.
        for (int i = 1; i < points.size(); i++) {
            float[] a = project(points.get(i - 1));
            float[] b = project(points.get(i));
            if (a != null && b != null) {
                drawLabel(canvas, (a[0] + b[0]) * 0.5f, (a[1] + b[1]) * 0.5f,
                        format(distance(points.get(i - 1), points.get(i))) + " " + camera.distanceUnitSuffix());
            }
        }
        if (dynamicScreen != null && !points.isEmpty()) {
            WorldPoint last = points.get(points.size() - 1);
            float[] a = project(last);
            if (a != null) drawLabel(canvas, (a[0] + dynamicScreen[0]) * 0.5f,
                    (a[1] + dynamicScreen[1]) * 0.5f,
                    format(distance(last, dynamic)) + " " + camera.distanceUnitSuffix());
        }

        double total = drawMode == MODE_AREA ? perimeter(points) : length(points);
        if (dynamic != null && !points.isEmpty()) {
            WorldPoint last = points.get(points.size() - 1);
            total += distance(last, dynamic);
        }
        if (drawMode == MODE_AREA) {
            List<WorldPoint> previewPoints = new ArrayList<>(points);
            if (dynamic != null) previewPoints.add(dynamic);
            if (previewPoints.size() >= 3 && !screen.isEmpty()) {
                float x = dynamicScreen != null ? dynamicScreen[0] + dp(12)
                        : screen.get(screen.size() - 1)[0] + dp(12);
                float y = dynamicScreen != null ? dynamicScreen[1] - dp(14)
                        : screen.get(screen.size() - 1)[1] - dp(14);
                String label = "AREA " + format(area(previewPoints)) + " " + camera.distanceUnitSuffix() + "²"
                        + " | P " + format(perimeter(previewPoints));
                drawLabel(canvas, x, y, label);
            }
        } else if (total > 0 && !screen.isEmpty()) {
            float x = screen.get(screen.size() - 1)[0] + dp(9);
            float y = screen.get(screen.size() - 1)[1] - dp(12);
            if (dynamicScreen != null) { x = dynamicScreen[0] + dp(9); y = dynamicScreen[1] - dp(12); }
            String label = (drawMode == MODE_LINE ? "LINE " : "POLELINE ") + format(total)
                    + " " + camera.distanceUnitSuffix();
            drawLabel(canvas, x, y, label);
        }
    }

    private void drawLabel(Canvas canvas, float x, float y, String label) {
        float width = textPaint.measureText(label);
        float baseline = y - dp(6);
        canvas.drawRoundRect(x - width * 0.5f - dp(4), baseline - dp(14),
                x + width * 0.5f + dp(4), baseline + dp(4), dp(4), dp(4), haloPaint);
        canvas.drawText(label, x - width * 0.5f, baseline, textPaint);
    }

    private void drawVertex(Canvas canvas, float x, float y) {
        canvas.drawCircle(x, y, dp(5), pointPaint);
        canvas.drawCircle(x, y, dp(2), haloPaint);
    }

    private float[] project(WorldPoint p) {
        try {
            float[] s = camera.worldToScreen(p.x, p.y);
            return s != null && s.length >= 2 && Float.isFinite(s[0]) && Float.isFinite(s[1]) ? s : null;
        } catch (Throwable ignored) { return null; }
    }

    private double lengthWithPreview() {
        double v = length(current);
        if (preview != null && !current.isEmpty()) v += distance(current.get(current.size() - 1), preview);
        return v;
    }

    private static double length(List<WorldPoint> points) {
        double sum = 0;
        for (int i = 1; i < points.size(); i++) sum += distance(points.get(i - 1), points.get(i));
        return sum;
    }

    private static double perimeter(List<WorldPoint> points) {
        if (points == null || points.size() < 2) return 0.0;
        double sum = length(points);
        if (points.size() >= 3) sum += distance(points.get(points.size() - 1), points.get(0));
        return sum;
    }

    /** Reject self-crossing boundaries; concave simple polygons remain valid. */
    private static boolean isSimplePolygon(List<WorldPoint> points) {
        int n = points == null ? 0 : points.size();
        if (n < 3) return false;
        for (int i = 0; i < n; i++) {
            WorldPoint a = points.get(i), b = points.get((i + 1) % n);
            if (distance(a, b) <= 1.0e-12) return false;
            for (int j = i + 1; j < n; j++) {
                if (j == i || j == i + 1 || (i == 0 && j == n - 1)) continue;
                WorldPoint c = points.get(j), d = points.get((j + 1) % n);
                if (segmentsIntersect(a, b, c, d)) return false;
            }
        }
        return true;
    }

    private static boolean segmentsIntersect(WorldPoint a, WorldPoint b, WorldPoint c, WorldPoint d) {
        double o1 = orient(a, b, c), o2 = orient(a, b, d);
        double o3 = orient(c, d, a), o4 = orient(c, d, b);
        double eps = 1.0e-10;
        if (((o1 > eps && o2 < -eps) || (o1 < -eps && o2 > eps))
                && ((o3 > eps && o4 < -eps) || (o3 < -eps && o4 > eps))) return true;
        return (Math.abs(o1) <= eps && onSegment(a, b, c, eps))
                || (Math.abs(o2) <= eps && onSegment(a, b, d, eps))
                || (Math.abs(o3) <= eps && onSegment(c, d, a, eps))
                || (Math.abs(o4) <= eps && onSegment(c, d, b, eps));
    }

    private static double orient(WorldPoint a, WorldPoint b, WorldPoint c) {
        return (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x);
    }

    private static boolean onSegment(WorldPoint a, WorldPoint b, WorldPoint p, double eps) {
        return p.x >= Math.min(a.x, b.x) - eps && p.x <= Math.max(a.x, b.x) + eps
                && p.y >= Math.min(a.y, b.y) - eps && p.y <= Math.max(a.y, b.y) + eps;
    }

    /** Shoelace area in drawing-world XY; works for simple concave polygons. */
    private static double area(List<WorldPoint> points) {
        if (points == null || points.size() < 3) return 0.0;
        // Translate to the first vertex before applying shoelace. This avoids
        // catastrophic cancellation for UTM coordinates with large east/north values.
        WorldPoint origin = points.get(0);
        double twice = 0.0;
        for (int i = 1; i < points.size() - 1; i++) {
            WorldPoint a = points.get(i), b = points.get(i + 1);
            double ax = a.x - origin.x, ay = a.y - origin.y;
            double bx = b.x - origin.x, by = b.y - origin.y;
            twice += ax * by - bx * ay;
        }
        return Math.abs(twice) * 0.5;
    }

    private static double distance(WorldPoint a, WorldPoint b) {
        return Math.hypot(b.x - a.x, b.y - a.y);
    }

    private static String format(double value) { return String.format(Locale.US, "%.3f", value); }
    private float dp(float value) { return value * getResources().getDisplayMetrics().density; }
    private void report(String message) { if (listener != null) listener.onStatus(message); }
}
