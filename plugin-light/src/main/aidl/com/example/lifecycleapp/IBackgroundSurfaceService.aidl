package com.example.lifecycleapp;

import android.os.IBinder;
import android.view.SurfaceControlViewHost.SurfacePackage;
import android.window.InputTransferToken;

/**
 * Simplified API 35+ AIDL interface for cross-process SurfaceControlViewHost background embedding.
 * - Uses clientToken IBinder directly as session key AND linkToDeath() target (no UUID / Bundle).
 * - Returns SurfacePackage directly from createBgSurface().
 * - Uses `oneway` for fire-and-forget lifecycle/relayout calls so External UI thread never blocks.
 */
interface IBackgroundSurfaceService {
    SurfacePackage createBgSurface(
        in InputTransferToken hostInputTransferToken,
        IBinder clientToken,
        int displayId,
        int width,
        int height,
        int offsetX,
        int offsetY,
        boolean initiallyVisible
    );
    oneway void relayoutBgSurface(IBinder clientToken, int width, int height, int offsetX, int offsetY);
    oneway void setSurfaceVisible(IBinder clientToken, boolean visible);
    oneway void releaseBgSurface(IBinder clientToken);
}
