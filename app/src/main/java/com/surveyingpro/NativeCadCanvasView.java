package com.surveyingpro;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import com.ucad.mobile.NativeBridge;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Persistent uCAD renderer hosted in Surveying Pro's main map container.
 * PlotView remains available as a fallback until survey-tool parity is complete.
 */
public final class NativeCadCanvasView extends SurfaceView
        implements SurfaceHolder.Callback, Choreographer.FrameCallback {

    public interface Listener {
        void onStatus(String message);
        void onCameraChanged();
        void onCursorChanged(double east, double north);
        /** Returns true when the integrated uCAD measurement controller consumed this event. */
        boolean onMeasureTouch(MotionEvent event);
    }

    private static final int PHASE_BEGAN = 0;
    private static final int PHASE_MOVED = 1;
    private static final int PHASE_ENDED = 2;
    private static final int PHASE_CANCELLED = 3;

    private final Activity activity;
    private final Listener listener;
    private final NativeBridge engine;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ScaleGestureDetector scaleDetector;
    private volatile long handle;
    private volatile boolean surfaceReady;
    private volatile boolean drawingLoaded;
    private volatile boolean released;
    private boolean frameScheduled;
    private boolean singlePointerActive;
    private volatile boolean nativePickMode;
    private volatile int activeNativeDrawTool = -1;
    private volatile int activeNativeMeasureTool = -1;
    private long openGeneration;
    private Uri pendingUri;
    private String pendingFileName;

    public NativeCadCanvasView(Context context, Listener listener) {
        super(context);
        if (!(context instanceof Activity)) {
            throw new IllegalArgumentException("Native uCAD canvas requires an Activity context.");
        }
        this.activity = (Activity) context;
        this.listener = listener;
        this.engine = new NativeBridge();
        setFocusable(true);
        getHolder().addCallback(this);
        this.scaleDetector = new ScaleGestureDetector(context,
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector detector) {
                    long h = handle;
                    if (h != 0L && drawingLoaded && !released) {
                        try {
                            engine.nativeZoomBy(h, Math.max(0.5f, Math.min(2.0f, detector.getScaleFactor())));
                            scheduleFrame();
                            if (listener != null) activity.runOnUiThread(() -> listener.onCameraChanged());
                        } catch (Throwable error) {
                            report("خطای بزرگنمایی uCAD: " + error.getMessage());
                        }
                    }
                    return true;
                }
            });
        setOnTouchListener((view, event) -> handleTouch(event));
        try {
            handle = engine.nativeCreate(context.getResources().getDisplayMetrics().density);
            report(handle != 0L ? "بوم native uCAD آماده است؛ فایل DWG/DXF را باز کنید."
                    : "ساخت نمونه موتور uCAD ناموفق بود.");
        } catch (Throwable error) {
            report("راه‌اندازی موتور uCAD ناموفق بود: " + error.getClass().getSimpleName()
                    + " — " + error.getMessage());
        }
    }

    public void openDrawing(Uri uri, String fileName) {
        if (uri == null || released || handle == 0L) {
            report("موتور uCAD آماده نیست؛ امکان بازکردن فایل وجود ندارد.");
            return;
        }
        openGeneration++;
        pendingUri = uri;
        pendingFileName = fileName == null ? "drawing.dwg" : fileName;
        drawingLoaded = false;
        report("فایل انتخاب شد؛ در انتظار آماده‌شدن سطح native uCAD…");
        startPendingOpenIfReady();
    }

    private void startPendingOpenIfReady() {
        if (!surfaceReady || released || handle == 0L || pendingUri == null) return;
        final Uri uri = pendingUri;
        final String fileName = pendingFileName == null ? "drawing.dwg" : pendingFileName;
        final long generation = openGeneration;
        pendingUri = null;
        pendingFileName = null;
        report("در حال خواندن " + fileName + " در بوم اصلی uCAD…");
        io.execute(() -> {
            try {
                String nativeMessage;
                try (ParcelFileDescriptor pfd = activity.getContentResolver().openFileDescriptor(uri, "r")) {
                    if (pfd == null) throw new IOException("فایل قابل خواندن نیست.");
                    int nativeFd = pfd.detachFd();
                    nativeMessage = engine.nativeOpenDrawingFd(handle, nativeFd, fileName);
                }
                boolean loaded = engine.nativeHasDrawing(handle);
                if (loaded) engine.nativeFitView(handle);
                int progress = loaded ? 100 : engine.nativeOpenProgress(handle);
                final String message = loaded
                    ? "فایل " + fileName + " مستقیماً در بوم اصلی uCAD باز شد."
                    : "خواندن فایل کامل نشد؛ پیشرفت موتور: " + progress
                        + (nativeMessage == null || nativeMessage.isEmpty() ? "" : " | " + nativeMessage);
                activity.runOnUiThread(() -> {
                    if (released || generation != openGeneration) return;
                    drawingLoaded = loaded;
                    report(message);
                    if (loaded) scheduleFrame();
                });
            } catch (Throwable error) {
                activity.runOnUiThread(() -> {
                    if (!released && generation == openGeneration) {
                        report("خطا در بازکردن فایل CAD: " + error.getClass().getSimpleName()
                                + " — " + error.getMessage());
                    }
                });
            }
        });
    }


    public boolean isDrawingLoaded() { return drawingLoaded && handle != 0L && !released; }

    /**
     * Read-only world/screen conversion shared with the verified coordinate cursor.
     * The native engine remains untouched; the affine inverse is derived from
     * nativeVisibleWorld + three nativeWorldToScreen probes.
     */
    public double[] screenToWorld(float screenX, float screenY) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return null;
        try {
            double[] bounds = engine.nativeVisibleWorld(h);
            if (bounds == null || bounds.length < 4
                    || !Double.isFinite(bounds[0]) || !Double.isFinite(bounds[1])
                    || !Double.isFinite(bounds[2]) || !Double.isFinite(bounds[3])
                    || bounds[2] <= bounds[0] || bounds[3] <= bounds[1]) return null;
            double anchorX = bounds[0] + (bounds[2] - bounds[0]) * 0.5;
            double anchorY = bounds[1] + (bounds[3] - bounds[1]) * 0.5;
            double step = Math.max(bounds[2] - bounds[0], bounds[3] - bounds[1]) * 0.05;
            if (!Double.isFinite(step) || step <= 0.0) return null;
            float[] origin = engine.nativeWorldToScreen(h, anchorX, anchorY);
            float[] eastProbe = engine.nativeWorldToScreen(h, anchorX + step, anchorY);
            float[] northProbe = engine.nativeWorldToScreen(h, anchorX, anchorY + step);
            if (!validScreenPoint(origin) || !validScreenPoint(eastProbe) || !validScreenPoint(northProbe)) return null;
            double a = (eastProbe[0] - origin[0]) / step;
            double c = (eastProbe[1] - origin[1]) / step;
            double b = (northProbe[0] - origin[0]) / step;
            double d = (northProbe[1] - origin[1]) / step;
            double determinant = a * d - b * c;
            if (!Double.isFinite(determinant) || Math.abs(determinant) < 1.0e-18) return null;
            double dx = screenX - origin[0], dy = screenY - origin[1];
            double east = anchorX + (dx * d - b * dy) / determinant;
            double north = anchorY + (a * dy - dx * c) / determinant;
            return Double.isFinite(east) && Double.isFinite(north) ? new double[]{east, north} : null;
        } catch (Throwable ignored) { return null; }
    }

    public float[] worldToScreen(double east, double north) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return null;
        try {
            float[] point = engine.nativeWorldToScreen(h, east, north);
            return validScreenPoint(point) ? point : null;
        } catch (Throwable ignored) { return null; }
    }

    public String distanceUnitSuffix() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return "واحد نقشه";
        try {
            // UTM zones use metres. For all other/unknown CRSs, avoid falsely
            // labeling raw drawing coordinates as metres.
            int epsg = engine.nativeGetCrs(h);
            if ((epsg >= 32601 && epsg <= 32660) || (epsg >= 32701 && epsg <= 32760)) return "m";
            String crs = engine.nativeCrsName(h);
            String upper = crs == null ? "" : crs.toUpperCase(java.util.Locale.US);
            if (upper.contains("UTM") || upper.contains("METER") || upper.contains("METRE")
                    || upper.contains("EPSG:326") || upper.contains("EPSG:327")) return "m";
            return "واحد نقشه";
        } catch (Throwable ignored) { return "واحد نقشه"; }
    }

    private static boolean validScreenPoint(float[] point) {
        return point != null && point.length >= 2 && Float.isFinite(point[0]) && Float.isFinite(point[1]);
    }

    public boolean beginNativePickMode() {
        if (!isDrawingLoaded()) { report("ابتدا یک نقشه را در بوم uCAD باز کن."); return false; }
        nativePickMode = true;
        report("انتخاب عارضه native فعال شد؛ روی یک نقطه از عارضه بزن.");
        return true;
    }


    public boolean activateDrawTool(int tool) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) { report("ابتدا یک نقشه را در بوم uCAD باز کن."); return false; }
        try {
            engine.nativeDrawTool(h, tool);
            activeNativeDrawTool = (tool == NativeBridge.DRAW_LINE || tool == NativeBridge.DRAW_POLYLINE) ? tool : -1;
            activeNativeMeasureTool = -1;
            singlePointerActive = false;
            String prompt = engine.nativeDrawPrompt(h);
            report(prompt == null || prompt.isEmpty() ? "ابزار ترسیم uCAD فعال شد؛ روی بوم نقاط را انتخاب کن." : prompt);
            scheduleFrame();
            return true;
        } catch (Throwable error) { report("فعال‌سازی ابزار ترسیم ناموفق بود: " + error.getMessage()); return false; }
    }

    public boolean finishNativeDraw(boolean close) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || activeNativeDrawTool < 0) {
            report("فرمان LINE/POLYLINE فعالی برای پایان‌دادن وجود ندارد.");
            return false;
        }
        try {
            int action = close ? NativeBridge.DRAW_INPUT_FINISH_CLOSED : NativeBridge.DRAW_INPUT_COMMIT;
            String result = engine.nativeDraw(h, action, 0f, 0f);
            activeNativeDrawTool = -1;
            singlePointerActive = false;
            String prompt = engine.nativeDrawPrompt(h);
            report(prompt != null && !prompt.isEmpty() ? prompt
                    : (result == null || result.isEmpty()
                        ? (close ? "بستن پلی‌لاین به موتور uCAD ارسال شد." : "پایان ترسیم به موتور uCAD ارسال شد.")
                        : result));
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("پایان ترسیم native ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean activateMeasureTool(int tool) {
        return activateMeasureTool(tool, false);
    }

    /**
     * Starts a measurement command in the native uCAD drawing model.
     * chain=true is used for connected multi-segment distance (POLELINE);
     * all pointer input remains owned by this SurfaceView/native command path.
     */
    public boolean activateMeasureTool(int tool, boolean chain) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) { report("ابتدا یک نقشه را در بوم uCAD باز کن."); return false; }
        try {
            engine.nativeMeasureChain(h, chain);
            engine.nativeMeasureTool(h, tool);
            activeNativeMeasureTool = tool;
            activeNativeDrawTool = -1;
            singlePointerActive = false;
            String labels = engine.nativeMeasureLabels(h);
            report(labels == null || labels.isEmpty()
                    ? (chain ? "اندازه‌گیری مسیر پیوسته در موتور uCAD فعال شد؛ رأس‌ها را انتخاب کن."
                             : "ابزار اندازه‌گیری native uCAD فعال شد؛ نقاط را انتخاب کن.")
                    : labels);
            scheduleFrame();
            return true;
        } catch (Throwable error) { report("فعال‌سازی اندازه‌گیری native ناموفق بود: " + error.getMessage()); return false; }
    }

    public boolean hasActiveNativeMeasureTool() { return activeNativeMeasureTool >= 0; }

    public boolean finishNativeMeasure() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || activeNativeMeasureTool < 0) {
            report("فرمان اندازه‌گیری native فعالی برای پایان وجود ندارد.");
            return false;
        }
        try {
            String result = engine.nativeMeasure(h, NativeBridge.MEASURE_COMMIT, 0f, 0f);
            engine.nativeMeasureChain(h, false);
            activeNativeMeasureTool = -1;
            singlePointerActive = false;
            String labels = engine.nativeMeasureLabels(h);
            report(labels == null || labels.isEmpty()
                    ? (result == null || result.isEmpty() ? "اندازه‌گیری native ثبت شد." : result)
                    : labels);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("پایان اندازه‌گیری native ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean undoNativeMeasure() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || activeNativeMeasureTool < 0) {
            report("فرمان اندازه‌گیری native فعالی برای Undo وجود ندارد.");
            return false;
        }
        try {
            String result = engine.nativeMeasure(h, NativeBridge.MEASURE_UNDO, 0f, 0f);
            String labels = engine.nativeMeasureLabels(h);
            report(labels == null || labels.isEmpty()
                    ? (result == null || result.isEmpty() ? "آخرین مرحله اندازه‌گیری native برگشت." : result)
                    : labels);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("Undo اندازه‌گیری native ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean cancelNativeMeasure() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || activeNativeMeasureTool < 0) {
            report("فرمان اندازه‌گیری native فعالی برای لغو وجود ندارد.");
            return false;
        }
        try {
            // END_HOVER ends the live preview without clearing completed measurements.
            engine.nativeMeasure(h, NativeBridge.MEASURE_END_HOVER, 0f, 0f);
            engine.nativeMeasureChain(h, false);
            activeNativeMeasureTool = -1;
            singlePointerActive = false;
            report("پیش‌نمایش فرمان اندازه‌گیری متوقف شد؛ اندازه‌های ثبت‌شده حفظ شدند.");
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("لغو پیش‌نمایش اندازه‌گیری native ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public void clearNativeMeasurements() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) { report("نقشه‌ای برای پاک‌کردن اندازه‌گیری‌ها باز نیست."); return; }
        try {
            engine.nativeMeasure(h, NativeBridge.MEASURE_CLEAR, 0f, 0f);
            engine.nativeMeasureChain(h, false);
            activeNativeMeasureTool = -1;
            report("اندازه‌گیری‌های موقت uCAD پاک شدند.");
            scheduleFrame();
        } catch (Throwable error) { report("پاک‌کردن اندازه‌گیری‌ها ناموفق بود: " + error.getMessage()); }
    }

    public boolean undoNative(boolean redo) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) { report("نقشه‌ای برای Undo/Redo در uCAD باز نیست."); return false; }
        try {
            engine.nativeUndo(h, redo);
            scheduleFrame();
            report(redo ? "Redo در موتور uCAD اجرا شد." : "Undo در موتور uCAD اجرا شد.");
            return true;
        } catch (Throwable error) { report("Undo/Redo ناموفق بود: " + error.getMessage()); return false; }
    }

    public boolean setPreciseSnap(boolean enabled) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) { report("برای تغییر Snap ابتدا نقشه را در uCAD باز کن."); return false; }
        try {
            engine.nativeSetPreciseSnap(h, enabled);
            report(enabled ? "اسنپ دقیق موتور uCAD روشن شد." : "اسنپ دقیق موتور uCAD خاموش شد.");
            scheduleFrame();
            return true;
        } catch (Throwable error) { report("تغییر Snap ناموفق بود: " + error.getMessage()); return false; }
    }

    public boolean updateNativeGps(double latitude, double longitude, double accuracyMeters) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return false;
        try {
            boolean accepted = engine.nativeSetLocation(h, latitude, longitude, accuracyMeters);
            if (accepted) scheduleFrame();
            return accepted;
        } catch (Throwable error) {
            report("ارسال موقعیت GPS به موتور uCAD ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public void clearNativeGps() {
        long h = handle;
        if (h == 0L || released) return;
        try { engine.nativeClearLocation(h); scheduleFrame(); }
        catch (Throwable error) { report("پاک‌کردن نشانگر GPS ناموفق بود: " + error.getMessage()); }
    }

    public String getNativeLayers() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return null;
        try { return engine.nativeLayers(h); }
        catch (Throwable error) { report("خواندن لایه‌های uCAD ناموفق بود: " + error.getMessage()); return null; }
    }

    public boolean setNativeCurrentLayer(String name) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return false;
        try {
            boolean ok = engine.nativeSetCurrentLayer(h, name);
            report(ok ? "لایه فعال uCAD به «" + name + "» تغییر کرد." : "تغییر لایه فعال انجام نشد.");
            scheduleFrame();
            return ok;
        } catch (Throwable error) { report("تغییر لایه ناموفق بود: " + error.getMessage()); return false; }
    }

    public String addNativeLayer(String name, int aci) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return "نقشه‌ای در uCAD باز نیست.";
        try {
            String result = engine.nativeAddLayer(h, name, aci);
            report(result == null || result.isEmpty() ? "درخواست افزودن لایه ارسال شد." : result);
            scheduleFrame();
            return result;
        } catch (Throwable error) { return "افزودن لایه ناموفق بود: " + error.getMessage(); }
    }

    public void refreshNativeFrame() { scheduleFrame(); }

    public boolean createNativeDrawing(String name) {
        long h = handle;
        if (h == 0L || released) {
            report("موتور uCAD آماده نیست؛ نقشه جدید ساخته نشد.");
            return false;
        }
        try {
            String result = engine.nativeNewDrawing(h, name == null || name.trim().isEmpty() ? "SurveyingPro.dwg" : name.trim());
            drawingLoaded = engine.nativeHasDrawing(h);
            activeNativeDrawTool = -1;
            activeNativeMeasureTool = -1;
            nativePickMode = false;
            singlePointerActive = false;
            report(result == null || result.isEmpty() ? "سند جدید native ایجاد شد." : result);
            if (drawingLoaded) {
                scheduleFrame();
                if (listener != null) activity.runOnUiThread(() -> listener.onCameraChanged());
            }
            return drawingLoaded;
        } catch (Throwable error) {
            report("ساخت نقشه جدید native ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public void fitView() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            report("هنوز نقشه‌ای در بوم uCAD بارگذاری نشده است.");
            return;
        }
        try {
            engine.nativeFitView(h);
            scheduleFrame();
            if (listener != null) activity.runOnUiThread(() -> listener.onCameraChanged());
        } catch (Throwable error) {
            report("نمایش کامل نقشه ناموفق بود: " + error.getMessage());
        }
    }

    private boolean handleTouch(MotionEvent event) {
        if (nativePickMode) {
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                nativePickMode = false;
                long h = handle;
                try {
                    String selected = engine.nativeChooseObject(h, event.getX(), event.getY(), 0L, false);
                    String properties = engine.nativeSelectionProperties(h);
                    String message = selected != null && !selected.isEmpty() ? selected
                            : (properties == null || properties.isEmpty() ? "عارضه‌ای در محل انتخاب‌شده پیدا نشد." : properties);
                    report(message);
                    scheduleFrame();
                } catch (Throwable error) {
                    report("انتخاب عارضه در uCAD ناموفق بود: " + error.getMessage());
                }
            } else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                nativePickMode = false;
                report("انتخاب عارضه لغو شد.");
            }
            return true;
        }
        // Measurement gestures are owned by the controller attached to this uCAD canvas.
        // This bypasses the uncertain nativeMeasure action protocol while preserving
        // uCAD's native camera transform and the same SurfaceView input stream.
        if (listener != null && listener.onMeasureTouch(event)) return true;
        scaleDetector.onTouchEvent(event);
        if (event.getPointerCount() > 0
                && (event.getActionMasked() == MotionEvent.ACTION_DOWN
                    || event.getActionMasked() == MotionEvent.ACTION_MOVE
                    || event.getActionMasked() == MotionEvent.ACTION_UP)) {
            notifyCursor(event.getX(0), event.getY(0));
        }
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return true;
        int action = event.getActionMasked();
        int index = event.getActionIndex();
        if (activeNativeDrawTool == NativeBridge.DRAW_LINE
                || activeNativeDrawTool == NativeBridge.DRAW_POLYLINE) {
            // uCAD drawing commands consume DRAW_INPUT_HOVER for preview and
            // DRAW_INPUT_TAP for accepting a vertex. nativeTouch alone only
            // drives the viewer interaction path and does not commit draw vertices.
            try {
                switch (action) {
                    case MotionEvent.ACTION_DOWN:
                        singlePointerActive = true;
                        engine.nativeDraw(h, NativeBridge.DRAW_INPUT_HOVER, event.getX(0), event.getY(0));
                        scheduleFrame();
                        break;
                    case MotionEvent.ACTION_MOVE:
                        if (singlePointerActive && event.getPointerCount() == 1
                                && !scaleDetector.isInProgress()) {
                            engine.nativeDraw(h, NativeBridge.DRAW_INPUT_HOVER, event.getX(0), event.getY(0));
                            scheduleFrame();
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                        if (singlePointerActive) {
                            String result = engine.nativeDraw(h, NativeBridge.DRAW_INPUT_TAP,
                                    event.getX(0), event.getY(0));
                            String prompt = engine.nativeDrawPrompt(h);
                            String message = prompt == null || prompt.isEmpty() ? "" : prompt;
                            if (result != null && !result.isEmpty()) message += " | " + result;
                            report(message.isEmpty() ? "نقطه به فرمان ترسیم uCAD ارسال شد." : message);
                        }
                        singlePointerActive = false;
                        scheduleFrame();
                        break;
                    case MotionEvent.ACTION_POINTER_DOWN:
                    case MotionEvent.ACTION_CANCEL:
                    case MotionEvent.ACTION_POINTER_UP:
                        singlePointerActive = false;
                        scheduleFrame();
                        break;
                    default:
                        break;
                }
            } catch (Throwable error) {
                singlePointerActive = false;
                report("ورودی ترسیم native ناموفق بود: " + error.getMessage());
            }
            return true;
        }
        if (activeNativeMeasureTool >= 0) {
            // Measurement has its own native command state machine; forward
            // hover samples while moving and a TAP only when the finger lifts.
            try {
                switch (action) {
                    case MotionEvent.ACTION_DOWN:
                        singlePointerActive = true;
                        engine.nativeMeasure(h, NativeBridge.MEASURE_HOVER, event.getX(0), event.getY(0));
                        scheduleFrame();
                        break;
                    case MotionEvent.ACTION_MOVE:
                        if (singlePointerActive && event.getPointerCount() == 1
                                && !scaleDetector.isInProgress()) {
                            engine.nativeMeasure(h, NativeBridge.MEASURE_HOVER, event.getX(0), event.getY(0));
                            scheduleFrame();
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                        if (singlePointerActive) {
                            String result = engine.nativeMeasure(h, NativeBridge.MEASURE_TAP,
                                    event.getX(0), event.getY(0));
                            String labels = engine.nativeMeasureLabels(h);
                            String message = labels == null || labels.isEmpty() ? result : labels;
                            report(message == null || message.isEmpty()
                                    ? "نقطه به ابزار اندازه‌گیری uCAD ارسال شد." : message);
                        }
                        singlePointerActive = false;
                        scheduleFrame();
                        break;
                    case MotionEvent.ACTION_POINTER_DOWN:
                    case MotionEvent.ACTION_POINTER_UP:
                    case MotionEvent.ACTION_CANCEL:
                        singlePointerActive = false;
                        scheduleFrame();
                        break;
                    default:
                        break;
                }
            } catch (Throwable error) {
                singlePointerActive = false;
                report("ورودی اندازه‌گیری native ناموفق بود: " + error.getMessage());
            }
            return true;
        }
        try {
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    singlePointerActive = true;
                    sendTouch(PHASE_BEGAN, event, 0);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (singlePointerActive && event.getPointerCount() == 1
                            && !scaleDetector.isInProgress()) sendTouch(PHASE_MOVED, event, 0);
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    if (singlePointerActive) {
                        sendTouch(PHASE_CANCELLED, event, 0);
                        singlePointerActive = false;
                    }
                    break;
                case MotionEvent.ACTION_POINTER_UP:
                    if (!scaleDetector.isInProgress()) {
                        int remaining = index == 0 ? 1 : 0;
                        if (remaining < event.getPointerCount()) {
                            singlePointerActive = true;
                            sendTouch(PHASE_BEGAN, event, remaining);
                        }
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    if (singlePointerActive) sendTouch(PHASE_ENDED, event, 0);
                    singlePointerActive = false;
                    break;
                case MotionEvent.ACTION_CANCEL:
                    if (singlePointerActive) sendTouch(PHASE_CANCELLED, event, 0);
                    singlePointerActive = false;
                    break;
                default:
                    break;
            }
            scheduleFrame();
        } catch (Throwable error) {
            report("خطای ورودی بوم uCAD: " + error.getMessage());
        }
        if (listener != null) activity.runOnUiThread(() -> listener.onCameraChanged());
        return true;
    }

    private void notifyCursor(float x, float y) {
        if (listener == null || !drawingLoaded) return;
        double[] world = screenToWorld(x, y);
        if (world == null || world.length < 2) return;
        listener.onCursorChanged(world[0], world[1]);
    }

    private void sendTouch(int phase, MotionEvent event, int pointerIndex) {
        engine.nativeTouch(handle, phase, event.getPointerId(pointerIndex),
                event.getX(pointerIndex), event.getY(pointerIndex), event.getEventTime());
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        long h = handle;
        if (h == 0L || released) return;
        try {
            engine.nativeSurfaceCreated(h, holder.getSurface());
            surfaceReady = true;
            if (pendingUri != null) startPendingOpenIfReady();
            else if (drawingLoaded) scheduleFrame();
        } catch (Throwable error) {
            report("خطای ایجاد سطح نمایش uCAD: " + error.getMessage());
        }
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        long h = handle;
        if (h != 0L && !released) {
            try {
                engine.nativeSurfaceChanged(h, width, height);
                if (drawingLoaded) scheduleFrame();
            } catch (Throwable error) {
                report("خطای تغییر اندازه بوم uCAD: " + error.getMessage());
            }
        }
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        long h = handle;
        if (h != 0L && !released) {
            try { engine.nativeSurfaceDestroyed(h); } catch (Throwable ignored) { }
        }
    }

    private void scheduleFrame() {
        if (!frameScheduled && surfaceReady && drawingLoaded && !released) {
            frameScheduled = true;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    @Override public void doFrame(long frameTimeNanos) {
        frameScheduled = false;
        long h = handle;
        if (!surfaceReady || h == 0L || !drawingLoaded || released) return;
        try {
            engine.nativeDrawFrame(h);
            scheduleFrame();
        } catch (Throwable error) {
            report("خطای رندر موتور uCAD: " + error.getMessage());
        }
    }

    public void onHostPause() {
        long h = handle;
        if (h != 0L && !released) {
            try { engine.nativeLifecycle(h, NativeBridge.LIFECYCLE_BACKGROUND); }
            catch (Throwable ignored) { }
        }
        Choreographer.getInstance().removeFrameCallback(this);
        frameScheduled = false;
    }

    public void onHostResume() {
        long h = handle;
        if (h != 0L && !released) {
            try { engine.nativeLifecycle(h, NativeBridge.LIFECYCLE_FOREGROUND); }
            catch (Throwable ignored) { }
            if (drawingLoaded) scheduleFrame();
        }
    }

    public void releaseEngine() {
        if (released) return;
        released = true;
        surfaceReady = false;
        drawingLoaded = false;
        openGeneration++;
        Choreographer.getInstance().removeFrameCallback(this);
        io.shutdownNow();
        long h = handle;
        handle = 0L;
        if (h != 0L) {
            try { engine.nativeCancelOpen(h); } catch (Throwable ignored) { }
            try { engine.nativeReleaseGl(h); } catch (Throwable ignored) { }
            try { engine.nativeDestroy(h); } catch (Throwable ignored) { }
        }
    }

    private void report(String message) {
        if (listener != null) activity.runOnUiThread(() -> {
            if (!released) listener.onStatus(message);
        });
    }
}
