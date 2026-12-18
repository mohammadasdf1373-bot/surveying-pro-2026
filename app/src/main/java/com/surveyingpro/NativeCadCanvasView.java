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
 * The single native map surface for the rebuilt Surveying Pro workspace.
 * This view owns map rendering and pointer input for the native workspace.
 */
public final class NativeCadCanvasView extends SurfaceView
        implements SurfaceHolder.Callback, Choreographer.FrameCallback {

    public interface Listener {
        void onStatus(String message);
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
    private volatile int activeNativeEditMode = -1;
    private volatile boolean nativeDrawToolActive;
    private volatile int activeNativeDrawTool = -1;
    private volatile String pendingNativeText;
    private volatile double pendingNativeTextHeight = Double.NaN;
    private volatile boolean nativeMeasureToolActive;
    private volatile int activeNativeMeasureTool = -1;
    private final Object nativeDrawLock = new Object();
    // Aligned is a persistent dimension workflow built on the native distance measurement.
    private volatile boolean alignedDimensionPending;
    private volatile boolean ordinateMode;
    private float lastOrdinateQueryX = Float.NaN;
    private float lastOrdinateQueryY = Float.NaN;
    private long openGeneration;
    private Uri pendingUri;
    private java.io.File pendingFile;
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
        setClickable(true);
        getHolder().addCallback(this);
        this.scaleDetector = new ScaleGestureDetector(context,
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector detector) {
                    long h = handle;
                    if (h != 0L && drawingLoaded && !released) {
                        try {
                            engine.nativeZoomBy(h, Math.max(0.5f, Math.min(2.0f, detector.getScaleFactor())));
                            scheduleFrame();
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
        pendingFile = null;
        pendingFileName = fileName == null ? "drawing.dwg" : fileName;
        drawingLoaded = false;
        nativeDrawToolActive = false;
        activeNativeDrawTool = -1;
        nativeMeasureToolActive = false;
        activeNativeMeasureTool = -1;
        ordinateMode = false;
        nativePickMode = false;
        report("فایل انتخاب شد؛ در انتظار آماده‌شدن سطح native uCAD…");
        startPendingOpenIfReady();
    }

    public void openDrawingFile(java.io.File file, String fileName) {
        if (file == null || !file.isFile() || released || handle == 0L) {
            report("فایل Drawing ذخیره‌شده پیدا نشد.");
            return;
        }
        openGeneration++;
        pendingUri = null;
        pendingFile = file;
        pendingFileName = fileName == null ? file.getName() : fileName;
        drawingLoaded = false;
        nativeDrawToolActive = false;
        activeNativeDrawTool = -1;
        nativeMeasureToolActive = false;
        activeNativeMeasureTool = -1;
        ordinateMode = false;
        nativePickMode = false;
        report("در حال بازیابی Drawing ذخیره‌شده…");
        startPendingOpenIfReady();
    }

    private void startPendingOpenIfReady() {
        if (!surfaceReady || released || handle == 0L || (pendingUri == null && pendingFile == null)) return;
        final Uri uri = pendingUri;
        final java.io.File file = pendingFile;
        final String fileName = pendingFileName == null ? (file == null ? "drawing.dwg" : file.getName()) : pendingFileName;
        final long generation = openGeneration;
        pendingUri = null;
        pendingFile = null;
        pendingFileName = null;
        report("در حال خواندن " + fileName + " در بوم اصلی uCAD…");
        io.execute(() -> {
            try {
                String nativeMessage;
                ParcelFileDescriptor descriptor = file != null
                        ? ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                        : activity.getContentResolver().openFileDescriptor(uri, "r");
                if (descriptor == null) throw new IOException("فایل قابل خواندن نیست.");
                int nativeFd = descriptor.detachFd();
                nativeMessage = engine.nativeOpenDrawingFd(handle, nativeFd, fileName);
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

    public interface NativeSaveCallback {
        void onComplete(boolean success, String message);
    }

    public boolean isNativeDirty() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return false;
        try { return engine.nativeIsDirty(h); }
        catch (Throwable error) {
            report("بررسی وضعیت ذخیره نقشه ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /** Save the active native document directly to a user-selected destination. */
    public void saveNativeDrawing(Uri destination, String fileName, boolean asDwg,
                                  NativeSaveCallback callback) {
        long h = handle;
        if (destination == null || h == 0L || !drawingLoaded || released) {
            if (callback != null) callback.onComplete(false, "نقشه native برای ذخیره آماده نیست.");
            return;
        }
        io.execute(() -> {
            try {
                ParcelFileDescriptor descriptor =
                        activity.getContentResolver().openFileDescriptor(destination, "w");
                if (descriptor == null) throw new IOException("فایل مقصد باز نشد.");
                int fd = descriptor.detachFd();
                String result = engine.nativeSave(h, fd, asDwg);
                String normalizedResult = result == null ? "" : result.toLowerCase(java.util.Locale.ROOT);
                if (normalizedResult.contains("error") || normalizedResult.contains("failed") ||
                        normalizedResult.contains("ناموفق") || normalizedResult.contains("خطا")) {
                    throw new IOException(result);
                }
                boolean stillLoaded = engine.nativeHasDrawing(h);
                if (!stillLoaded) throw new IOException("موتور پس از ذخیره، وضعیت نقشه را تأیید نکرد.");
                long outputSize = -1L;
                try (ParcelFileDescriptor verify = activity.getContentResolver()
                        .openFileDescriptor(destination, "r")) {
                    if (verify != null) outputSize = verify.getStatSize();
                }
                if (outputSize == 0L) throw new IOException("فایل خروجی خالی است.");
                if (outputSize < 0L) {
                    try (java.io.InputStream verifyStream = activity.getContentResolver().openInputStream(destination)) {
                        if (verifyStream == null || verifyStream.read() < 0) {
                            throw new IOException("محتوای فایل خروجی قابل تأیید نیست.");
                        }
                    }
                }
                engine.nativeMarkSaved(h);
                final String message = (result == null || result.trim().isEmpty())
                        ? "نقشه در " + fileName + " ذخیره شد (" + outputSize + " bytes)."
                        : result;
                activity.runOnUiThread(() -> {
                    if (!released && callback != null) callback.onComplete(true, message);
                });
            } catch (Throwable error) {
                final String message = "ذخیره نقشه ناموفق بود: " + error.getClass().getSimpleName()
                        + " — " + error.getMessage();
                activity.runOnUiThread(() -> {
                    if (!released && callback != null) callback.onComplete(false, message);
                });
            }
        });
    }

    public int getNativeCrsEpsg() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return 0;
        try { return engine.nativeGetCrs(h); }
        catch (Throwable error) {
            report("خواندن سیستم مختصات نقشه ناموفق بود: " + error.getMessage());
            return 0;
        }
    }

    /** Set the active drawing CRS only after an explicit operator choice. */
    public boolean setNativeCrsEpsg(int epsg) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released ||
                !(epsg == 4326 || epsg == 3857 || (epsg >= 32601 && epsg <= 32660) ||
                  (epsg >= 32701 && epsg <= 32760))) return false;
        try {
            engine.nativeSetCrs(h, epsg);
            boolean accepted = engine.nativeGetCrs(h) == epsg;
            if (accepted) scheduleFrame();
            return accepted;
        } catch (Throwable error) {
            report("تنظیم سیستم مختصات نقشه ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /** Export the complete native drawing as GeoJSON (format 0 is used by the existing uCAD import dialog). */
    public String exportNativeGeoJson(java.io.File destination) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || destination == null) {
            return "نقشه native برای خروجی آماده نیست.";
        }
        try {
            String result = engine.nativeExportGis(h, destination.getAbsolutePath(), 0);
            if (!destination.isFile() || destination.length() == 0L) {
                return result == null || result.isEmpty()
                        ? "موتور uCAD فایل GeoJSON تولید نکرد."
                        : result;
            }
            return result == null ? "" : result;
        } catch (Throwable error) {
            return "خروجی GeoJSON از موتور native ناموفق بود: " + error.getMessage();
        }
    }

    public void saveNativeSnapshot(java.io.File destination, NativeSaveCallback callback) {
        long h = handle;
        if (destination == null || h == 0L || !drawingLoaded || released) {
            if (callback != null) callback.onComplete(false, "Drawing برای ذخیره خودکار آماده نیست.");
            return;
        }
        io.execute(() -> {
            try {
                java.io.File parent = destination.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("پوشه ذخیره خودکار ساخته نشد.");
                }
                ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(destination,
                        ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE |
                                ParcelFileDescriptor.MODE_READ_WRITE);
                int fd = descriptor.detachFd();
                String result = engine.nativeSave(h, fd, true);
                engine.nativeMarkSaved(h);
                activity.runOnUiThread(() -> {
                    if (!released && callback != null) callback.onComplete(true,
                            result == null ? "ذخیره خودکار انجام شد." : result);
                });
            } catch (Throwable error) {
                String message = "ذخیره خودکار Drawing ناموفق بود: " + error.getMessage();
                activity.runOnUiThread(() -> {
                    if (!released && callback != null) callback.onComplete(false, message);
                });
            }
        });
    }

    /** Returns a raster snapshot of the currently visible native drawing, if supported. */
    public byte[] renderNativeImage(int maxPixels) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return null;
        try { return engine.nativeRenderImage(h, Math.max(512, Math.min(8192, maxPixels))); }
        catch (Throwable error) {
            report("گرفتن تصویر از نقشه native ناموفق بود: " + error.getMessage());
            return null;
        }
    }

    /**
     * Creates a blank document through the pinned uCAD bridge. Survey imports
     * then enter this same native drawing rather than a parallel drawing model.
     */
    public boolean createNativeDrawing(String name) {
        long h = handle;
        if (h == 0L || released) {
            report("موتور uCAD آماده نیست؛ نقشه جدید ساخته نشد.");
            return false;
        }
        try {
            String result = engine.nativeNewDrawing(h,
                    name == null || name.trim().isEmpty() ? "New Drawing" : name.trim());
            boolean loaded = engine.nativeHasDrawing(h);
            if (!loaded) {
                report(result == null || result.trim().isEmpty()
                        ? "موتور uCAD نقشه جدید را تأیید نکرد."
                        : result);
                return false;
            }
            drawingLoaded = true;
            alignedDimensionPending = false;
            nativePickMode = false;
            activeNativeEditMode = -1;
            nativeDrawToolActive = false;
            activeNativeDrawTool = -1;
            nativeMeasureToolActive = false;
            activeNativeMeasureTool = -1;
            ordinateMode = false;
            report(result == null || result.trim().isEmpty()
                    ? "نقشه جدید در بوم اصلی uCAD ساخته شد."
                    : result);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("ساخت نقشه جدید native ناموفق بود: " + error.getClass().getSimpleName()
                    + " — " + error.getMessage());
            return false;
        }
    }

    /**
     * Imports survey observations into the active uCAD drawing through its
     * existing vector-import API. The native engine remains the sole renderer
     * and owns the resulting point entities.
     */
    public String importSurveyGeoJson(String geoJson, String layerName) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            return "ابتدا نقشه را در بوم اصلی uCAD باز کن؛ نقاط GSI هنوز وارد نقشه نشدند.";
        }
        java.io.File input = null;
        try {
            input = java.io.File.createTempFile("survey-gsi-", ".geojson", getContext().getCacheDir());
            try (java.io.FileOutputStream output = new java.io.FileOutputStream(input)) {
                output.write(geoJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                output.flush();
            }
            String result = engine.nativeImportVector(h, input.getAbsolutePath(),
                    layerName == null || layerName.trim().isEmpty() ? "GSI Points" : layerName, false);
            scheduleFrame();
            return result == null || result.trim().isEmpty()
                    ? "فرمان ورود نقاط GSI به موتور uCAD ارسال شد؛ نقشه را بررسی کن."
                    : result;
        } catch (Throwable error) {
            return "ورود نقاط GSI به uCAD ناموفق بود: " + error.getClass().getSimpleName()
                    + " — " + error.getMessage();
        } finally {
            if (input != null && input.exists()) input.delete();
        }
    }

    /** Activate one of the native uCAD multi-step edit modes. */
    public boolean activateNativeEditMode(int modeAction) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            report("ابتدا یک نقشه را در بوم uCAD باز کن.");
            return false;
        }
        int mode;
        switch (modeAction) {
            case NativeBridge.EDIT_MODE_MOVE: mode = 2; break;
            case NativeBridge.EDIT_MODE_TRIM: mode = 3; break;
            case NativeBridge.EDIT_MODE_EXTEND: mode = 4; break;
            case NativeBridge.EDIT_MODE_ROTATE: mode = 5; break;
            case NativeBridge.EDIT_MODE_MIRROR: mode = 6; break;
            default:
                report("حالت ویرایش native معتبر نیست.");
                return false;
        }
        try {
            if (nativeDrawToolActive) engine.nativeDraw(h, 3, 0f, 0f);
            if (nativeMeasureToolActive) engine.nativeMeasure(h, NativeBridge.MEASURE_COMMIT, 0f, 0f);
            engine.nativeEdit(h, 5, 0f, 0f);
            String prompt = engine.nativeEdit(h, modeAction, 0f, 0f);
            nativeDrawToolActive = false;
            activeNativeDrawTool = -1;
            nativeMeasureToolActive = false;
            activeNativeMeasureTool = -1;
            ordinateMode = false;
            alignedDimensionPending = false;
            activeNativeEditMode = mode;
            nativePickMode = true;
            report(prompt == null || prompt.trim().isEmpty()
                    ? "فرمان ویرایش native فعال شد؛ مراحل را روی بوم انجام بده و سپس Finish را بزن."
                    : prompt);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            activeNativeEditMode = -1;
            nativePickMode = false;
            report("فعال‌سازی فرمان ویرایش ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean isNativeEditToolActive() {
        return nativePickMode && activeNativeEditMode > 0;
    }

    public String finishNativeEdit() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return "نقشه‌ای برای ثبت ویرایش وجود ندارد.";
        try {
            String committed = engine.nativeEdit(h, 2, 0f, 0f);
            String applied = engine.nativeApplyEdits(h);
            engine.nativeEdit(h, 5, 0f, 0f);
            nativePickMode = false;
            activeNativeEditMode = -1;
            scheduleFrame();
            return applied != null && !applied.trim().isEmpty() ? applied
                    : (committed == null || committed.trim().isEmpty()
                        ? "ویرایش native ثبت شد." : committed);
        } catch (Throwable error) {
            return "ثبت ویرایش native ناموفق بود: " + error.getMessage();
        }
    }

    public void cancelNativeEdit() {
        long h = handle;
        try { if (h != 0L && drawingLoaded && !released) engine.nativeEdit(h, 5, 0f, 0f); }
        catch (Throwable error) { report("لغو ویرایش native ناموفق بود: " + error.getMessage()); }
        nativePickMode = false;
        activeNativeEditMode = -1;
        scheduleFrame();
        report("فرمان ویرایش لغو شد.");
    }

    /** Delete the currently selected native entity through the uCAD edit queue. */
    public String deleteNativeSelection() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return "نقشه‌ای برای حذف عارضه وجود ندارد.";
        try {
            String queued = engine.nativeEdit(h, 4, 0f, 0f);
            String committed = engine.nativeEdit(h, 2, 0f, 0f);
            String applied = engine.nativeApplyEdits(h);
            engine.nativeEdit(h, 5, 0f, 0f);
            scheduleFrame();
            if (applied != null && !applied.trim().isEmpty()) return applied;
            if (committed != null && !committed.trim().isEmpty()) return committed;
            return queued == null || queued.trim().isEmpty()
                    ? "فرمان حذف به موتور uCAD ارسال شد." : queued;
        } catch (Throwable error) {
            return "حذف عارضه ناموفق بود: " + error.getMessage();
        }
    }

    /** Read editable properties of the object most recently selected by native uCAD. */
    public String getNativeSelectionProperties() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return null;
        try { return engine.nativeSelectionProperties(h); }
        catch (Throwable error) {
            report("خواندن مشخصات عارضه انتخاب‌شده ناموفق بود: " + error.getMessage());
            return null;
        }
    }

    /** Set one native object property; the engine validates the property and value. */
    public boolean setNativeSelectionProperty(String key, String value) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || key == null || key.trim().isEmpty()) return false;
        try {
            boolean accepted = engine.nativeEditSetProperty(h, key.trim(), value == null ? "" : value);
            if (accepted) scheduleFrame();
            return accepted;
        } catch (Throwable error) {
            report("ویرایش مشخصه عارضه ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /** Commit pending native object-property edits through the uCAD edit session. */
    public String applyNativeSelectionEdits() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return "نقشه‌ای برای ثبت ویرایش وجود ندارد.";
        try {
            String result = engine.nativeApplyEdits(h);
            scheduleFrame();
            return result == null || result.trim().isEmpty() ? "ویرایش مشخصات در موتور uCAD ثبت شد." : result;
        } catch (Throwable error) {
            return "ثبت ویرایش عارضه ناموفق بود: " + error.getMessage();
        }
    }

    public boolean beginNativePickMode() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            report("ابتدا یک نقشه را در بوم uCAD باز کن.");
            return false;
        }
        try {
            if (nativeDrawToolActive) engine.nativeDraw(h, 3, 0f, 0f);
            if (nativeMeasureToolActive) engine.nativeMeasure(h, NativeBridge.MEASURE_COMMIT, 0f, 0f);
            nativeDrawToolActive = false;
            activeNativeDrawTool = -1;
            nativeMeasureToolActive = false;
            activeNativeMeasureTool = -1;
            ordinateMode = false;
            engine.nativeEdit(h, 5, 0f, 0f);
            engine.nativeEdit(h, 10, 0f, 0f);
            activeNativeEditMode = 0;
            nativePickMode = true;
            report("انتخاب و ویرایش عارضه فعال شد؛ روی خود عارضه بزن.");
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("فعال‌سازی انتخاب عارضه ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public double nativeDrawTextHeight() {
        long h = handle;
        if (h == 0L || released) return 2.5;
        try {
            double value = engine.nativeDrawTextHeight(h);
            return !Double.isNaN(value) && !Double.isInfinite(value) && value > 0.0 ? value : 2.5;
        } catch (Throwable error) {
            return 2.5;
        }
    }

    /** Start a native text placement; the text is committed at the next map tap. */
    public boolean activateTextPlacement(String text, double height) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || text == null || text.trim().isEmpty()) {
            report("متن یا نقشه برای درج آماده نیست.");
            return false;
        }
        try {
            if (nativeMeasureToolActive) engine.nativeMeasure(h, NativeBridge.MEASURE_COMMIT, 0f, 0f);
            if (nativeDrawToolActive) engine.nativeDraw(h, 3, 0f, 0f);
            if (nativePickMode) engine.nativeEdit(h, 5, 0f, 0f);
            engine.nativeDraw(h, 5, 0f, 0f);
            engine.nativeDrawTool(h, NativeBridge.DRAW_TEXT);
            pendingNativeText = text.trim();
            pendingNativeTextHeight = !Double.isNaN(height) && !Double.isInfinite(height) && height > 0.0 ? height : nativeDrawTextHeight();
            nativePickMode = false;
            activeNativeEditMode = -1;
            nativeMeasureToolActive = false;
            activeNativeMeasureTool = -1;
            ordinateMode = false;
            alignedDimensionPending = false;
            activeNativeDrawTool = NativeBridge.DRAW_TEXT;
            nativeDrawToolActive = true;
            report("متن آماده است؛ محل درج آن را روی نقشه لمس کن.");
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            pendingNativeText = null;
            pendingNativeTextHeight = Double.NaN;
            nativeDrawToolActive = false;
            activeNativeDrawTool = -1;
            report("فعال‌سازی درج متن ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean activateDrawTool(int tool) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            report("ابتدا یک نقشه را در بوم uCAD باز کن.");
            return false;
        }
        if (tool < NativeBridge.DRAW_LINE || tool > NativeBridge.DRAW_POINT) {
            report("شناسهٔ ابزار ترسیم uCAD معتبر نیست.");
            return false;
        }
        try {
            // End other active interaction modes before starting a fresh DrawSession.
            if (nativePickMode) engine.nativeEdit(h, 5, 0f, 0f);
            if (nativeMeasureToolActive) engine.nativeMeasure(h, NativeBridge.MEASURE_COMMIT, 0f, 0f);
            if (nativeDrawToolActive) engine.nativeDraw(h, 3, 0f, 0f);
            // Clear stale hover/preview vertices; this does not delete committed geometry.
            engine.nativeDraw(h, 5, 0f, 0f);
            engine.nativeDrawTool(h, tool);
            pendingNativeText = null;
            pendingNativeTextHeight = Double.NaN;
            nativePickMode = false;
            activeNativeEditMode = -1;
            nativeMeasureToolActive = false;
            activeNativeMeasureTool = -1;
            ordinateMode = false;
            activeNativeDrawTool = tool;
            nativeDrawToolActive = true;
            alignedDimensionPending = false;
            String prompt = engine.nativeDrawPrompt(h);
            report(prompt == null || prompt.isEmpty()
                    ? "ابزار ترسیم uCAD فعال شد؛ روی بوم نقاط را انتخاب کن." : prompt);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            nativeDrawToolActive = false;
            activeNativeDrawTool = -1;
            report("فعال‌سازی ابزار ترسیم ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean activateMeasureTool(int tool) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            report("ابتدا یک نقشه را در بوم uCAD باز کن.");
            return false;
        }
        try {
            if (nativePickMode) engine.nativeEdit(h, 5, 0f, 0f);
            if (nativeDrawToolActive) engine.nativeDraw(h, 3, 0f, 0f);
            if (nativeMeasureToolActive) engine.nativeMeasure(h, NativeBridge.MEASURE_COMMIT, 0f, 0f);
            nativePickMode = false;
            activeNativeEditMode = -1;
            nativeDrawToolActive = false;
            activeNativeDrawTool = -1;
            ordinateMode = false;
            alignedDimensionPending = false;
            engine.nativeMeasureTool(h, tool);
            nativeMeasureToolActive = true;
            activeNativeMeasureTool = tool;
            String labels = engine.nativeMeasureLabels(h);
            report(labels == null || labels.isEmpty()
                    ? "ابزار اندازه‌گیری uCAD فعال شد؛ نقاط را روی بوم انتخاب کن." : labels);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            nativeMeasureToolActive = false;
            activeNativeMeasureTool = -1;
            report("فعال‌سازی اندازه‌گیری ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /** Starts the native point-coordinate measurement mode used by Ordinate. */
    public boolean activateOrdinateTool() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            report("ابتدا یک نقشه را در بوم uCAD باز کن.");
            return false;
        }
        try {
            if (nativePickMode) engine.nativeEdit(h, 5, 0f, 0f);
            if (nativeDrawToolActive) engine.nativeDraw(h, 3, 0f, 0f);
            if (nativeMeasureToolActive) engine.nativeMeasure(h, NativeBridge.MEASURE_COMMIT, 0f, 0f);
            engine.nativeMeasure(h, NativeBridge.MEASURE_CLEAR, 0f, 0f);
            engine.nativeMeasureTool(h, NativeBridge.MEASURE_POINT);
            nativePickMode = false;
            activeNativeEditMode = -1;
            nativeDrawToolActive = false;
            activeNativeDrawTool = -1;
            nativeMeasureToolActive = true;
            activeNativeMeasureTool = NativeBridge.MEASURE_POINT;
            ordinateMode = true;
            alignedDimensionPending = false;
            report("Ordinate فعال شد؛ نوک نشانگر را روی نقطهٔ موردنظر ببر و لمس کن.");
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            nativeMeasureToolActive = false;
            activeNativeMeasureTool = -1;
            ordinateMode = false;
            report("فعال‌سازی Ordinate ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /** Start Aligned as a fresh native distance measurement, then commit it as a dimension. */
    public boolean activateAlignedDimensionTool() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            report("ابتدا یک نقشه را در بوم uCAD باز کن.");
            return false;
        }
        try {
            if (nativePickMode) engine.nativeEdit(h, 5, 0f, 0f);
            if (nativeDrawToolActive) engine.nativeDraw(h, 3, 0f, 0f);
            if (nativeMeasureToolActive) engine.nativeMeasure(h, NativeBridge.MEASURE_COMMIT, 0f, 0f);
            engine.nativeMeasure(h, NativeBridge.MEASURE_CLEAR, 0f, 0f);
            engine.nativeMeasureTool(h, NativeBridge.MEASURE_DISTANCE);
            nativePickMode = false;
            activeNativeEditMode = -1;
            nativeDrawToolActive = false;
            activeNativeDrawTool = -1;
            nativeMeasureToolActive = true;
            activeNativeMeasureTool = NativeBridge.MEASURE_DISTANCE;
            ordinateMode = false;
            alignedDimensionPending = true;
            String labels = engine.nativeMeasureLabels(h);
            report(labels == null || labels.isEmpty()
                    ? "Aligned فعال شد؛ دو نقطهٔ ابتدا و انتهای اندازه را انتخاب کن."
                    : "Aligned فعال شد؛ " + labels);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            alignedDimensionPending = false;
            nativeMeasureToolActive = false;
            activeNativeMeasureTool = -1;
            report("فعال‌سازی Aligned ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    private void commitAlignedDimensionIfReady() {
        if (!alignedDimensionPending || !isDrawingLoaded()) return;
        try {
            if (engine.nativeMeasureToDimension(handle)) {
                alignedDimensionPending = false;
                report("اندازه‌گذاری Aligned ثبت شد.");
                scheduleFrame();
            }
        } catch (Throwable error) {
            alignedDimensionPending = false;
            report("ثبت اندازه‌گذاری Aligned ناموفق بود: " + error.getMessage());
        }
    }

    /** Convert an already completed native measurement into a persistent aligned dimension. */
    public boolean convertLastMeasurementToAlignedDimension() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            report("ابتدا یک نقشه را در بوم uCAD باز کن.");
            return false;
        }
        try {
            boolean converted = engine.nativeMeasureToDimension(h);
            if (converted) {
                report("اندازه‌گذاری Aligned به عارضهٔ نقشه تبدیل شد.");
                scheduleFrame();
            } else {
                report("برای Aligned ابتدا یک اندازه‌گیری معتبر روی نقشه ایجاد کن.");
            }
            return converted;
        } catch (Throwable error) {
            report("تبدیل Aligned ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean finishNativeMeasurement() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || !nativeMeasureToolActive) {
            report("اندازه‌گیری فعالی برای ثبت وجود ندارد.");
            return false;
        }
        try {
            synchronized (nativeDrawLock) {
                engine.nativeMeasure(h, NativeBridge.MEASURE_COMMIT, 0f, 0f);
            }
            commitAlignedDimensionIfReady();
            nativeMeasureToolActive = false;
            activeNativeMeasureTool = -1;
            ordinateMode = false;
            String labels = engine.nativeMeasureLabels(h);
            report(labels == null || labels.trim().isEmpty()
                    ? "اندازه‌گیری در نقشه ثبت شد." : labels);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("ثبت اندازه‌گیری native ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public void clearNativeMeasurements() {
        ordinateMode = false;
        nativeMeasureToolActive = false;
        activeNativeMeasureTool = -1;
        long h = handle;
        if (h == 0L || !drawingLoaded || released) { report("نقشه‌ای برای پاک‌کردن اندازه‌گیری‌ها باز نیست."); return; }
        try {
            engine.nativeMeasure(h, NativeBridge.MEASURE_CLEAR, 0f, 0f);
            report("اندازه‌گیری‌های موقت uCAD پاک شدند.");
            scheduleFrame();
        } catch (Throwable error) { report("پاک‌کردن اندازه‌گیری‌ها ناموفق بود: " + error.getMessage()); }
    }

    /** Adds a survey coordinate as a typed vertex to the active native line/polyline tool. */
    public String appendNativeSurveyVertex(double easting, double northing) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || !nativeDrawToolActive) {
            return "ابزار پلی‌لاین native برای اتصال برداشت فعال نیست.";
        }
        try {
            String typed;
            String committed;
            synchronized (nativeDrawLock) {
                typed = engine.nativeDrawTyped(h, easting, northing);
                committed = engine.nativeDraw(h, 1, 0f, 0f);
            }
            scheduleFrame();
            if (committed != null && !committed.trim().isEmpty()) return committed;
            if (typed != null && !typed.trim().isEmpty()) return typed;
            String prompt = engine.nativeDrawPrompt(h);
            return prompt == null ? "" : prompt;
        } catch (Throwable error) {
            return "اتصال نقطه برداشت به پلی‌لاین native ناموفق بود: " + error.getMessage();
        }
    }

    public boolean isNativeMeasureToolActive() {
        return nativeMeasureToolActive;
    }

    public boolean isNativePolylineToolActive() {
        return nativeDrawToolActive && activeNativeDrawTool == NativeBridge.DRAW_POLYLINE;
    }

    public boolean finishNativeDraw() {
        long h = handle;
        if (activeNativeDrawTool == NativeBridge.DRAW_TEXT && pendingNativeText != null) {
            pendingNativeText = null;
            pendingNativeTextHeight = Double.NaN;
            nativeDrawToolActive = false;
            activeNativeDrawTool = -1;
            report("درج متن پیش از انتخاب محل لغو شد.");
            return true;
        }
        if (h == 0L || !drawingLoaded || released) {
            report("برای پایان ترسیم، ابتدا نقشه‌ای در uCAD باز کن.");
            return false;
        }
        try {
            String result;
            synchronized (nativeDrawLock) {
                result = engine.nativeDraw(h, 3, 0f, 0f);
            }
            nativeDrawToolActive = false;
            activeNativeDrawTool = -1;
            String prompt = engine.nativeDrawPrompt(h);
            report(result != null && !result.trim().isEmpty() ? result :
                    (prompt == null || prompt.trim().isEmpty() ? "ترسیم در موتور uCAD پایان یافت." : prompt));
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("پایان ترسیم native ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean cancelNativeDraw() {
        long h = handle;
        pendingNativeText = null;
        pendingNativeTextHeight = Double.NaN;
        if (h == 0L || !drawingLoaded || released) return false;
        try {
            synchronized (nativeDrawLock) {
                engine.nativeDraw(h, 5, 0f, 0f);
            }
            nativeDrawToolActive = false;
            activeNativeDrawTool = -1;
            report("ترسیم جاری لغو شد؛ نقشهٔ ثبت‌شده حفظ شد.");
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("لغو ترسیم native ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean undoNative(boolean redo) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) { report("نقشه‌ای برای Undo/Redo در uCAD باز نیست."); return false; }
        try {
            if (nativeDrawToolActive && !redo) {
                String result;
                String prompt;
                synchronized (nativeDrawLock) {
                    result = engine.nativeDraw(h, 4, 0f, 0f);
                    prompt = engine.nativeDrawPrompt(h);
                }
                report(result != null && !result.trim().isEmpty() ? result :
                        (prompt == null || prompt.trim().isEmpty() ? "آخرین رأس ترسیم برگشت داده شد." : prompt));
            } else if (nativeMeasureToolActive && !redo) {
                String result;
                String labels;
                synchronized (nativeDrawLock) {
                    result = engine.nativeMeasure(h, 3, 0f, 0f);
                    labels = engine.nativeMeasureLabels(h);
                }
                report(result != null && !result.trim().isEmpty() ? result :
                        (labels == null || labels.trim().isEmpty() ? "آخرین نقطه اندازه‌گیری برگشت داده شد." : labels));
            } else {
                engine.nativeUndo(h, redo);
                report(redo ? "Redo در موتور uCAD اجرا شد." : "Undo در موتور uCAD اجرا شد.");
            }
            scheduleFrame();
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

    public boolean nativeGpsNeedsCrs() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return true;
        try { return engine.nativeLocationNeedsCrs(h); }
        catch (Throwable error) {
            report("بررسی سیستم مختصات GPS ناموفق بود: " + error.getMessage());
            return true;
        }
    }

    public boolean updateNativeGps(double latitude, double longitude, double accuracyMeters) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return false;
        try {
            if (engine.nativeLocationNeedsCrs(h)) {
                report("GPS دریافت شد، اما نقشه سیستم مختصات معتبر ندارد؛ EPSG نقشه را تعیین کن.");
                return false;
            }
            double accuracy = Double.isFinite(accuracyMeters) && accuracyMeters > 0.0
                    ? Math.max(0.5, Math.min(accuracyMeters, 10000.0)) : 5.0;
            boolean accepted = engine.nativeSetLocation(h, latitude, longitude, accuracy);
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

    /** Changes visibility for one named layer using the bridge's explicit layer-set API. */
    public boolean setNativeLayerVisibility(String name, boolean visible) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || name == null || name.trim().isEmpty()) return false;
        try {
            boolean ok = engine.nativeLayersOn(h, new String[]{name.trim()}, visible);
            report(ok
                    ? (visible ? "لایه «" + name + "» روشن شد." : "لایه «" + name + "» خاموش شد.")
                    : "تغییر وضعیت لایه انجام نشد؛ نام لایه را بررسی کن.");
            if (ok) scheduleFrame();
            return ok;
        } catch (Throwable error) {
            report("تغییر وضعیت لایه ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /** Toggle native uCAD lock state for one layer. */
    public boolean toggleNativeLayerLocked(String name) {
        long h=handle;
        if(h==0L || !drawingLoaded || released || name==null || name.trim().isEmpty()) return false;
        try {
            if(!engine.nativeLayerActionAllowed(h,name.trim(),NativeBridge.LAYER_TOGGLE_LOCKED)) return false;
            boolean ok=engine.nativeLayerAction(h,name.trim(),NativeBridge.LAYER_TOGGLE_LOCKED);
            if(ok) scheduleFrame();
            return ok;
        } catch(Throwable error) { report("تغییر قفل لایه ناموفق بود: "+error.getMessage()); return false; }
    }

    public String renameNativeLayer(String from, String to) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return "نقشه‌ای در uCAD باز نیست.";
        try {
            String result = engine.nativeRenameLayer(h, from, to);
            scheduleFrame();
            return result == null || result.isEmpty() ? "درخواست تغییر نام لایه ارسال شد." : result;
        } catch (Throwable error) { return "تغییر نام لایه ناموفق بود: " + error.getMessage(); }
    }

    public String deleteNativeLayer(String name) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return "نقشه‌ای در uCAD باز نیست.";
        try {
            String result = engine.nativeDeleteLayer(h, name);
            scheduleFrame();
            return result == null || result.isEmpty() ? "درخواست حذف لایه ارسال شد." : result;
        } catch (Throwable error) { return "حذف لایه ناموفق بود: " + error.getMessage(); }
    }

    public boolean setNativeLayerColor(String name, int aci) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || (aci < 1 || aci > 255)) return false;
        try {
            boolean ok = engine.nativeSetLayerColor(h, name, aci);
            if (ok) scheduleFrame();
            return ok;
        } catch (Throwable error) {
            report("تغییر رنگ لایه ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /** Applies a documented uCAD layer action after checking engine permission. */
    public boolean applyNativeLayerAction(String name, int action) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || name == null || name.trim().isEmpty()) return false;
        try {
            if (!engine.nativeLayerActionAllowed(h, name.trim(), action)) {
                report("این عملیات برای لایهٔ انتخاب‌شده مجاز نیست.");
                return false;
            }
            boolean ok = engine.nativeLayerAction(h, name.trim(), action);
            if (ok) scheduleFrame();
            else report("موتور uCAD عملیات لایه را نپذیرفت.");
            return ok;
        } catch (Throwable error) {
            report("عملیات لایه ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /** Sets the native layer lineweight in the engine's documented integer unit. */
    public boolean setNativeLayerLineweight(String name, int lineweight) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || name == null || name.trim().isEmpty()
                || lineweight < 0 || lineweight > 211) return false;
        try {
            boolean ok = engine.nativeSetLayerLineweight(h, name.trim(), lineweight);
            if (ok) scheduleFrame();
            return ok;
        } catch (Throwable error) {
            report("تغییر ضخامت خط لایه ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean isolateNativeLayer(String name) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return false;
        try {
            boolean ok = engine.nativeLayerAction(h, name, NativeBridge.LAYER_ISOLATE);
            if (ok) scheduleFrame();
            return ok;
        } catch (Throwable error) {
            report("ایزوله‌کردن لایه ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean showAllNativeLayers() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return false;
        try {
            boolean ok = engine.nativeLayerAction(h, "", NativeBridge.LAYER_SHOW_ALL);
            if (ok) scheduleFrame();
            return ok;
        } catch (Throwable error) {
            report("نمایش همه لایه‌ها ناموفق بود: " + error.getMessage());
            return false;
        }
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

    public void fitView() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            report("هنوز نقشه‌ای در بوم uCAD بارگذاری نشده است.");
            return;
        }
        try {
            engine.nativeFitView(h);
            scheduleFrame();
        } catch (Throwable error) {
            report("نمایش کامل نقشه ناموفق بود: " + error.getMessage());
        }
    }

    private boolean handleTouch(MotionEvent event) {
        if (nativePickMode) {
            long h = handle;
            try {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                    case MotionEvent.ACTION_MOVE:
                        engine.nativeEdit(h, 1, event.getX(), event.getY());
                        scheduleFrame();
                        break;
                    case MotionEvent.ACTION_UP:
                        engine.nativeEdit(h, 1, event.getX(), event.getY());
                        String selected = engine.nativeEdit(h, 0, event.getX(), event.getY());
                        if (activeNativeEditMode == 0) {
                            String properties = engine.nativeSelectionProperties(h);
                            nativePickMode = false;
                            activeNativeEditMode = -1;
                            if (properties != null && !properties.trim().isEmpty()) {
                                report("NATIVE_SELECTION:" + properties);
                            } else {
                                report(selected != null && !selected.trim().isEmpty()
                                        ? selected : "عارضه‌ای در محل انتخاب‌شده پیدا نشد.");
                            }
                        } else {
                            report(selected == null || selected.trim().isEmpty()
                                    ? "نقطهٔ ویرایش انتخاب شد؛ مرحلهٔ بعد را انجام بده یا Finish را بزن."
                                    : selected);
                        }
                        scheduleFrame();
                        break;
                    case MotionEvent.ACTION_CANCEL:
                        engine.nativeEdit(h, 5, 0f, 0f);
                        nativePickMode = false;
                        activeNativeEditMode = -1;
                        report("فرمان ویرایش لغو شد.");
                        break;
                    default:
                        break;
                }
            } catch (Throwable error) {
                nativePickMode = false;
                activeNativeEditMode = -1;
                report("ورودی ویرایش native ناموفق بود: " + error.getMessage());
            }
            return true;
        }

        long h = handle;
        if (h == 0L || !drawingLoaded || released) return true;
        int action = event.getActionMasked();
        int index = event.getActionIndex();

        // Drawing tools use native DrawSession events; nativeTouch is only the camera gesture path.
        if (nativeDrawToolActive) {
            if (activeNativeDrawTool == NativeBridge.DRAW_TEXT && pendingNativeText != null) {
                try {
                    switch (action) {
                        case MotionEvent.ACTION_DOWN:
                        case MotionEvent.ACTION_MOVE:
                            engine.nativeDraw(h, 0, event.getX(0), event.getY(0));
                            break;
                        case MotionEvent.ACTION_UP:
                            engine.nativeDraw(h, 0, event.getX(0), event.getY(0));
                            boolean placed = engine.nativeDrawText(h, pendingNativeText, pendingNativeTextHeight);
                            pendingNativeText = null;
                            pendingNativeTextHeight = Double.NaN;
                            nativeDrawToolActive = false;
                            activeNativeDrawTool = -1;
                            report(placed ? "متن در نقشه درج شد." : "موتور uCAD درج متن را نپذیرفت.");
                            scheduleFrame();
                            break;
                        case MotionEvent.ACTION_CANCEL:
                            pendingNativeText = null;
                            pendingNativeTextHeight = Double.NaN;
                            nativeDrawToolActive = false;
                            activeNativeDrawTool = -1;
                            report("درج متن لغو شد.");
                            break;
                        default:
                            break;
                    }
                } catch (Throwable error) {
                    pendingNativeText = null;
                    pendingNativeTextHeight = Double.NaN;
                    nativeDrawToolActive = false;
                    activeNativeDrawTool = -1;
                    report("درج متن ناموفق بود: " + error.getMessage());
                }
                return true;
            }
            try {
                synchronized (nativeDrawLock) {
                    switch (action) {
                        case MotionEvent.ACTION_DOWN:
                            singlePointerActive = true;
                            if (activeNativeDrawTool == NativeBridge.DRAW_PEN) {
                                engine.nativeDraw(h, 6, event.getX(0), event.getY(0));
                            } else {
                                engine.nativeDraw(h, 0, event.getX(0), event.getY(0));
                            }
                            break;
                        case MotionEvent.ACTION_MOVE:
                            if (singlePointerActive && event.getPointerCount() == 1) {
                                if (activeNativeDrawTool == NativeBridge.DRAW_PEN) {
                                    engine.nativeDraw(h, 7, event.getX(0), event.getY(0));
                                } else {
                                    engine.nativeDraw(h, 0, event.getX(0), event.getY(0));
                                }
                            }
                            break;
                        case MotionEvent.ACTION_UP:
                            if (singlePointerActive) {
                                if (activeNativeDrawTool == NativeBridge.DRAW_PEN) {
                                    engine.nativeDraw(h, 8, event.getX(0), event.getY(0));
                                } else {
                                    commitNativeDrawPoint(h, event.getX(0), event.getY(0));
                                }
                            }
                            singlePointerActive = false;
                            break;
                        case MotionEvent.ACTION_CANCEL:
                            singlePointerActive = false;
                            break;
                        case MotionEvent.ACTION_POINTER_DOWN:
                            singlePointerActive = false;
                            report("برای ترسیم، یک انگشت را روی نقشه نگه دار؛ برای پایان از فرمان «پایان خط» استفاده کن.");
                            break;
                        default:
                            break;
                    }
                }
                scheduleFrame();
            } catch (Throwable error) {
                report("ورودی ترسیم native ناموفق بود: " + error.getClass().getSimpleName()
                        + " — " + error.getMessage());
            }
            return true;
        }

        // MeasureSession has its own event API: hover=0 and tap=5.
        if (nativeMeasureToolActive) {
            try {
                synchronized (nativeDrawLock) {
                    switch (action) {
                        case MotionEvent.ACTION_DOWN:
                            singlePointerActive = true;
                            engine.nativeMeasure(h, 0, event.getX(0), event.getY(0));
                            break;
                        case MotionEvent.ACTION_MOVE:
                            if (singlePointerActive && event.getPointerCount() == 1) {
                                float qx = event.getX(0);
                                float qy = event.getY(0);
                                engine.nativeMeasure(h, 0, qx, qy);
                                if (ordinateMode && (Float.isNaN(lastOrdinateQueryX)
                                        || Math.hypot(qx - lastOrdinateQueryX, qy - lastOrdinateQueryY) >= 3.0)) {
                                    lastOrdinateQueryX = qx;
                                    lastOrdinateQueryY = qy;
                                    String live = engine.nativeQueryPoint(h, qx, qy);
                                    if (live != null && !live.trim().isEmpty()) report("ORDINATE_LIVE:" + live);
                                }
                            }
                            break;
                        case MotionEvent.ACTION_UP:
                            if (singlePointerActive) {
                                engine.nativeMeasure(h, 0, event.getX(0), event.getY(0));
                                String measureResult = engine.nativeMeasure(h, 5, event.getX(0), event.getY(0));
                                String measureLabels = engine.nativeMeasureLabels(h);
                                if (ordinateMode) {
                                    lastOrdinateQueryX = Float.NaN;
                                    lastOrdinateQueryY = Float.NaN;
                                    String pointInfo = engine.nativeQueryPoint(h, event.getX(0), event.getY(0));
                                    if (pointInfo != null && !pointInfo.trim().isEmpty()) {
                                        report("ORDINATE_RESULT:" + pointInfo);
                                    } else if (measureLabels != null && !measureLabels.trim().isEmpty()) {
                                        report("ORDINATE_RESULT:" + measureLabels);
                                    } else {
                                        report("ORDINATE_RESULT:" + (measureResult == null
                                                ? "مختصات این محل برگردانده نشد." : measureResult));
                                    }
                                } else if (measureResult != null && !measureResult.trim().isEmpty()) {
                                    report(measureResult);
                                } else {
                                    report(measureLabels == null || measureLabels.trim().isEmpty()
                                            ? "اندازه‌گیری native انجام شد." : measureLabels);
                                }
                                commitAlignedDimensionIfReady();
                            }
                            singlePointerActive = false;
                            break;
                        case MotionEvent.ACTION_CANCEL:
                            singlePointerActive = false;
                            lastOrdinateQueryX = Float.NaN;
                            lastOrdinateQueryY = Float.NaN;
                            break;
                        case MotionEvent.ACTION_POINTER_DOWN:
                            singlePointerActive = false;
                            report("برای اندازه‌گیری، هر بار یک نقطه را با یک انگشت انتخاب کن.");
                            break;
                        default:
                            break;
                    }
                }
                scheduleFrame();
            } catch (Throwable error) {
                report("ورودی اندازه‌گیری native ناموفق بود: " + error.getClass().getSimpleName()
                        + " — " + error.getMessage());
            }
            return true;
        }

        scaleDetector.onTouchEvent(event);
        try {
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    singlePointerActive = true;
                    sendTouch(PHASE_BEGAN, event, 0);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (singlePointerActive && event.getPointerCount() == 1
                            && !scaleDetector.isInProgress()) {
                        sendTouch(PHASE_MOVED, event, 0);
                        if (ordinateMode) {
                            float qx = event.getX(0);
                            float qy = event.getY(0);
                            if (Float.isNaN(lastOrdinateQueryX)
                                    || Math.hypot(qx - lastOrdinateQueryX, qy - lastOrdinateQueryY) >= 3.0) {
                                lastOrdinateQueryX = qx;
                                lastOrdinateQueryY = qy;
                                try {
                                    String live = engine.nativeQueryPoint(handle, qx, qy);
                                    if (live != null && !live.trim().isEmpty()) report("ORDINATE_LIVE:" + live);
                                } catch (Throwable error) {
                                    report("ORDINATE_LIVE:خواندن مختصات زنده ناموفق بود: " + error.getMessage());
                                }
                            }
                        }
                    }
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
                    if (singlePointerActive) {
                        sendTouch(PHASE_ENDED, event, 0);
                        if (ordinateMode) {
                            lastOrdinateQueryX = Float.NaN;
                            lastOrdinateQueryY = Float.NaN;
                            try {
                                String pointInfo = engine.nativeQueryPoint(handle, event.getX(0), event.getY(0));
                                if (pointInfo != null && !pointInfo.trim().isEmpty()) report("ORDINATE_RESULT:" + pointInfo);
                                else {
                                    String labels = engine.nativeMeasureLabels(handle);
                                    report(labels == null || labels.trim().isEmpty()
                                            ? "ORDINATE_RESULT:موتور native برای این محل مختصات برنگرداند."
                                            : "ORDINATE_RESULT:" + labels);
                                }
                            } catch (Throwable error) {
                                report("ORDINATE_RESULT:خواندن مختصات ناموفق بود: " + error.getMessage());
                            }
                        }
                        commitAlignedDimensionIfReady();
                    }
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
        return true;
    }
    /**
     * Match the proven uCAD screen-input sequence: update hover, then tap.
     * drawTap consumes the last hover coordinate and advances the active
     * LINE/POLYLINE command. drawCommit is reserved for typed coordinates;
     * sending it after a screen tap can commit/advance twice.
     */
    private void commitNativeDrawPoint(long h, float x, float y) {
        engine.nativeDraw(h, 0, x, y);
        String tapResult = engine.nativeDraw(h, 9, x, y);
        String prompt = engine.nativeDrawPrompt(h);
        if (tapResult != null && !tapResult.trim().isEmpty()) {
            report(tapResult);
        } else if (prompt != null && !prompt.trim().isEmpty()) {
            report(prompt);
        }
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
            if (pendingUri != null || pendingFile != null) startPendingOpenIfReady();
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
