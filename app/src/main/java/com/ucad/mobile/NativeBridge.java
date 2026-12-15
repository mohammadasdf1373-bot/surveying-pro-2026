package com.ucad.mobile;

import android.view.Surface;

/**
 * JNI bindings for the native uCAD CAD engine hosted inside Surveying Pro's main map workflow.
 * The package and class name must remain com.ucad.mobile.NativeBridge because
 * the exported symbols in libucadmobile.so are bound to this exact JNI name.
 */
public final class NativeBridge {
    static {
        System.loadLibrary("ucadmobile");
    }

    public native long nativeCreate(float density);
    public native void nativeDestroy(long handle);
    public native void nativeReleaseGl(long handle);
    public native void nativeSurfaceCreated(long handle, Surface surface);
    public native void nativeSurfaceChanged(long handle, int width, int height);
    public native void nativeSurfaceDestroyed(long handle);
    public native boolean nativeDrawFrame(long handle);
    public native String nativeOpenDrawingFd(long handle, int fd, String fileName);
    public native boolean nativeFitView(long handle);
    public native boolean nativeZoomBy(long handle, double factor);
    public native boolean nativeTouch(long handle, int phase, long pointerId,
                                      float x, float y, long timeMillis);
    /** Export the loaded drawing to a GIS vector file (GeoJSON when the path ends in .geojson). */
    public native String nativeExportGis(long handle, String outputPath, int options);
    public native boolean nativeHasDrawing(long handle);
    public native int nativeOpenProgress(long handle);
    public native void nativeCancelOpen(long handle);
    public native void nativeLifecycle(long handle, int kind);
}
