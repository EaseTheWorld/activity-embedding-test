package com.example.lifecycleapp;

import android.os.Bundle;
import android.os.IBinder;

/**
 * Textbook AIDL interface for cross-process SurfaceControlViewHost background embedding.
 * Bound by external APKs with Context.BIND_AUTO_CREATE so Host stays alive in Narrow mode
 * and external APKs receive onBindingDied() for automatic re-attachment if Host ever restarts.
 */
interface IBackgroundSurfaceService {
    Bundle createBgSurface(IBinder hostToken, int displayId, int width, int height, int offsetX, int offsetY);
    void relayoutBgSurface(String tokenId, int width, int height, int offsetX, int offsetY);
    void setSurfaceVisible(String tokenId, boolean visible);
    void releaseBgSurface(String tokenId);
}
