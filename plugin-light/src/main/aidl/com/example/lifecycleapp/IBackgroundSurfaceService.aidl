package com.example.lifecycleapp;

import android.os.Bundle;
import android.os.IBinder;
import android.window.InputTransferToken;

/**
 * Textbook API 35+ AIDL interface for cross-process SurfaceControlViewHost background embedding.
 * - Uses InputTransferToken (replaces deprecated IBinder hostToken in API 35+).
 * - Accepts clientDeathToken IBinder so Host can attach linkToDeath() for crash leak protection.
 */
interface IBackgroundSurfaceService {
    Bundle createBgSurface(
        in InputTransferToken hostInputTransferToken,
        IBinder clientDeathToken,
        int displayId,
        int width,
        int height,
        int offsetX,
        int offsetY
    );
    void relayoutBgSurface(String tokenId, int width, int height, int offsetX, int offsetY);
    void setSurfaceVisible(String tokenId, boolean visible);
    void releaseBgSurface(String tokenId);
}
