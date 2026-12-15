package com.surveyingpro;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.ucad.mobile.NativeBridge;

import java.io.IOException;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native uCAD CAD import host for both DWG and DXF.
 * The native engine decodes the source file and exports vector geometry to
 * Surveying Pro's shared production map model.
 */
public final class UcadDwgActivity extends Activity
        implements SurfaceHolder.Callback, Choreographer.FrameCallback {
    private static final int PICK_DWG = 41;
    private static final int PHASE_BEGAN = 0;
    private static final int PHASE_MOVED = 1;
    private static final int PHASE_ENDED = 2;
    private static final int PHASE_CANCELLED = 3;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private NativeBridge engine;
    private long handle = 0L;
    private SurfaceView surfaceView;
    private TextView status;
    private Button transferButton;

    public static final String EXTRA_GEOJSON_PATH = "com.surveyingpro.extra.UCAD_GEOJSON_PATH";
    private ScaleGestureDetector scaleDetector;
    private volatile boolean surfaceReady = false;
    private volatile boolean drawingLoaded = false;
    private boolean frameScheduled = false;
    private boolean singlePointerActive = false;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        if (Build.VERSION.SDK_INT < 26) {
            showUnavailable("موتور uCAD به Android 8.0 یا بالاتر نیاز دارد.");
            return;
        }
        boolean arm64 = false;
        for (String abi : Build.SUPPORTED_ABIS) {
            if ("arm64-v8a".equals(abi)) arm64 = true;
        }
        if (!arm64) {
            showUnavailable("موتور فعلی uCAD فقط برای دستگاه‌های ARM64 ساخته شده است.");
            return;
        }

        try {
            engine = new NativeBridge();
            handle = engine.nativeCreate(getResources().getDisplayMetrics().density);
            if (handle == 0L) throw new IllegalStateException("ساخت نمونه موتور ناموفق بود.");
        } catch (Throwable error) {
            showUnavailable("راه‌اندازی موتور uCAD ناموفق بود: "
                    + error.getClass().getSimpleName() + " — " + error.getMessage());
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff101820);

        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(6, 4, 6, 4);
        toolbar.setBackgroundColor(0xff172b3a);

        Button open = new Button(this);
        open.setText("انتخاب فایل DWG / DXF");
        open.setAllCaps(false);
        toolbar.addView(open, new LinearLayout.LayoutParams(0, 48, 1));
        open.setOnClickListener(v -> chooseDrawing());

        Button fit = new Button(this);
        fit.setText("نمایش کامل");
        fit.setAllCaps(false);
        toolbar.addView(fit, new LinearLayout.LayoutParams(0, 48, 1));
        fit.setOnClickListener(v -> {
            if (handle != 0L && drawingLoaded) {
                engine.nativeFitView(handle);
                scheduleFrame();
            }
        });

        transferButton = new Button(this);
        transferButton.setText("اعمال در نقشه اصلی");
        transferButton.setAllCaps(false);
        transferButton.setEnabled(false);
        toolbar.addView(transferButton, new LinearLayout.LayoutParams(0, 48, 1));
        transferButton.setOnClickListener(v -> exportToMainMap());

        Button back = new Button(this);
        back.setText("بازگشت");
        back.setAllCaps(false);
        toolbar.addView(back, new LinearLayout.LayoutParams(0, 48, 1));
        back.setOnClickListener(v -> finish());
        root.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        scaleDetector = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        if (handle != 0L && drawingLoaded) {
                            float factor = Math.max(0.5f,
                                    Math.min(2.0f, detector.getScaleFactor()));
                            try {
                                engine.nativeZoomBy(handle, factor);
                                scheduleFrame();
                            } catch (Throwable error) {
                                status.setText("خطای بزرگنمایی: " + error.getMessage());
                            }
                        }
                        return true;
                    }
                });
        surfaceView.setOnTouchListener((view, event) -> handleTouch(event));
        root.addView(surfaceView, new LinearLayout.LayoutParams(-1, 0, 1f));

        status = new TextView(this);
        status.setTextColor(0xffd7e3ed);
        status.setTextSize(13);
        status.setGravity(Gravity.CENTER);
        status.setPadding(10, 8, 10, 10);
        status.setText("موتور اصلی uCAD آماده است؛ فایل DWG یا DXF انتخاب کن.");
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
    }

    private void showUnavailable(String message) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(24, 24, 24, 24);
        root.setBackgroundColor(0xff101820);
        TextView text = new TextView(this);
        text.setTextColor(0xffffffff);
        text.setTextSize(16);
        text.setGravity(Gravity.CENTER);
        text.setText(message);
        root.addView(text, new LinearLayout.LayoutParams(-1, -2));
        Button back = new Button(this);
        back.setText("بازگشت به Surveying Pro");
        back.setAllCaps(false);
        root.addView(back, new LinearLayout.LayoutParams(-1, -2));
        back.setOnClickListener(v -> finish());
        setContentView(root);
    }

    private boolean handleTouch(MotionEvent event) {
        if (scaleDetector != null) scaleDetector.onTouchEvent(event);
        if (handle == 0L || !drawingLoaded) return true;

        int action = event.getActionMasked();
        int index = event.getActionIndex();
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
            status.setText("خطای ورودی لمسی موتور: " + error.getMessage());
        }
        return true;
    }

    private void sendTouch(int phase, MotionEvent event, int pointerIndex) {
        engine.nativeTouch(handle, phase, event.getPointerId(pointerIndex),
                event.getX(pointerIndex), event.getY(pointerIndex), event.getEventTime());
    }

    private void chooseDrawing() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, PICK_DWG);
        } catch (Throwable error) {
            status.setText("فایل‌گزین باز نشد: " + error.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_DWG || resultCode != RESULT_OK
                || data == null || data.getData() == null) return;

        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) { }

        final String name = displayName(uri);
        status.setText("در حال خواندن با موتور اصلی uCAD: " + name);
        drawingLoaded = false;

        io.execute(() -> {
            try {
                String result;
                try (ParcelFileDescriptor pfd =
                             getContentResolver().openFileDescriptor(uri, "r")) {
                    if (pfd == null) throw new IOException("فایل قابل خواندن نیست.");
                    // Native uCAD closes this descriptor itself. detachFd transfers ownership.
                    int nativeFd = pfd.detachFd();
                    result = engine.nativeOpenDrawingFd(handle, nativeFd, name);
                }

                boolean loaded = engine.nativeHasDrawing(handle);
                if (loaded) engine.nativeFitView(handle);
                int progress = loaded ? 100 : engine.nativeOpenProgress(handle);
                String message = loaded
                        ? "فایل با موتور اصلی uCAD باز شد: " + name
                        : "بازکردن فایل کامل نشد؛ پیشرفت موتور: " + progress
                            + (result == null || result.isEmpty() ? "" : "\n" + result);

                runOnUiThread(() -> {
                    drawingLoaded = loaded;
                    transferButton.setEnabled(loaded);
                    status.setText(message);
                    if (drawingLoaded) scheduleFrame();
                });
            } catch (Throwable error) {
                String message = "خطا در بازکردن فایل CAD با uCAD: "
                        + error.getClass().getSimpleName() + " — " + error.getMessage();
                runOnUiThread(() -> status.setText(message));
            }
        });
    }

    /**
     * Export actual DWG vector entities from uCAD as GeoJSON and return the
     * temporary file to MainActivity for streaming import into its GeometryStore.
     */
    private void exportToMainMap() {
        if (handle == 0L || !drawingLoaded || transferButton == null) return;
        transferButton.setEnabled(false);
        status.setText("در حال استخراج هندسهٔ واقعی فایل CAD از موتور uCAD…");
        File output = new File(getCacheDir(),
                "ucad-dwg-transfer-" + System.currentTimeMillis() + ".geojson");
        io.execute(() -> {
            try {
                String nativeMessage = engine.nativeExportGis(handle, output.getAbsolutePath(), 0);
                if (!output.isFile() || output.length() == 0L) {
                    throw new IOException("خروجی هندسه ساخته نشد."
                            + (nativeMessage == null || nativeMessage.isEmpty() ? "" : " " + nativeMessage));
                }
                Intent result = new Intent();
                result.putExtra(EXTRA_GEOJSON_PATH, output.getAbsolutePath());
                runOnUiThread(() -> {
                    setResult(RESULT_OK, result);
                    status.setText("هندسه استخراج شد؛ در حال انتقال به نقشهٔ اصلی…");
                    finish();
                });
            } catch (Throwable error) {
                output.delete();
                runOnUiThread(() -> {
                    transferButton.setEnabled(true);
                    status.setText("استخراج هندسه ناموفق بود: "
                            + error.getClass().getSimpleName() + " — " + error.getMessage());
                });
            }
        });
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0) return cursor.getString(column);
            }
        } catch (Exception ignored) { }
        String path = uri.getLastPathSegment();
        return path == null ? "drawing.dwg" : path;
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (handle == 0L) return;
        try {
            engine.nativeSurfaceCreated(handle, holder.getSurface());
            surfaceReady = true;
            if (drawingLoaded) scheduleFrame();
        } catch (Throwable error) {
            status.setText("خطای ایجاد سطح نمایش: " + error.getMessage());
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (handle != 0L) engine.nativeSurfaceChanged(handle, width, height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        if (handle != 0L) {
            try { engine.nativeSurfaceDestroyed(handle); } catch (Throwable ignored) { }
        }
    }

    private void scheduleFrame() {
        if (!frameScheduled && surfaceReady && drawingLoaded && handle != 0L) {
            frameScheduled = true;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        frameScheduled = false;
        if (!surfaceReady || handle == 0L || !drawingLoaded) return;
        try {
            engine.nativeDrawFrame(handle);
            scheduleFrame();
        } catch (Throwable error) {
            status.setText("خطای رندر uCAD: " + error.getMessage());
        }
    }

    @Override
    protected void onPause() {
        if (handle != 0L) {
            try { engine.nativeLifecycle(handle, 0); } catch (Throwable ignored) { }
        }
        Choreographer.getInstance().removeFrameCallback(this);
        frameScheduled = false;
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (handle != 0L) {
            try { engine.nativeLifecycle(handle, 1); } catch (Throwable ignored) { }
        }
        if (drawingLoaded) scheduleFrame();
    }

    @Override
    protected void onDestroy() {
        surfaceReady = false;
        drawingLoaded = false;
        Choreographer.getInstance().removeFrameCallback(this);
        io.shutdownNow();
        if (handle != 0L && engine != null) {
            try { engine.nativeCancelOpen(handle); } catch (Throwable ignored) { }
            try { engine.nativeReleaseGl(handle); } catch (Throwable ignored) { }
            try { engine.nativeDestroy(handle); } catch (Throwable ignored) { }
            handle = 0L;
        }
        super.onDestroy();
    }
}
