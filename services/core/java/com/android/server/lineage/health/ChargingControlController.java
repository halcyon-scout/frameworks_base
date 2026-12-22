/*
 * SPDX-FileCopyrightText: 2023-2025 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.lineage.health;

import static com.android.server.lineage.health.Util.getTimeMillisFromSecondOfDay;
import static com.android.server.lineage.health.Util.msToString;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.IServiceCallback;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.text.format.DateUtils;
import android.util.Log;

import com.android.internal.R;
import com.android.server.lineage.health.ccprovider.ChargingControlProvider;
import com.android.server.lineage.health.ccprovider.Deadline;
import com.android.server.lineage.health.ccprovider.Limit;
import com.android.server.lineage.health.ccprovider.Toggle;

import java.io.PrintWriter;

import android.provider.Settings;

import vendor.lineage.health.IChargingControl;

import static com.android.internal.lineage.health.HealthInterface.MODE_NONE;
import static com.android.internal.lineage.health.HealthInterface.MODE_AUTO;
import static com.android.internal.lineage.health.HealthInterface.MODE_MANUAL;
import static com.android.internal.lineage.health.HealthInterface.MODE_LIMIT;

public class ChargingControlController extends LineageHealthFeature {
    private volatile IChargingControl mChargingControl;
    private long mNextBoundary;
    private boolean mPlugged;
    private final AlarmManager.OnAlarmListener mBoundary = () -> {
        mNextBoundary = 0;
        updateChargeControl();
    };
    private final ContentResolver mContentResolver;
    private ChargingControlNotification mChargingNotification;
    private LineageHealthBatteryBroadcastReceiver mBattReceiver;
    private BroadcastReceiver mAlarmBroadcastReceiver;
    private boolean mIsEnabled = false;

    // Defaults
    private boolean mDefaultEnabled = false;
    private int mDefaultMode;
    private int mDefaultLimit;
    private int mDefaultStartTime;
    private int mDefaultTargetTime;

    // Settings uris
    private final Uri MODE_URI = Settings.System.getUriFor(
            Settings.System.CHARGING_CONTROL_MODE);
    private final Uri LIMIT_URI = Settings.System.getUriFor(
            Settings.System.CHARGING_CONTROL_LIMIT);
    private final Uri ENABLED_URI = Settings.System.getUriFor(
            Settings.System.CHARGING_CONTROL_ENABLED);
    private final Uri START_TIME_URI = Settings.System.getUriFor(
            Settings.System.CHARGING_CONTROL_START_TIME);
    private final Uri TARGET_TIME_URI = Settings.System.getUriFor(
            Settings.System.CHARGING_CONTROL_TARGET_TIME);

    // Internal state
    private float mBatteryPct;
    private boolean mIsPowerConnected;
    private boolean mIsControlCancelledOnce;

    // Current selected provider
    private ChargingControlProvider mCurrentProvider;
    private Deadline mDeadline;
    private Limit mLimit;
    private Toggle mToggle;

    public ChargingControlController(Context context, Handler handler) {
        super(context, handler);

        mContentResolver = mContext.getContentResolver();
        mChargingControl = IChargingControl.Stub.asInterface(
                ServiceManager.waitForDeclaredService(
                        IChargingControl.DESCRIPTOR + "/default"));

        if (mChargingControl == null) {
            Log.i(TAG, "Lineage Health HAL not found");
            return;
        }

        mChargingNotification = new ChargingControlNotification(context, this);

        mDefaultEnabled = mContext.getResources().getBoolean(
                R.bool.config_chargingControlEnabled);
        mDefaultMode = mContext.getResources().getInteger(
                R.integer.config_defaultChargingControlMode);
        mDefaultStartTime = mContext.getResources().getInteger(
                R.integer.config_defaultChargingControlStartTime);
        mDefaultTargetTime = mContext.getResources().getInteger(
                R.integer.config_defaultChargingControlTargetTime);
        mDefaultLimit = mContext.getResources().getInteger(
                R.integer.config_defaultChargingControlLimit);

        bindProviders(mChargingControl);
    }

    private void bindProviders(IChargingControl service) {
        mChargingControl = service;
        mDeadline = new Deadline(mChargingControl, mContext);
        mLimit = new Limit(mChargingControl, mContext);
        mToggle = new Toggle(mChargingControl, mContext);

        mCurrentProvider = getProviderForMode(getMode());
        if (mCurrentProvider == null) {
            if (mLimit.isSupported()) {
                mCurrentProvider = mLimit;
            } else if (mToggle.isSupported()) {
                mCurrentProvider = mToggle;
            } else if (mDeadline.isSupported()) {
                mCurrentProvider = mDeadline;
            } else {
                // A replacement service may die while its capabilities are queried.
                Log.e(TAG, "No charging control provider is available");
                mCurrentProvider = mLimit;
            }
        }
    }

    @Override
    public boolean isSupported() {
        return mChargingControl != null;
    }

    public boolean isEnabled() {
        return Settings.System.getInt(mContentResolver,
                Settings.System.CHARGING_CONTROL_ENABLED, 0) != 0;
    }

    public boolean setEnabled(boolean enabled) {
        putBoolean(Settings.System.CHARGING_CONTROL_ENABLED, enabled);
        return true;
    }

    public int getMode() {
        return Settings.System.getInt(mContentResolver,
                Settings.System.CHARGING_CONTROL_MODE,
                mDefaultMode);
    }

    public boolean setMode(int mode) {
        if (mode < MODE_NONE || mode > MODE_LIMIT) {
            return false;
        }

        ChargingControlProvider provider = getProviderForMode(mode);
        if (provider == null) {
            return false;
        }

        mCurrentProvider = provider;
        putInt(Settings.System.CHARGING_CONTROL_MODE, mode);
        return true;
    }

    ChargingControlProvider getProviderForMode(int mode) {
        if (mode < MODE_NONE || mode > MODE_LIMIT) {
            return null;
        }

        if (mode == MODE_LIMIT) {
            if (mLimit.isSupported()) {
                return mLimit;
            }
            if (mToggle.isSupported()) {
                return mToggle;
            }
        } else if (mode == MODE_AUTO || mode == MODE_MANUAL) {
            if (mDeadline.isSupported()) {
                return mDeadline;
            }
            if (mLimit.isSupported()) {
                return mLimit;
            }
            if (mToggle.isSupported()) {
                return mToggle;
            }
        }

        return null;
    }

    public int getStartTime() {
        return Settings.System.getInt(mContentResolver,
                Settings.System.CHARGING_CONTROL_START_TIME,
                mDefaultStartTime);
    }

    public boolean setStartTime(int time) {
        if (time < 0 || time > 24 * 60 * 60) {
            return false;
        }

        putInt(Settings.System.CHARGING_CONTROL_START_TIME, time);
        return true;
    }

    public int getTargetTime() {
        return Settings.System.getInt(mContentResolver,
                Settings.System.CHARGING_CONTROL_TARGET_TIME,
                mDefaultTargetTime);
    }

    public boolean setTargetTime(int time) {
        if (time < 0 || time > 24 * 60 * 60) {
            return false;
        }

        putInt(Settings.System.CHARGING_CONTROL_TARGET_TIME, time);
        return true;
    }

    public int getLimit() {
        return Settings.System.getInt(mContentResolver,
                Settings.System.CHARGING_CONTROL_LIMIT,
                mDefaultLimit);
    }

    public boolean setLimit(int limit) {
        if (limit < 0 || limit > 100) {
            return false;
        }

        putInt(Settings.System.CHARGING_CONTROL_LIMIT, limit);
        return true;
    }

    public boolean reset() {
        return setEnabled(mDefaultEnabled) && setMode(mDefaultMode) && setLimit(mDefaultLimit)
                && setStartTime(mDefaultStartTime) && setTargetTime(mDefaultTargetTime);
    }

    private void updateBatteryInfo(Intent intent) {
        int battStatus = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        int battPlugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        mPlugged = battPlugged != 0;
        if (battStatus == BatteryManager.BATTERY_STATUS_FULL) {
            mIsControlCancelledOnce = false;
        }
        if (mCurrentProvider.requiresBatteryLevelMonitoring()) {
            mIsPowerConnected = true;
        } else {
            mIsPowerConnected =
                    battPlugged != 0 || (battStatus != BatteryManager.BATTERY_STATUS_DISCHARGING &&
                            battStatus != BatteryManager.BATTERY_STATUS_UNKNOWN);
        }
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        if (level == -1 || scale == -1) {
            return;
        }
        mBatteryPct = level * 100 / (float) scale;
        Log.i(TAG, "mIsPowerConnected: " + mIsPowerConnected + ", mBatteryPct: " + mBatteryPct);
    }
    private void updateBatteryInfo() {
        IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent batteryStatus = mContext.registerReceiver(null, ifilter, Context.RECEIVER_EXPORTED);
        if (batteryStatus == null) {
            Log.e(TAG, "batteryStatus is NULL!");
            return;
        }
        updateBatteryInfo(batteryStatus);
    }

    @Override
    public void onStart() {
        if (mChargingControl == null) {
            return;
        }

        // Reconcile persisted settings when init replaces the HAL process.
        try {
            ServiceManager.registerForNotifications(IChargingControl.DESCRIPTOR + "/default",
                    new IServiceCallback.Stub() {
                        @Override
                        public void onRegistration(String name, IBinder binder) {
                            mHandler.post(() -> {
                                if (binder == mChargingControl.asBinder() || !binder.isBinderAlive()) {
                                    return;
                                }
                                bindProviders(IChargingControl.Stub.asInterface(binder));
                                if (isEnabled() && !mIsControlCancelledOnce) {
                                    // Let disable() release a previous hold even
                                    // if the alarm disappeared during restart.
                                    mCurrentProvider.enable();
                                } else {
                                    mCurrentProvider.reset();
                                }
                                updateBatteryInfo();
                                updateChargeControl();
                            });
                        }
                    });
        } catch (RemoteException e) {
            Log.e(TAG, "Could not observe charging HAL restarts", e);
        }

        // Battery monitoring stops while disabled. A failed reset gets
        // another opportunity on cable insertion without a timer.
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                mLimit.retryPendingReset();
            }
        }, new IntentFilter(Intent.ACTION_POWER_CONNECTED), null, mHandler);

        // Register setting observer
        registerSettings(MODE_URI, LIMIT_URI, ENABLED_URI, START_TIME_URI, TARGET_TIME_URI);

        handleSettingChange();
    }

    public boolean isChargingModeSupported(int mode) {
        try {
            return isSupported() && (mChargingControl.getSupportedMode() & mode) != 0;
        } catch (RemoteException e) {
            Log.w(TAG, "Charging HAL unavailable", e);
            return false;
        }
    }

    protected void resetInternalState() {
        mIsControlCancelledOnce = false;
        mChargingNotification.cancel();

        mCurrentProvider.reset();
    }

    protected void setChargingCancelledOnce() {
        mHandler.post(this::cancelOnceOnHandler);
    }

    private void cancelOnceOnHandler() {
        scheduleBoundary(0);
        mIsControlCancelledOnce = true;

        if (mCurrentProvider.requiresBatteryLevelMonitoring()) {
            IntentFilter disconnectFilter = new IntentFilter(
                    Intent.ACTION_POWER_DISCONNECTED);

            // Register a one-time receiver that resets internal state on power
            // disconnection
            mContext.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    Log.i(TAG, "Power disconnected, reset internal states");
                    resetInternalState();
                    mContext.unregisterReceiver(this);
                }
            }, disconnectFilter, null, mHandler);
        }

        mCurrentProvider.disable();
        mChargingNotification.cancel();
    }

    private void onPowerConnected() {
        if (mBattReceiver == null) {
            mBattReceiver = new LineageHealthBatteryBroadcastReceiver();
        } else {
             mContext.unregisterReceiver(mBattReceiver);
        }
        IntentFilter battFilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        mContext.registerReceiver(mBattReceiver, battFilter, null, mHandler);
    }

    private void onPowerDisconnected() {
        if (mBattReceiver != null) {
            mContext.unregisterReceiver(mBattReceiver);
            mBattReceiver = null;
        }

        // On disconnected, reset internal state
        resetInternalState();
    }

    private void onPowerStatus(boolean enable) {
        // Don't do anything if it is not enabled
        if (!isEnabled()) {
            return;
        }

        if (enable) {
            onPowerConnected();
            updateChargeControl();
        } else {
            onPowerDisconnected();
        }
    }

    private ChargeTime getChargeTime() {
        // Get duration to target full time
        final long currentTime = System.currentTimeMillis();
        Log.i(TAG, "Current time is " + msToString(mContext, currentTime));
        long targetTime = 0, startTime = currentTime;
        int mode = getMode();

        if (mode == MODE_AUTO) {
            // Use alarm as the target time. Maybe someday we can use a model.
            AlarmManager m = mContext.getSystemService(AlarmManager.class);
            if (m == null) {
                Log.e(TAG, "Failed to get alarm service!");
                mChargingNotification.cancel();
                return null;
            }
            AlarmManager.AlarmClockInfo alarmClockInfo = m.getNextAlarmClock();
            if (alarmClockInfo == null) {
                // We didn't find an alarm. Clear waiting flags because we can't predict anyway
                Log.w(TAG, "No alarm found, auto charging control has no effect");
                mChargingNotification.cancel();
                return null;
            }
            targetTime = alarmClockInfo.getTriggerTime();

            // Start time is 9 hours before the alarm
            startTime = targetTime - DateUtils.HOUR_IN_MILLIS * 9;
        } else if (mode == MODE_MANUAL) {
            // User manually controlled time
            startTime = getTimeMillisFromSecondOfDay(getStartTime());
            targetTime = getTimeMillisFromSecondOfDay(getTargetTime());

            if (startTime > targetTime) {
                if (currentTime > targetTime) {
                    targetTime += DateUtils.DAY_IN_MILLIS;
                } else {
                    startTime -= DateUtils.DAY_IN_MILLIS;
                }
            } else if (currentTime >= targetTime) {
                startTime += DateUtils.DAY_IN_MILLIS;
                targetTime += DateUtils.DAY_IN_MILLIS;
            }
        } else {
            Log.e(TAG, "invalid charging control mode " + mode);
            return null;
        }

        Log.i(TAG, "Got target time " + msToString(mContext, targetTime)
                + ", start time " + msToString(mContext, startTime)
                + ", current time " + msToString(mContext, currentTime));
        Log.i(TAG, "Raw: " + targetTime + ", " + startTime + ", " + currentTime);

        return new ChargeTime(startTime, targetTime);
    }

    // A suspended battery may not generate a broadcast at the top-up time.
    private void scheduleBoundary(long when) {
        if (when == mNextBoundary) return;
        AlarmManager alarms = mContext.getSystemService(AlarmManager.class);
        if (alarms == null) return;
        if (mNextBoundary != 0) alarms.cancel(mBoundary);
        mNextBoundary = when;
        if (when != 0) {
            alarms.setExact(AlarmManager.RTC_WAKEUP, when, TAG, mBoundary, mHandler);
        }
    }

    protected void updateChargeControl() {
        if (!isEnabled() || mIsControlCancelledOnce || !mIsPowerConnected) {
            scheduleBoundary(0);
            mCurrentProvider.disable();
            mChargingNotification.cancel();
            return;
        }

        int mode = getMode();
        int limit = getLimit();

        try {
            updateProvider(mode, limit);
        } catch (RuntimeException e) {
            // A provider that cannot handle the stored mode must not crash system_server.
            scheduleBoundary(0);
            Log.e(TAG, "Charging control update failed for mode " + mode, e);
            mCurrentProvider.disable();
            mChargingNotification.cancel();
        }
    }

    private void updateProvider(int mode, int limit) {
        if (mode == MODE_LIMIT) {
            scheduleBoundary(0);
            mCurrentProvider.enable();
            if (mCurrentProvider.update(mBatteryPct, limit)) {
                mChargingNotification.post(limit, mBatteryPct >= limit);
            } else {
                mChargingNotification.cancel();
            }
        } else {
            ChargeTime chargeTime = getChargeTime();
            if (chargeTime == null) {
                scheduleBoundary(0);
                // Removing the alarm invalidates any hold from the old window.
                mCurrentProvider.disable();
                mChargingNotification.cancel();
            } else {
                mCurrentProvider.enable();
                long now = System.currentTimeMillis();
                long start = chargeTime.getStartTime();
                long topUp = chargeTime.getTargetTime() - Limit.TOP_UP_MS;
                scheduleBoundary(mPlugged && mCurrentProvider == mLimit && now < topUp
                        ? (now < start ? start : topUp) : 0);
                if (mCurrentProvider.update(mBatteryPct, chargeTime.getStartTime(),
                        chargeTime.getTargetTime(), mode)) {
                    mChargingNotification.post(chargeTime.getTargetTime(),
                            mBatteryPct == 100);
                } else {
                    mChargingNotification.cancel();
                }
            }
        }

        if (mode == MODE_AUTO) {
            if (mAlarmBroadcastReceiver == null) {
                IntentFilter alarmChangedFilter = new IntentFilter(
                        android.app.AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED);
                mAlarmBroadcastReceiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        Log.i(TAG, "Alarm changed, update charge times");
                        updateChargeControl();
                    }
                };
                mContext.registerReceiver(mAlarmBroadcastReceiver, alarmChangedFilter,
                        null, mHandler);
            }
        } else {
            if (mAlarmBroadcastReceiver != null) {
                mContext.unregisterReceiver(mAlarmBroadcastReceiver);
                mAlarmBroadcastReceiver = null;
            }
        }
    }

    /**
     * Whether the current charging control mode supports supports the mode.
     * Available modes:
     *     - ${@link lineageos.health.HealthInterface#MODE_AUTO}
     *     - ${@link lineageos.health.HealthInterface#MODE_MANUAL}
     *     - ${@link lineageos.health.HealthInterface#MODE_LIMIT}
     */
    private boolean isProvideSupportCCMode(int mode) {
        return mCurrentProvider.isChargingControlModeSupported(mode);
    }

    private void handleSettingChange() {
        int mode = getMode();

        if (mIsEnabled != isEnabled()) {
            mIsEnabled = isEnabled();
            if (mIsEnabled) {
                if (mBattReceiver == null) {
                    mBattReceiver = new LineageHealthBatteryBroadcastReceiver();
                } else {
                    mContext.unregisterReceiver(mBattReceiver);
                }
                IntentFilter battFilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
                mContext.registerReceiver(mBattReceiver, battFilter, null, mHandler);
                Log.i(TAG, "Enabled charging control, start monitoring battery");
            } else {
                if (mBattReceiver != null) {
                    mContext.unregisterReceiver(mBattReceiver);
                    mBattReceiver = null;
                }
                Log.i(TAG, "Disabled charging control, stop monitoring battery");
            }
        }

        if (!isProvideSupportCCMode(mode)) {
            Log.e(TAG, "Current provider does not support mode: " + mode
                    + ", setting to default mode");
            setMode(mDefaultMode);
        }

        // Reset internal states
        resetInternalState();

        // Update battery info
        updateBatteryInfo();

        // Update based on those values
        updateChargeControl();
    }

    @Override
    protected void onSettingsChanged(Uri uri) {
        handleSettingChange();
    }

    @Override
    public void dump(PrintWriter pw) {
        pw.println();
        pw.println("ChargingControlController Configuration:");
        pw.println("  Enabled: " + isEnabled());
        pw.println("  Mode: " + getMode());
        pw.println("  Limit: " + getLimit());
        pw.println("  StartTime: " + getStartTime());
        pw.println("  TargetTime: " + getTargetTime());
        pw.println();
        pw.println("ChargingControlController State:");
        pw.println("  mIsEnabled: " + mIsEnabled);
        pw.println("  mBatteryPct: " + mBatteryPct);
        pw.println("  mIsPowerConnected: " + mIsPowerConnected);
        pw.println("  mIsNotificationPosted: " + mChargingNotification.isPosted());
        pw.println("  mIsDoneNotification: " + mChargingNotification.isDoneNotification());
        pw.println("  mIsControlCancelledOnce: " + mIsControlCancelledOnce);
        pw.println();
        mCurrentProvider.dump(pw);
    }

    /* Battery Broadcast Receiver */
    private class LineageHealthBatteryBroadcastReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {

            updateBatteryInfo(intent);
            updateChargeControl();
        }
    }

    /* A representation of start and target time */
    static final class ChargeTime {
        private final long mStartTime;
        private final long mTargetTime;

        ChargeTime(long startTime, long targetTime) {
            mStartTime = startTime;
            mTargetTime = targetTime;
        }

        public long getStartTime() {
            return mStartTime;
        }

        public long getTargetTime() {
            return mTargetTime;
        }
    }
}
