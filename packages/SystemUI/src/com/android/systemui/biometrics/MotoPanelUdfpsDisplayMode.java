/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.biometrics;

import android.annotation.Nullable;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Local illumination for Motorola panels that expose the V1 display panel HAL. */
public final class MotoPanelUdfpsDisplayMode implements UdfpsDisplayModeProvider {
    private static final String TAG = "MotoPanelUdfps";
    private static final String DESCRIPTOR = "com.motorola.hardware.display.panel.IDisplayPanel";
    private static final String SERVICE = DESCRIPTOR + "/default";
    private static final int SET_MODE = IBinder.FIRST_CALL_TRANSACTION + 4;
    private static final int MODE_NORMAL = 0;
    private static final int MODE_FOD = 4;

    private final UdfpsDisplayModeProvider mRefreshRate;
    private final int mPointerDownDelayMs;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Executor mPanelExecutor = Executors.newSingleThreadExecutor(
            task -> new Thread(task, TAG));

    // Written on main. The worker uses it to skip enables cancelled before they started.
    private volatile Object mRequest;
    // Accessed only by the panel worker.
    private boolean mRestoreNeeded;

    MotoPanelUdfpsDisplayMode(UdfpsDisplayModeProvider refreshRate, int pointerDownDelayMs) {
        mRefreshRate = refreshRate;
        mPointerDownDelayMs = pointerDownDelayMs;
    }

    @Override
    public void enable(@Nullable Runnable onEnabled) {
        if (mRequest != null) {
            return;
        }
        final Object request = new Object();
        mRequest = request;
        mRefreshRate.enable(() -> mPanelExecutor.execute(() -> {
            if (mRequest != request) {
                return;
            }
            mRestoreNeeded = true;
            if (setMode(MODE_FOD)) {
                mMainHandler.postDelayed(() -> {
                    if (mRequest == request && onEnabled != null) {
                        onEnabled.run();
                    }
                }, mPointerDownDelayMs);
            } else {
                restoreMode();
                mMainHandler.post(() -> {
                    if (mRequest == request) {
                        disable(null);
                    }
                });
            }
        }));
    }

    @Override
    public void disable(@Nullable Runnable onDisabled) {
        final boolean wasRequested = mRequest != null;
        mRequest = null;
        mPanelExecutor.execute(() -> {
            if (restoreMode() && onDisabled != null) {
                mMainHandler.post(onDisabled);
            }
        });
        if (wasRequested) {
            mRefreshRate.disable(() -> {});
        }
    }

    private boolean restoreMode() {
        if (mRestoreNeeded && setMode(MODE_NORMAL)) {
            mRestoreNeeded = false;
        }
        return !mRestoreNeeded;
    }

    // V1 wire signature: int setMode(in PanelMode mode). PanelMode is backed by int32.
    private static boolean setMode(int mode) {
        try {
            final IBinder panel = ServiceManager.checkService(SERVICE);
            if (panel == null) {
                throw new RemoteException("Missing service " + SERVICE);
            }
            final Parcel data = Parcel.obtain(panel);
            final Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeInt(mode);
                if (!panel.transact(SET_MODE, data, reply, 0)) {
                    throw new RemoteException("Unsupported setMode transaction");
                }
                reply.readException();
                if (reply.dataAvail() < Integer.BYTES) {
                    throw new RemoteException("Missing setMode result");
                }
                final int result = reply.readInt();
                if (result != 0) {
                    Log.e(TAG, "setMode(" + mode + ") returned " + result);
                    return false;
                }
                Log.d(TAG, "setMode(" + mode + ") acknowledged");
                return true;
            } finally {
                reply.recycle();
                data.recycle();
            }
        } catch (RemoteException | RuntimeException e) {
            Log.e(TAG, "setMode(" + mode + ") failed", e);
            return false;
        }
    }
}
