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
import java.util.ArrayDeque;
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
    private volatile String fontDirectory;
    private volatile boolean released;
    private boolean frameScheduled;
    private volatile boolean drawFrameDiagnosticPending;
    private final ArrayDeque<String> drawDiagnosticHistory = new ArrayDeque<>();
    private boolean singlePointerActive;
    private volatile boolean nativePickMode;
    private volatile boolean nativeDeleteMode;
    private volatile int activeDrawTool = -1;
    private volatile int surveyDrawInputSequence;
    private volatile int activeMeasureTool = -1;
    private boolean multiTouchDuringGesture;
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
        setLongClickable(true);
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
            if (handle != 0L) {
                // Keep the native canvas on the drawing workspace, not its sample/welcome panel.
                try { engine.nativeSetSampleOpen(handle, false); } catch (Throwable ignored) { }
                applyDefaultFontDirectory();
            }
            report(handle != 0L ? "بوم native uCAD آماده است؛ فایل DWG/DXF را باز کنید."
                    : "ساخت نمونه موتور uCAD ناموفق بود.");
        } catch (Throwable error) {
            report("راه‌اندازی موتور uCAD ناموفق بود: " + error.getClass().getSimpleName()
                    + " — " + error.getMessage());
        }
    }

    /** Configure uCAD to load CAD fonts from the app-managed copy of the user's selected folder. */
    public void setFontDirectory(String directory) {
        long h = handle;
        if (h == 0L || released || directory == null || directory.trim().isEmpty()) return;
        try {
            fontDirectory = directory;
            engine.nativeSetFontDir(h, directory);
            engine.nativeSetSymbolFontDir(directory);
            scheduleFrame();
        } catch (Throwable error) {
            report("تنظیم پوشه فونت‌های CAD ناموفق بود: " + error.getMessage());
        }
    }

    private void applyDefaultFontDirectory() {
        java.io.File base = activity.getExternalFilesDir(null);
        if (base == null) base = activity.getFilesDir();
        java.io.File fonts = new java.io.File(base, "Fonts");
        if (!fonts.exists()) fonts.mkdirs();
        setFontDirectory(fonts.getAbsolutePath());
    }

    public void openDrawing(Uri uri, String fileName) {
        if (uri == null || released || handle == 0L) {
            report("موتور uCAD آماده نیست؛ امکان بازکردن فایل وجود ندارد.");
            return;
        }
        openGeneration++;
        activeDrawTool = -1;
        activeMeasureTool = -1;
        nativePickMode = false;
        nativeDeleteMode = false;
        ordinateMode = false;
        alignedDimensionPending = false;
        pendingUri = uri;
        pendingFile = null;
        pendingFileName = fileName == null ? "drawing.dwg" : fileName;
        drawingLoaded = false;
        report("فایل انتخاب شد؛ در انتظار آماده‌شدن سطح native uCAD…");
        startPendingOpenIfReady();
    }

    public void openDrawingFile(java.io.File file, String fileName) {
        if (file == null || !file.isFile() || released || handle == 0L) {
            report("فایل Drawing ذخیره‌شده پیدا نشد.");
            return;
        }
        openGeneration++;
        activeDrawTool = -1;
        activeMeasureTool = -1;
        nativePickMode = false;
        nativeDeleteMode = false;
        ordinateMode = false;
        alignedDimensionPending = false;
        pendingUri = null;
        pendingFile = file;
        pendingFileName = fileName == null ? file.getName() : fileName;
        drawingLoaded = false;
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
                // Rebind both per-canvas and global symbol-font paths immediately
                // before parsing each DWG/DXF. The native engine resolves SHX
                // references while opening the drawing, not only while painting.
                String fonts = fontDirectory;
                if (fonts != null && !fonts.trim().isEmpty()) {
                    engine.nativeSetFontDir(handle, fonts);
                    engine.nativeSetSymbolFontDir(fonts);
                }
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

    /** World extents of the exact native viewport, used by Surveying Pro's legacy touch tools. */
    public double[] getNativeVisibleWorldBounds() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return null;
        try {
            double[] bounds = engine.nativeVisibleWorld(h);
            return bounds != null && bounds.length >= 4 ? bounds : null;
        } catch (Throwable error) {
            report("خواندن محدوده مختصات بوم uCAD ناموفق بود: " + error.getMessage());
            return null;
        }
    }

    /**
     * Convert overlay-local screen coordinates through the engine's own
     * world-to-screen transform. Newton iteration inverts the native transform,
     * including viewport scale/rotation, instead of assuming a rectangular
     * linear mapping from visible extents.
     */
    public double[] nativeScreenToWorld(float screenX, float screenY) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || !surfaceReady
                || getWidth() <= 0 || getHeight() <= 0
                || !Float.isFinite(screenX) || !Float.isFinite(screenY)) return null;
        try {
            double[] bounds = engine.nativeVisibleWorld(h);
            if (bounds == null || bounds.length < 4) return null;
            double minX = Math.min(bounds[0], bounds[2]);
            double maxX = Math.max(bounds[0], bounds[2]);
            double minY = Math.min(bounds[1], bounds[3]);
            double maxY = Math.max(bounds[1], bounds[3]);
            if (!Double.isFinite(minX) || !Double.isFinite(maxX)
                    || !Double.isFinite(minY) || !Double.isFinite(maxY)
                    || maxX - minX <= 1e-12 || maxY - minY <= 1e-12) return null;
            double wx = (minX + maxX) * 0.5;
            double wy = (minY + maxY) * 0.5;
            for (int i = 0; i < 12; i++) {
                float[] p = engine.nativeWorldToScreen(h, wx, wy);
                if (p == null || p.length < 2 || !Float.isFinite(p[0]) || !Float.isFinite(p[1])) return null;
                double ex = screenX - p[0];
                double ey = screenY - p[1];
                if (Math.hypot(ex, ey) <= 0.35) return new double[]{wx, wy, 0.0};
                double stepX = Math.max((maxX - minX) * 1e-6, 1e-5);
                double stepY = Math.max((maxY - minY) * 1e-6, 1e-5);
                float[] px = engine.nativeWorldToScreen(h, wx + stepX, wy);
                float[] py = engine.nativeWorldToScreen(h, wx, wy + stepY);
                if (px == null || py == null || px.length < 2 || py.length < 2) return null;
                double a = (px[0] - p[0]) / stepX;
                double c = (px[1] - p[1]) / stepX;
                double b = (py[0] - p[0]) / stepY;
                double d = (py[1] - p[1]) / stepY;
                double det = a * d - b * c;
                if (!Double.isFinite(det) || Math.abs(det) < 1e-15) return null;
                double dx = (d * ex - b * ey) / det;
                double dy = (-c * ex + a * ey) / det;
                if (!Double.isFinite(dx) || !Double.isFinite(dy)
                        || Math.abs(dx) > (maxX - minX) * 2.0
                        || Math.abs(dy) > (maxY - minY) * 2.0) return null;
                wx += dx;
                wy += dy;
            }
            float[] check = engine.nativeWorldToScreen(h, wx, wy);
            if (check != null && check.length >= 2
                    && Math.hypot(screenX - check[0], screenY - check[1]) <= 1.5) {
                return new double[]{wx, wy, 0.0};
            }
            return null;
        } catch (Throwable error) {
            report("تبدیل مختصات با ماتریس واقعی uCAD ناموفق بود: " + error.getMessage());
            return null;
        }
    }

    public float[] nativeWorldToScreenPoint(double worldX, double worldY) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return null;
        try {
            float[] point = engine.nativeWorldToScreen(h, worldX, worldY);
            return point != null && point.length >= 2 ? point : null;
        } catch (Throwable error) {
            report("تبدیل مختصات نمایشی uCAD ناموفق بود: " + error.getMessage());
            return null;
        }
    }

    /**
     * Return the two world points currently used by uCAD's native draw preview.
     * nativeDrawDynamic() exposes the engine-projected screen endpoints in
     * slots [1,2] and [3,4]; invert them with the same native viewport transform.
     * This captures actual SnapCursor output rather than the unsnapped finger point.
     */
    public double[][] nativeDrawDynamicWorldPoints() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || !surfaceReady) return null;
        try {
            double[] dynamic = engine.nativeDrawDynamic(h);
            if (dynamic == null || dynamic.length < 5
                    || !Double.isFinite(dynamic[1]) || !Double.isFinite(dynamic[2])
                    || !Double.isFinite(dynamic[3]) || !Double.isFinite(dynamic[4])) return null;
            double[] first = nativeScreenToWorld((float) dynamic[1], (float) dynamic[2]);
            double[] second = nativeScreenToWorld((float) dynamic[3], (float) dynamic[4]);
            if (first == null || second == null) return null;
            return new double[][]{first, second};
        } catch (Throwable error) {
            report("خواندن نقاط Snap واقعی DrawSession ناموفق بود: " + error.getMessage());
            return null;
        }
    }

    public void refreshAfterSurveyToolImport() { scheduleFrame(); }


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
                boolean stillLoaded = engine.nativeHasDrawing(h);
                if (!stillLoaded) throw new IOException("موتور پس از ذخیره، وضعیت نقشه را تأیید نکرد.");
                engine.nativeMarkSaved(h);
                final String message = (result == null || result.trim().isEmpty())
                        ? "نقشه در " + fileName + " ذخیره شد."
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
     * then enter this same native drawing rather than a parallel PlotView model.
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
            activeDrawTool = -1;
            activeMeasureTool = -1;
            alignedDimensionPending = false;
            ordinateMode = false;
            nativePickMode = false;
            nativeDeleteMode = false;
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
    /**
     * Imports a vector and verifies that the active native drawing exports a
     * new LineString on the requested layer. A JNI call or empty message alone
     * is never treated as proof of entity creation.
     */
    public String importSurveyGeoJson(String geoJson, String layerName) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            return "نقشه uCAD آماده نیست؛ هیچ هندسه‌ای ثبت نشد.";
        }
        final String targetLayer = layerName == null || layerName.trim().isEmpty()
                ? "Surveying Pro" : layerName.trim();
        java.io.File input = null;
        try {
            int before = countExportedLineFeatures(h, targetLayer);
            if (before < 0) return "ENTITY_NOT_VERIFIED: خروجی پایهٔ نقشه قابل بررسی نبود؛ رأس‌ها حفظ شدند.";
            input = java.io.File.createTempFile("survey-vector-", ".geojson", getContext().getCacheDir());
            try (java.io.FileOutputStream output = new java.io.FileOutputStream(input)) {
                output.write(geoJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                output.flush();
                output.getFD().sync();
            }
            String nativeResult = engine.nativeImportVector(h, input.getAbsolutePath(), targetLayer, false);
            scheduleFrame();
            int after = countExportedLineFeatures(h, targetLayer);
            if (after > before) {
                return "ENTITY_VERIFIED: موجودیت برداری جدید در خروجی Drawing موتور دیده شد."
                        + " | layer=" + targetLayer + " | before=" + before + " | after=" + after
                        + (nativeResult == null || nativeResult.trim().isEmpty() ? "" : " | native=" + nativeResult);
            }
            return "ENTITY_NOT_VERIFIED: موتور درخواست ورود را دریافت کرد، اما موجودیت جدید در خروجی Drawing تأیید نشد."
                    + " | layer=" + targetLayer + " | before=" + before + " | after=" + after
                    + (nativeResult == null || nativeResult.trim().isEmpty() ? "" : " | native=" + nativeResult);
        } catch (Throwable error) {
            return "ENTITY_NOT_VERIFIED: ورود/تأیید هندسه ناموفق بود: "
                    + error.getClass().getSimpleName() + " — " + error.getMessage();
        } finally {
            if (input != null && input.exists()) input.delete();
        }
    }

    /** Count only exported LineString features belonging to the target CAD layer. */
    private int countExportedLineFeatures(long h, String targetLayer) {
        java.io.File exported = null;
        try {
            exported = java.io.File.createTempFile("survey-verify-", ".geojson", getContext().getCacheDir());
            String message = engine.nativeExportGis(h, exported.getAbsolutePath(), 0);
            if (!exported.isFile() || exported.length() == 0L) return -1;
            StringBuilder json = new StringBuilder((int)Math.min(exported.length(), 4L * 1024L * 1024L));
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(exported),
                            java.nio.charset.StandardCharsets.UTF_8))) {
                char[] buffer = new char[8192];
                int n;
                while ((n = reader.read(buffer)) != -1) json.append(buffer, 0, n);
            }
            org.json.JSONObject root = new org.json.JSONObject(json.toString());
            org.json.JSONArray features = root.optJSONArray("features");
            if (features == null) return -1;
            int count = 0;
            for (int i = 0; i < features.length(); i++) {
                org.json.JSONObject feature = features.optJSONObject(i);
                if (feature == null) continue;
                org.json.JSONObject geometry = feature.optJSONObject("geometry");
                org.json.JSONObject properties = feature.optJSONObject("properties");
                if (geometry == null || properties == null) continue;
                String geometryType = geometry.optString("type", "");
                String layer = properties.optString("layer", "");
                String entity = properties.optString("entity", "");
                if ("LineString".equalsIgnoreCase(geometryType)
                        && targetLayer.equals(layer)
                        && ("LINE".equalsIgnoreCase(entity) || "LWPOLYLINE".equalsIgnoreCase(entity))) {
                    count++;
                }
            }
            return count;
        } catch (Throwable error) {
            report("تأیید خروجی برداری uCAD ممکن نشد: " + error.getMessage());
            return -1;
        } finally {
            if (exported != null && exported.exists()) exported.delete();
        }
    }

    /** Leaves the current native command before another interaction mode takes ownership of touches. */
    private void deactivateNativeTools() {
        long h = handle;
        if (h != 0L && drawingLoaded && !released) {
            try {
                if (activeDrawTool >= 0) engine.nativeDraw(h, NativeBridge.DRAW_INPUT_CLEAR, 0f, 0f);
                if (activeMeasureTool >= 0) engine.nativeMeasure(h, NativeBridge.MEASURE_CLEAR, 0f, 0f);
            } catch (Throwable error) {
                report("پاک‌سازی حالت قبلی ابزار native ناموفق بود: " + error.getMessage());
            }
        }
        activeDrawTool = -1;
        activeMeasureTool = -1;
        ordinateMode = false;
        alignedDimensionPending = false;
    }

    public boolean beginNativePickMode() {
        deactivateNativeTools();
        nativeDeleteMode = false;
        if (!isDrawingLoaded()) { report("ابتدا یک نقشه را در بوم uCAD باز کن."); return false; }
        nativePickMode = true;
        report("انتخاب عارضه native فعال شد؛ روی یک نقطه از عارضه بزن.");
        return true;
    }

    /** Starts a real native edit-pick followed by the engine's delete action. */
    public boolean beginNativeDeleteMode() {
        deactivateNativeTools();
        nativePickMode = false;
        if (!isDrawingLoaded()) { report("ابتدا یک نقشه را در بوم uCAD باز کن."); return false; }
        nativeDeleteMode = true;
        report("حذف عارضه native فعال شد؛ روی عارضه موردنظر بزن.");
        return true;
    }

    public boolean isNativeDrawActive() { return activeDrawTool >= 0; }

    /** Release the native command input before the Surveying Pro touch overlay takes ownership. */
    public void deactivateSurveyNativeInput() {
        deactivateNativeTools();
        nativePickMode = false;
        nativeDeleteMode = false;
        scheduleFrame();
    }


    /** Finish a native polyline: open=false keeps endpoints open; closed=true closes the boundary. */
    public boolean finishNativeDraw(boolean closed) {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || activeDrawTool < 0) {
            report("فرمان ترسیم فعالی برای پایان‌دادن وجود ندارد.");
            return false;
        }
        try {
            String result = engine.nativeDraw(h, closed
                    ? NativeBridge.DRAW_INPUT_FINISH_CLOSED
                    : NativeBridge.DRAW_INPUT_FINISH_OPEN, 0f, 0f);
            activeDrawTool = -1;
            report(result == null || result.trim().isEmpty()
                    ? (closed ? "محدوده در موتور uCAD بسته شد." : "ترسیم در موتور uCAD پایان یافت.")
                    : result);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("پایان ترسیم native ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean undoNativeDrawPoint() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || activeDrawTool < 0) return false;
        try {
            String result = engine.nativeDraw(h, NativeBridge.DRAW_INPUT_UNDO_POINT, 0f, 0f);
            report(result == null || result.trim().isEmpty() ? "آخرین رأس ترسیم برگشت داده شد." : result);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("بازگردانی رأس ترسیم ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /** Undo the last point in the active draw or measure workflow before falling back to document Undo. */
    public boolean undoNativeToolStep() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return false;
        try {
            if (activeDrawTool >= 0) {
                String result = engine.nativeDraw(h, NativeBridge.DRAW_INPUT_UNDO_POINT, 0f, 0f);
                report(result == null || result.trim().isEmpty() ? "آخرین رأس ترسیم برگشت داده شد." : result);
            } else if (activeMeasureTool >= 0) {
                String result = engine.nativeMeasure(h, NativeBridge.MEASURE_UNDO, 0f, 0f);
                report(result == null || result.trim().isEmpty() ? "آخرین نقطه اندازه‌گیری برگشت داده شد." : result);
            } else {
                return false;
            }
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("بازگردانی نقطه در ابزار native ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public boolean clearNativeDrawSession() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released || activeDrawTool < 0) return false;
        try {
            String result = engine.nativeDraw(h, NativeBridge.DRAW_INPUT_CLEAR, 0f, 0f);
            activeDrawTool = -1;
            report(result == null || result.trim().isEmpty() ? "فرمان ترسیم جاری پاک شد." : result);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("پاک‌کردن فرمان ترسیم native ناموفق بود: " + error.getMessage());
            return false;
        }
    }


    public boolean activateDrawTool(int tool) {
        deactivateNativeTools();
        nativePickMode = false;
        nativeDeleteMode = false;
        long h = handle;
        if (h == 0L || !drawingLoaded || released) { report("ابتدا یک نقشه را در بوم uCAD باز کن."); return false; }
        try {
            engine.nativeDrawTool(h, tool);
            activeDrawTool = tool;
            activeMeasureTool = -1;
            String prompt = engine.nativeDrawPrompt(h);
            report("DRAW_DIAG 1/5 TOOL_SELECTED | tool=" + tool + " | handle=" + h
                    + " | surface=" + surfaceReady + " | loaded=" + drawingLoaded
                    + " | prompt=" + (prompt == null ? "<null>" : prompt.trim().isEmpty() ? "<empty>" : prompt));
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            activeDrawTool = -1;
            report("فعال‌سازی ابزار ترسیم ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /**
     * Starts the native uCAD DrawSession for Surveying Pro's transparent touch overlay.
     * The overlay owns pointer routing; the CAD engine remains the sole geometry creator.
     */
    public boolean beginSurveyNativeDraw(int tool) {
        if (tool != NativeBridge.DRAW_LINE && tool != NativeBridge.DRAW_POLYLINE) return false;
        if (!surfaceReady) {
            report("DRAW_DIAG SESSION_BLOCKED | reason=SURFACE_NOT_READY | loaded=" + drawingLoaded);
            return false;
        }
        if (!activateDrawTool(tool)) return false;
        surveyDrawInputSequence = 0;
        // nativeDrawTool is void in the pinned JNI ABI. This confirms dispatch and
        // Java-side session state only; entity creation is verified after FINISH.
        boolean active = activeDrawTool == tool && drawingLoaded && surfaceReady && !released;
        report("DRAW_DIAG SESSION_ACTIVE | tool=" + tool + " | surface=" + surfaceReady
                + " | loaded=" + drawingLoaded + " | active=" + active);
        return active;
    }

    /** Send a native DrawSession input using coordinates local to the shared map viewport. */
    public String surveyNativeDrawInput(int action, float x, float y) {
        long h = handle;
        if (h == 0L || !drawingLoaded || !surfaceReady || released || activeDrawTool < 0
                || !Float.isFinite(x) || !Float.isFinite(y)) {
            return "NATIVE_INPUT_ERROR: بوم یا جلسهٔ ترسیم آماده نیست.";
        }
        try {
            String result = engine.nativeDraw(h, action, x, y);
            int sequence = ++surveyDrawInputSequence;
            if (action == NativeBridge.DRAW_INPUT_TAP) {
                report("DRAW_DIAG NATIVE_TAP_DISPATCHED | seq=" + sequence + " | screen=" + x + "," + y
                        + " | response=" + (result == null || result.isEmpty() ? "<empty>" : result));
            }
            scheduleFrame();
            return result == null ? "" : result;
        } catch (Throwable error) {
            report("ورودی ترسیم به DrawSession نرسید: " + error.getMessage());
            return "NATIVE_INPUT_ERROR: " + error.getMessage();
        }
    }

    /** Finish the active native LINE/POLYLINE session. A successful JNI call is not entity proof. */
    public String finishSurveyNativeDraw(boolean closed) {
        long h = handle;
        if (h == 0L || !drawingLoaded || !surfaceReady || released || activeDrawTool < 0) {
            return "NATIVE_FINISH_ERROR: جلسهٔ ترسیم native فعال نیست یا Surface آماده نیست.";
        }
        try {
            int finishedTool = activeDrawTool;
            String result = engine.nativeDraw(h, closed ? NativeBridge.DRAW_INPUT_FINISH_CLOSED
                    : NativeBridge.DRAW_INPUT_FINISH_OPEN, 0f, 0f);
            activeDrawTool = -1;
            scheduleFrame();
            String response = result == null ? "" : result.trim();
            report("DRAW_DIAG NATIVE_FINISH_DISPATCHED | tool=" + finishedTool + " | response="
                    + (response.isEmpty() ? "<empty>" : response));
            String lower = response.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("error") || lower.contains("failed")
                    || response.contains("خطا") || response.contains("ناموفق")) {
                return "NATIVE_FINISH_ERROR: پاسخ موتور: " + response;
            }
            return "FINISH_SENT:" + response;
        } catch (Throwable error) {
            return "NATIVE_FINISH_ERROR: " + error.getMessage();
        }
    }

    public boolean undoSurveyNativeDrawPoint() {
        String result = surveyNativeDrawInput(NativeBridge.DRAW_INPUT_UNDO_POINT, 0f, 0f);
        String lower = result.toLowerCase(java.util.Locale.ROOT);
        return !result.startsWith("NATIVE_INPUT_ERROR:") && !lower.contains("error")
                && !lower.contains("failed") && !result.contains("خطا") && !result.contains("ناموفق");
    }

    public void clearSurveyNativeDrawSession() {
        long h = handle;
        if (h != 0L && drawingLoaded && !released && activeDrawTool >= 0) {
            try { engine.nativeDraw(h, NativeBridge.DRAW_INPUT_CLEAR, 0f, 0f); }
            catch (Throwable error) { report("لغو DrawSession ناموفق بود: " + error.getMessage()); }
        }
        activeDrawTool = -1;
        scheduleFrame();
    }

    /** Count exported native CAD line features before/after a DrawSession. */
    public int nativeLineFeatureCountForVerification() {
        org.json.JSONObject root = readNativeDrawingGeoJson();
        if (root == null) return -1;
        org.json.JSONArray features = root.optJSONArray("features");
        if (features == null) return -1;
        int count = 0;
        for (int i = 0; i < features.length(); i++) {
            org.json.JSONObject feature = features.optJSONObject(i);
            org.json.JSONObject geometry = feature == null ? null : feature.optJSONObject("geometry");
            if (geometry == null) continue;
            String type = geometry.optString("type", "");
            if ("LineString".equalsIgnoreCase(type) || "MultiLineString".equalsIgnoreCase(type)) count++;
        }
        return count;
    }

    /** Snapshot the existing native line geometries; signatures are counted as a multiset
     * so a newly-created duplicate of an existing line is still distinguishable. */
    public String[] nativeLineFeatureSnapshotForVerification() {
        org.json.JSONObject root = readNativeDrawingGeoJson();
        if (root == null) return null;
        org.json.JSONArray features = root.optJSONArray("features");
        if (features == null) return null;
        java.util.ArrayList<String> snapshot = new java.util.ArrayList<>();
        for (int i = 0; i < features.length(); i++) {
            org.json.JSONObject feature = features.optJSONObject(i);
            org.json.JSONObject geometry = feature == null ? null : feature.optJSONObject("geometry");
            if (geometry == null) continue;
            String type = geometry.optString("type", "");
            if (!"LineString".equalsIgnoreCase(type) && !"MultiLineString".equalsIgnoreCase(type)) continue;
            org.json.JSONArray coordinates = geometry.optJSONArray("coordinates");
            snapshot.add(type.toLowerCase(java.util.Locale.ROOT) + "|" + (coordinates == null ? "" : coordinates.toString()));
        }
        return snapshot.toArray(new String[0]);
    }

    /** Verify the expected coordinates belong to a line geometry absent from the pre-draw snapshot. */
    public boolean verifySurveyNativeLine(String[] beforeSnapshot, double[][] expected) {
        if (beforeSnapshot == null || expected == null || expected.length < 2) return false;
        org.json.JSONObject root = readNativeDrawingGeoJson();
        if (root == null) return false;
        org.json.JSONArray features = root.optJSONArray("features");
        if (features == null) return false;

        java.util.HashMap<String, Integer> baselineOccurrences = new java.util.HashMap<>();
        for (String signature : beforeSnapshot) {
            if (signature != null) baselineOccurrences.put(signature,
                    baselineOccurrences.getOrDefault(signature, 0) + 1);
        }

        int afterCount = 0;
        int newlyAddedCount = 0;
        boolean exactNewEntityMatch = false;
        for (int i = 0; i < features.length(); i++) {
            org.json.JSONObject feature = features.optJSONObject(i);
            org.json.JSONObject geometry = feature == null ? null : feature.optJSONObject("geometry");
            if (geometry == null) continue;
            String type = geometry.optString("type", "");
            if (!"LineString".equalsIgnoreCase(type) && !"MultiLineString".equalsIgnoreCase(type)) continue;
            afterCount++;
            org.json.JSONArray coordinates = geometry.optJSONArray("coordinates");
            String signature = type.toLowerCase(java.util.Locale.ROOT) + "|"
                    + (coordinates == null ? "" : coordinates.toString());
            int oldOccurrences = baselineOccurrences.getOrDefault(signature, 0);
            if (oldOccurrences > 0) {
                if (oldOccurrences == 1) baselineOccurrences.remove(signature);
                else baselineOccurrences.put(signature, oldOccurrences - 1);
                continue;
            }

            newlyAddedCount++;
            if (coordinates != null && nativeCoordinatesMatch(coordinates, expected)) {
                exactNewEntityMatch = true;
            }
            if ("MultiLineString".equalsIgnoreCase(type) && coordinates != null) {
                for (int part = 0; part < coordinates.length(); part++) {
                    org.json.JSONArray segment = coordinates.optJSONArray(part);
                    if (segment != null && nativeCoordinatesMatch(segment, expected)) {
                        exactNewEntityMatch = true;
                    }
                }
            }
        }
        boolean verified = newlyAddedCount > 0 && exactNewEntityMatch;
        report("DRAW_DIAG EXPORT_VERIFY | baselineLines=" + beforeSnapshot.length
                + " | afterLines=" + afterCount + " | newlyAdded=" + newlyAddedCount
                + " | exactNewEntityCoordinates=" + exactNewEntityMatch + " | verified=" + verified);
        return verified;
    }

    private boolean nativeCoordinatesMatch(org.json.JSONArray coordinates, double[][] expected) {
        if (coordinates == null || expected == null) return false;
        if (coordinates.length() != expected.length) {
            // Some GeoJSON exporters encode a closed polyline without repeating
            // the first coordinate; accept that representation only when the
            // expected path is explicitly closed.
            if (expected.length < 4 || coordinates.length() != expected.length - 1
                    || Math.hypot(expected[0][0] - expected[expected.length - 1][0],
                                  expected[0][1] - expected[expected.length - 1][1]) > 1e-8) return false;
            double[][] open = java.util.Arrays.copyOf(expected, expected.length - 1);
            return nativeCoordinatesMatch(coordinates, open);
        }
        double scale = 1.0;
        for (double[] point : expected) {
            if (point == null || point.length < 2 || !Double.isFinite(point[0]) || !Double.isFinite(point[1])) return false;
            scale = Math.max(scale, Math.max(Math.abs(point[0]), Math.abs(point[1])));
        }
        double tolerance = Math.max(1e-5, scale * 1e-10);
        boolean forward = true, reverse = true;
        for (int i = 0; i < expected.length; i++) {
            org.json.JSONArray a = coordinates.optJSONArray(i);
            org.json.JSONArray b = coordinates.optJSONArray(expected.length - 1 - i);
            if (a == null || a.length() < 2 || b == null || b.length() < 2) return false;
            double ax = a.optDouble(0, Double.NaN), ay = a.optDouble(1, Double.NaN);
            double bx = b.optDouble(0, Double.NaN), by = b.optDouble(1, Double.NaN);
            if (!Double.isFinite(ax) || !Double.isFinite(ay) || !Double.isFinite(bx) || !Double.isFinite(by)) return false;
            if (Math.hypot(ax - expected[i][0], ay - expected[i][1]) > tolerance) forward = false;
            if (Math.hypot(bx - expected[i][0], by - expected[i][1]) > tolerance) reverse = false;
        }
        return forward || reverse;
    }

    private org.json.JSONObject readNativeDrawingGeoJson() {
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return null;
        java.io.File file = null;
        try {
            file = java.io.File.createTempFile("survey-native-drawing-", ".geojson", getContext().getCacheDir());
            engine.nativeExportGis(h, file.getAbsolutePath(), 0);
            if (!file.isFile() || file.length() <= 0L) return null;
            if (file.length() > 64L * 1024L * 1024L) {
                report("خروجی Drawing برای تأیید بیش از حد بزرگ است.");
                return null;
            }
            StringBuilder json = new StringBuilder((int) file.length());
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(file),
                            java.nio.charset.StandardCharsets.UTF_8))) {
                char[] buffer = new char[16384];
                int n;
                while ((n = reader.read(buffer)) != -1) json.append(buffer, 0, n);
            }
            return new org.json.JSONObject(json.toString());
        } catch (Throwable error) {
            report("خروجی واقعی موجودیت‌های uCAD برای تأیید خوانده نشد: " + error.getMessage());
            return null;
        } finally {
            if (file != null && file.exists()) file.delete();
        }
    }

    public boolean activateMeasureTool(int tool) {
        deactivateNativeTools();
        nativePickMode = false;
        nativeDeleteMode = false;
        long h = handle;
        if (h == 0L || !drawingLoaded || released) { report("ابتدا یک نقشه را در بوم uCAD باز کن."); return false; }
        try {
            engine.nativeMeasureTool(h, tool);
            activeMeasureTool = tool;
            activeDrawTool = -1;
            String labels = engine.nativeMeasureLabels(h);
            report(labels == null || labels.isEmpty() ? "ابزار اندازه‌گیری uCAD فعال شد؛ نقاط را روی بوم انتخاب کن." : labels);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            activeMeasureTool = -1;
            report("فعال‌سازی اندازه‌گیری ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /** Starts the native point-coordinate measurement mode used by Ordinate. */
    public boolean activateOrdinateTool() {
        deactivateNativeTools();
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            report("ابتدا یک نقشه را در بوم uCAD باز کن.");
            return false;
        }
        try {
            engine.nativeMeasure(h, NativeBridge.MEASURE_CLEAR, 0f, 0f);
            engine.nativeMeasureTool(h, NativeBridge.MEASURE_POINT);
            activeMeasureTool = NativeBridge.MEASURE_POINT;
            activeDrawTool = -1;
            nativePickMode = false;
            nativeDeleteMode = false;
            ordinateMode = true;
            report("Ordinate فعال شد؛ نوک نشانگر را روی نقطهٔ موردنظر ببر و لمس کن.");
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            report("فعال‌سازی Ordinate ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    /** Start Aligned as a fresh native distance measurement, then commit it as a dimension. */
    public boolean activateAlignedDimensionTool() {
        deactivateNativeTools();
        long h = handle;
        if (h == 0L || !drawingLoaded || released) {
            report("ابتدا یک نقشه را در بوم uCAD باز کن.");
            return false;
        }
        try {
            // Clear any previous measurement so it cannot be converted accidentally.
            engine.nativeMeasure(h, NativeBridge.MEASURE_CLEAR, 0f, 0f);
            engine.nativeMeasureTool(h, NativeBridge.MEASURE_DISTANCE);
            activeMeasureTool = NativeBridge.MEASURE_DISTANCE;
            activeDrawTool = -1;
            nativePickMode = false;
            nativeDeleteMode = false;
            alignedDimensionPending = true;
            String labels = engine.nativeMeasureLabels(h);
            report(labels == null || labels.isEmpty()
                    ? "Aligned فعال شد؛ دو نقطهٔ ابتدا و انتهای اندازه را انتخاب کن."
                    : "Aligned فعال شد؛ " + labels);
            scheduleFrame();
            return true;
        } catch (Throwable error) {
            alignedDimensionPending = false;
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
        if (h == 0L || !drawingLoaded || released || activeMeasureTool < 0) {
            report("ابزار اندازه‌گیری فعالی برای ثبت وجود ندارد.");
            return false;
        }
        try {
            String result = engine.nativeMeasure(h, NativeBridge.MEASURE_COMMIT, 0f, 0f);
            report(result == null || result.trim().isEmpty() ? "اندازه‌گیری در موتور uCAD ثبت شد." : result);
            scheduleFrame();
            if (alignedDimensionPending) commitAlignedDimensionIfReady();
            return true;
        } catch (Throwable error) {
            report("ثبت اندازه‌گیری native ناموفق بود: " + error.getMessage());
            return false;
        }
    }

    public void clearNativeMeasurements() {
        ordinateMode = false;
        long h = handle;
        if (h == 0L || !drawingLoaded || released) { report("نقشه‌ای برای پاک‌کردن اندازه‌گیری‌ها باز نیست."); return; }
        try {
            engine.nativeMeasure(h, NativeBridge.MEASURE_CLEAR, 0f, 0f);
            activeMeasureTool = -1;
            alignedDimensionPending = false;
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
            // The specification requires a fixed 40 cm visual marker; real GPS accuracy remains in the status text and is not used by drawing operations.
            boolean accepted = engine.nativeSetLocation(h, latitude, longitude, 0.4);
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
        final int action = event.getActionMasked();
        final int index = event.getActionIndex();

        if (nativePickMode) {
            if (action == MotionEvent.ACTION_UP) {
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
            } else if (action == MotionEvent.ACTION_CANCEL) {
                nativePickMode = false;
                report("انتخاب عارضه لغو شد.");
            }
            return true;
        }

        if (nativeDeleteMode) {
            if (action == MotionEvent.ACTION_UP) {
                nativeDeleteMode = false;
                long h = handle;
                try {
                    String selected = engine.nativeEdit(h, NativeBridge.EDIT_PICK, event.getX(), event.getY());
                    String properties = engine.nativeSelectionProperties(h);
                    if (properties == null || properties.trim().isEmpty()) {
                        report(selected == null || selected.trim().isEmpty()
                                ? "عارضه‌ای برای حذف در این محل پیدا نشد." : selected);
                    } else {
                        String deleted = engine.nativeEdit(h, NativeBridge.EDIT_DELETE, event.getX(), event.getY());
                        report(deleted == null || deleted.trim().isEmpty() ? "عارضه انتخاب‌شده حذف شد." : deleted);
                    }
                    scheduleFrame();
                } catch (Throwable error) {
                    report("حذف عارضه در موتور uCAD ناموفق بود: " + error.getMessage());
                }
            } else if (action == MotionEvent.ACTION_CANCEL) {
                nativeDeleteMode = false;
                report("حذف عارضه لغو شد.");
            }
            return true;
        }

        scaleDetector.onTouchEvent(event);
        long h = handle;
        if (h == 0L || !drawingLoaded || released) return true;

        try {
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    singlePointerActive = true;
                    multiTouchDuringGesture = false;
                    dispatchToolHoverOrPan(event, 0, PHASE_BEGAN);
                    if (activeDrawTool >= 0) {
                        report("DRAW_DIAG 2/5 TOUCH_DOWN | tool=" + activeDrawTool
                                + " | surface=" + surfaceReady + " | drawing=" + drawingLoaded
                                + " | x=" + event.getX(0) + " y=" + event.getY(0));
                    } else if (activeMeasureTool >= 0) {
                        report("TRACE DOWN | measure=" + activeMeasureTool + " | x=" + event.getX(0) + " y=" + event.getY(0));
                    }
                    break;

                case MotionEvent.ACTION_MOVE:
                    if (singlePointerActive && event.getPointerCount() == 1
                            && !scaleDetector.isInProgress()) {
                        dispatchToolHoverOrPan(event, 0, PHASE_MOVED);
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
                    if (singlePointerActive && activeDrawTool < 0 && activeMeasureTool < 0) {
                        sendTouch(PHASE_CANCELLED, event, 0);
                    } else if (activeDrawTool >= 0) {
                        report("DRAW_DIAG TOUCH_REJECTED | تک‌لمس معتبر نبود یا حرکت چندلمسی تشخیص داده شد؛ TAP ارسال نشد.");
                    } else if (activeMeasureTool >= 0) {
                        engine.nativeMeasure(h, NativeBridge.MEASURE_END_HOVER, event.getX(0), event.getY(0));
                    }
                    singlePointerActive = false;
                    multiTouchDuringGesture = true;
                    break;

                case MotionEvent.ACTION_POINTER_UP:
                    if (!scaleDetector.isInProgress()) {
                        int remaining = index == 0 ? 1 : 0;
                        if (remaining < event.getPointerCount()) {
                            singlePointerActive = true;
                            if (!multiTouchDuringGesture) dispatchToolHoverOrPan(event, remaining, PHASE_BEGAN);
                        }
                    }
                    break;

                case MotionEvent.ACTION_UP:
                    if (activeDrawTool >= 0) {
                        report("DRAW_DIAG 3/5 TOUCH_UP | tool=" + activeDrawTool
                                + " | single=" + singlePointerActive + " multi=" + multiTouchDuringGesture
                                + " | pointers=" + event.getPointerCount());
                    }
                    if (singlePointerActive && !multiTouchDuringGesture) {
                        dispatchToolTapOrPan(event, 0);
                        if (ordinateMode) {
                            lastOrdinateQueryX = Float.NaN;
                            lastOrdinateQueryY = Float.NaN;
                            try {
                                String pointInfo = engine.nativeQueryPoint(handle, event.getX(0), event.getY(0));
                                if (pointInfo != null && !pointInfo.trim().isEmpty()) {
                                    report("ORDINATE_RESULT:" + pointInfo);
                                } else {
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
                    } else if (activeMeasureTool >= 0) {
                        engine.nativeMeasure(h, NativeBridge.MEASURE_END_HOVER, event.getX(0), event.getY(0));
                    }
                    singlePointerActive = false;
                    multiTouchDuringGesture = false;
                    break;

                case MotionEvent.ACTION_CANCEL:
                    if (singlePointerActive && activeDrawTool < 0 && activeMeasureTool < 0) {
                        sendTouch(PHASE_CANCELLED, event, 0);
                    } else if (activeMeasureTool >= 0) {
                        engine.nativeMeasure(h, NativeBridge.MEASURE_END_HOVER, event.getX(0), event.getY(0));
                    }
                    singlePointerActive = false;
                    multiTouchDuringGesture = false;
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

    /** Route interactive CAD commands to their dedicated native state machines. */
    private void dispatchToolHoverOrPan(MotionEvent event, int pointerIndex, int panPhase) {
        long h = handle;
        float x = event.getX(pointerIndex);
        float y = event.getY(pointerIndex);
        if (activeDrawTool >= 0) {
            int action = activeDrawTool == NativeBridge.DRAW_PEN
                    ? (panPhase == PHASE_BEGAN ? NativeBridge.DRAW_INPUT_PEN_BEGIN : NativeBridge.DRAW_INPUT_PEN_MOVE)
                    : NativeBridge.DRAW_INPUT_HOVER;
            engine.nativeDraw(h, action, x, y);
        } else if (activeMeasureTool >= 0) {
            engine.nativeMeasure(h, NativeBridge.MEASURE_HOVER, x, y);
        } else {
            sendTouch(panPhase, event, pointerIndex);
        }
    }

    private void dispatchToolTapOrPan(MotionEvent event, int pointerIndex) {
        long h = handle;
        float x = event.getX(pointerIndex);
        float y = event.getY(pointerIndex);
        if (activeDrawTool >= 0) {
            if (activeDrawTool == NativeBridge.DRAW_PEN) {
                String result = engine.nativeDraw(h, NativeBridge.DRAW_INPUT_PEN_END, x, y);
                if (result != null && !result.trim().isEmpty()) report(result);
            } else if (activeDrawTool == NativeBridge.DRAW_HATCH) {
                String result = engine.nativeDrawHatchAt(h, x, y);
                if (result != null && !result.trim().isEmpty()) report(result);
            } else if (activeDrawTool == NativeBridge.DRAW_TEXT) {
                engine.nativeDraw(h, NativeBridge.DRAW_INPUT_HOVER, x, y);
                String result = engine.nativeDraw(h, NativeBridge.DRAW_INPUT_TAP, x, y);
                report("DRAW_DIAG 4/5 TAP_SENT | tool=" + activeDrawTool + " | x=" + x + " y=" + y
                        + " | native_return=" + (result == null ? "<null>" : result.trim().isEmpty() ? "<empty>" : result)
                        + " | entity_confirmation=not_exposed_by_bridge");
                drawFrameDiagnosticPending = true;
                requestNativeTextEntry();
            } else {
                engine.nativeDraw(h, NativeBridge.DRAW_INPUT_HOVER, x, y);
                String result = engine.nativeDraw(h, NativeBridge.DRAW_INPUT_TAP, x, y);
                report("DRAW_DIAG 4/5 TAP_SENT | tool=" + activeDrawTool + " | x=" + x + " y=" + y
                        + " | native_return=" + (result == null ? "<null>" : result.trim().isEmpty() ? "<empty>" : result)
                        + " | entity_confirmation=not_exposed_by_bridge");
                drawFrameDiagnosticPending = true;
            }
        } else if (activeMeasureTool >= 0) {
            engine.nativeMeasure(h, NativeBridge.MEASURE_HOVER, x, y);
            String result = engine.nativeMeasure(h, NativeBridge.MEASURE_TAP, x, y);
            engine.nativeMeasure(h, NativeBridge.MEASURE_END_HOVER, x, y);
            report("TRACE MEASURE_TAP | tool=" + activeMeasureTool + " | x=" + x + " y=" + y
                    + " | native=" + (result == null ? "<null>" : result.trim().isEmpty() ? "<empty>" : result));
        } else {
            sendTouch(PHASE_ENDED, event, pointerIndex);
        }
    }

    private void requestNativeTextEntry() {
        final long h = handle;
        if (h == 0L || released || !drawingLoaded) return;
        final android.widget.EditText editor = new android.widget.EditText(activity);
        editor.setSingleLine(false);
        editor.setMinLines(2);
        editor.setHint("متن موردنظر را وارد کن");
        new android.app.AlertDialog.Builder(activity)
                .setTitle("افزودن متن CAD")
                .setView(editor)
                .setNegativeButton("انصراف", (dialog, which) -> {
                    try { engine.nativeDraw(h, NativeBridge.DRAW_INPUT_CLEAR, 0f, 0f); }
                    catch (Throwable ignored) { }
                    activeDrawTool = -1;
                    scheduleFrame();
                })
                .setPositiveButton("ثبت متن", (dialog, which) -> {
                    String value = editor.getText().toString().trim();
                    if (value.isEmpty()) {
                        report("متن خالی ثبت نشد.");
                        return;
                    }
                    try {
                        double height = engine.nativeDrawTextHeight(h);
                        boolean accepted = engine.nativeDrawText(h, value, height > 0.0 ? height : 2.5);
                        if (accepted) {
                            activeDrawTool = -1;
                            report("متن در Drawing native ثبت شد.");
                            scheduleFrame();
                        } else {
                            report("موتور uCAD متن را نپذیرفت.");
                        }
                    } catch (Throwable error) {
                        report("ثبت متن CAD ناموفق بود: " + error.getMessage());
                    }
                })
                .show();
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
            boolean rendered = engine.nativeDrawFrame(h);
            if (drawFrameDiagnosticPending) {
                drawFrameDiagnosticPending = false;
                report("DRAW_DIAG 5/5 RENDER_FRAME | nativeDrawFrame=" + rendered
                        + " | surface=" + surfaceReady + " | drawing=" + drawingLoaded);
            }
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
        final String displayMessage;
        if (message != null && (message.startsWith("TRACE ") || message.startsWith("DRAW_DIAG "))) {
            synchronized (drawDiagnosticHistory) {
                drawDiagnosticHistory.addLast(message);
                while (drawDiagnosticHistory.size() > 7) drawDiagnosticHistory.removeFirst();
                StringBuilder history = new StringBuilder("عیب‌یابی ترسیم uCAD | رویدادهای اخیر:\n");
                for (String item : drawDiagnosticHistory) history.append(item).append('\n');
                displayMessage = history.toString().trim();
            }
        } else {
            displayMessage = message;
        }
        if (listener != null) activity.runOnUiThread(() -> {
            if (!released) listener.onStatus(displayMessage);
        });
    }
}
