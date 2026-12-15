package com.surveyingpro;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.ucad.mobile.NativeBridge;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * uCAD is hosted inside MainActivity as the native CAD import/preview surface.
 * It returns exported vector geometry directly to the active Surveying Pro map.
 */
public final class UcadCadImportDialog extends Dialog
        implements SurfaceHolder.Callback, Choreographer.FrameCallback {

    public interface Listener {
        void onGeometryReady(File geoJsonFile);
        void onImportError(String message);
    }

    private static final int PHASE_BEGAN = 0;
    private static final int PHASE_MOVED = 1;
    private static final int PHASE_ENDED = 2;
    private static final int PHASE_CANCELLED = 3;

    private final Activity activity;
    private final Uri uri;
    private final Listener listener;
    private final String fileName;
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private NativeBridge engine;
    private long handle;
    private SurfaceView surfaceView;
    private TextView status;
    private Button applyButton;
    private ScaleGestureDetector scaleDetector;
    private volatile boolean surfaceReady;
    private volatile boolean drawingLoaded;
    private boolean openStarted;
    private boolean frameScheduled;
    private boolean singlePointerActive;
    private boolean cleaned;

    public UcadCadImportDialog(Activity activity, Uri uri, String fileName, Listener listener) {
        super(activity);
        this.activity = activity;
        this.uri = uri;
        this.fileName = fileName == null || fileName.isEmpty() ? "drawing.dwg" : fileName;
        this.listener = listener;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        buildUi();
        setOnDismissListener(dialog -> cleanup());
    }

    private void buildUi() {
        if (Build.VERSION.SDK_INT < 26) {
            throw new IllegalStateException("موتور uCAD به Android 8.0 یا بالاتر نیاز دارد.");
        }
        boolean arm64 = false;
        for (String abi : Build.SUPPORTED_ABIS) {
            if ("arm64-v8a".equals(abi)) arm64 = true;
        }
        if (!arm64) throw new IllegalStateException("موتور uCAD فقط روی دستگاه‌های ARM64 اجرا می‌شود.");

        engine = new NativeBridge();
        handle = engine.nativeCreate(activity.getResources().getDisplayMetrics().density);
        if (handle == 0L) throw new IllegalStateException("ساخت نمونه موتور uCAD ناموفق بود.");

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff101820);

        LinearLayout toolbar = new LinearLayout(activity);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(6, 4, 6, 4);
        toolbar.setBackgroundColor(0xff172b3a);

        Button fit = new Button(activity);
        fit.setText("نمایش کامل");
        fit.setAllCaps(false);
        toolbar.addView(fit, new LinearLayout.LayoutParams(0, 48, 1));
        fit.setOnClickListener(v -> {
            if (handle != 0L && drawingLoaded) {
                engine.nativeFitView(handle);
                scheduleFrame();
            }
        });

        applyButton = new Button(activity);
        applyButton.setText("افزودن به نقشه اصلی");
        applyButton.setAllCaps(false);
        applyButton.setEnabled(false);
        toolbar.addView(applyButton, new LinearLayout.LayoutParams(0, 48, 1));
        applyButton.setOnClickListener(v -> exportToMainMap());

        Button cancel = new Button(activity);
        cancel.setText("انصراف");
        cancel.setAllCaps(false);
        toolbar.addView(cancel, new LinearLayout.LayoutParams(0, 48, 1));
        cancel.setOnClickListener(v -> dismiss());
        root.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));

        surfaceView = new SurfaceView(activity);
        surfaceView.getHolder().addCallback(this);
        scaleDetector = new ScaleGestureDetector(activity,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override public boolean onScale(ScaleGestureDetector detector) {
                        if (handle != 0L && drawingLoaded) {
                            float factor = Math.max(0.5f, Math.min(2.0f, detector.getScaleFactor()));
                            engine.nativeZoomBy(handle, factor);
                            scheduleFrame();
                        }
                        return true;
                    }
                });
        surfaceView.setOnTouchListener((view, event) -> handleTouch(event));
        root.addView(surfaceView, new LinearLayout.LayoutParams(-1, 0, 1f));

        status = new TextView(activity);
        status.setTextColor(0xffd7e3ed);
        status.setTextSize(13);
        status.setGravity(Gravity.CENTER);
        status.setPadding(10, 8, 10, 10);
        status.setText("موتور اصلی uCAD در حال آماده‌سازی فایل CAD است…");
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
        Window window = getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.black);
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
        }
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
                default: break;
            }
            scheduleFrame();
        } catch (Throwable error) {
            status.setText("خطای ورودی موتور uCAD: " + error.getMessage());
        }
        return true;
    }

    private void sendTouch(int phase, MotionEvent event, int pointerIndex) {
        engine.nativeTouch(handle, phase, event.getPointerId(pointerIndex),
                event.getX(pointerIndex), event.getY(pointerIndex), event.getEventTime());
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        if (handle == 0L) return;
        try {
            engine.nativeSurfaceCreated(handle, holder.getSurface());
            surfaceReady = true;
            if (!openStarted) {
                openStarted = true;
                openDrawing();
            } else if (drawingLoaded) scheduleFrame();
        } catch (Throwable error) {
            status.setText("خطای ایجاد سطح موتور: " + error.getMessage());
        }
    }

    private void openDrawing() {
        status.setText("در حال خواندن فایل با موتور اصلی uCAD: " + fileName);
        io.execute(() -> {
            try {
                String result;
                try (ParcelFileDescriptor pfd = activity.getContentResolver().openFileDescriptor(uri, "r")) {
                    if (pfd == null) throw new IOException("فایل قابل خواندن نیست.");
                    int nativeFd = pfd.detachFd();
                    result = engine.nativeOpenDrawingFd(handle, nativeFd, fileName);
                }
                boolean loaded = engine.nativeHasDrawing(handle);
                if (loaded) engine.nativeFitView(handle);
                int progress = loaded ? 100 : engine.nativeOpenProgress(handle);
                String message = loaded
                        ? "فایل با موتور اصلی uCAD خوانده شد؛ برای افزودن به نقشه اصلی دکمه بالا را بزن."
                        : "خواندن فایل کامل نشد؛ پیشرفت موتور: " + progress
                            + (result == null || result.isEmpty() ? "" : "\n" + result);
                activity.runOnUiThread(() -> {
                    drawingLoaded = loaded;
                    applyButton.setEnabled(loaded);
                    status.setText(message);
                    if (loaded) scheduleFrame();
                });
            } catch (Throwable error) {
                activity.runOnUiThread(() -> status.setText(
                        "خطا در خواندن فایل CAD: " + error.getClass().getSimpleName()
                                + " — " + error.getMessage()));
            }
        });
    }

    private void exportToMainMap() {
        if (handle == 0L || !drawingLoaded || applyButton == null) return;
        applyButton.setEnabled(false);
        status.setText("در حال استخراج هندسه واقعی از موتور uCAD…");
        File output = new File(activity.getCacheDir(),
                "ucad-cad-map-" + System.currentTimeMillis() + ".geojson");
        io.execute(() -> {
            try {
                String nativeMessage = engine.nativeExportGis(handle, output.getAbsolutePath(), 0);
                if (!output.isFile() || output.length() == 0L) {
                    throw new IOException("خروجی برداری ساخته نشد."
                            + (nativeMessage == null || nativeMessage.isEmpty() ? "" : " " + nativeMessage));
                }
                activity.runOnUiThread(() -> {
                    listener.onGeometryReady(output);
                    dismiss();
                });
            } catch (Throwable error) {
                output.delete();
                activity.runOnUiThread(() -> {
                    applyButton.setEnabled(true);
                    status.setText("استخراج هندسه ناموفق بود: "
                            + error.getClass().getSimpleName() + " — " + error.getMessage());
                });
            }
        });
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (handle != 0L) engine.nativeSurfaceChanged(handle, width, height);
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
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

    @Override public void doFrame(long frameTimeNanos) {
        frameScheduled = false;
        if (!surfaceReady || handle == 0L || !drawingLoaded) return;
        try {
            engine.nativeDrawFrame(handle);
            scheduleFrame();
        } catch (Throwable error) {
            status.setText("خطای رندر uCAD: " + error.getMessage());
        }
    }

    @Override protected void onStart() {
        super.onStart();
        Window window = getWindow();
        if (window != null) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
        }
        if (handle != 0L) {
            try { engine.nativeLifecycle(handle, 1); } catch (Throwable ignored) { }
        }
    }

    @Override protected void onStop() {
        if (handle != 0L) {
            try { engine.nativeLifecycle(handle, 0); } catch (Throwable ignored) { }
        }
        Choreographer.getInstance().removeFrameCallback(this);
        frameScheduled = false;
        super.onStop();
    }

    private void cleanup() {
        if (cleaned) return;
        cleaned = true;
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
    }
}
