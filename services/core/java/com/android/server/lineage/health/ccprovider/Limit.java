/*
* SPDX-FileCopyrightText: 2024-2025 The LineageOS Project
* SPDX-License-Identifier: Apache-2.0
*/

package com.android.server.lineage.health.ccprovider;

import static com.android.internal.lineage.health.HealthInterface.MODE_AUTO;
import static com.android.internal.lineage.health.HealthInterface.MODE_LIMIT;
import static com.android.internal.lineage.health.HealthInterface.MODE_MANUAL;

import android.content.Context;
import android.provider.Settings;
import android.text.format.DateUtils;
import android.util.Log;

import com.android.internal.R;

import vendor.lineage.health.ChargingControlSupportedMode;
import vendor.lineage.health.ChargingLimitInfo;
import vendor.lineage.health.IChargingControl;

import java.io.PrintWriter;

public class Limit extends ChargingControlProvider {
    protected final int mChargingLimitMargin;
    private boolean mResetPending;

    public Limit(IChargingControl chargingControl, Context context) {
        super(context, chargingControl);

        boolean isBypassSupported = isHALModeSupported(ChargingControlSupportedMode.BYPASS);
        if (!isBypassSupported) {
            mChargingLimitMargin =
                    mContext.getResources()
                            .getInteger(R.integer.config_chargingControlBatteryRechargeMargin);
        } else {
            mChargingLimitMargin = 1;
        }
        Log.i(TAG, "isBypassSupported: " + isBypassSupported);
    }

    @Override
    protected boolean onBatteryChanged(float currentPct, int targetPct) {
        Log.i(TAG, "Current battery level: " + currentPct + ", target: " + targetPct);
        return setChargingLimit(targetPct, false);
    }

    /**
     * Scheduled modes on limit-only hardware: inside the window, hold the battery at the
     * configured limit, then let it charge to full for the last {@link #TOP_UP_MS} before the
     * target time; outside the window charge normally.
     */
    @Override
    protected boolean onBatteryChanged(float batteryPct, long startTime, long targetTime,
            int configMode) {
        if (configMode != MODE_AUTO && configMode != MODE_MANUAL) {
            Log.e(TAG, "onBatteryChanged called with unsupported mode: " + configMode);
            return false;
        }
        final long now = System.currentTimeMillis();
        final boolean hold = now >= startTime && now < targetTime - TOP_UP_MS;
        final int limit = hold ? Settings.System.getInt(mContext.getContentResolver(),
                Settings.System.CHARGING_CONTROL_LIMIT, 80) : 100;
        Log.i(TAG, "Scheduled limit: " + limit + " (battery " + batteryPct + ")");
        return setChargingLimit(limit, false);
    }

    public static final long TOP_UP_MS = DateUtils.HOUR_IN_MILLIS;

    @Override
    protected void onEnabled() {
        // The first update reconciles the pair. Rebinding the HAL must
        // preserve an existing hold inside an unchanged recharge window.
    }

    @Override
    protected void onDisable() {
        onReset();
    }

    @Override
    protected void onReset() {
        // Force the transition even when a legacy 0/100 pair looks disabled.
        mResetPending = !setChargingLimit(100, true);
    }

    public void retryPendingReset() {
        if (mResetPending && !isEnabled()) onReset();
    }

    private boolean setChargingLimit(int targetPct, boolean force) {
        mResetPending = false;
        // Restrict the adaptive charge window to the supported Scout range.
        if (targetPct < 70 || targetPct > 100) targetPct = 100;
        ChargingLimitInfo limit = new ChargingLimitInfo();
        limit.min = targetPct == 100 ? 0
                : Math.max(1, targetPct - Math.max(1, mChargingLimitMargin));
        limit.max = targetPct;
        if (!force) {
            try {
                ChargingLimitInfo current = mChargingControl.getChargingLimit();
                if (current.min == limit.min && current.max == limit.max) return true;
            } catch (Exception e) {
                Log.w(TAG, "Cannot read limits, attempting explicit update", e);
            }
        }
        try {
            mChargingControl.setChargingLimit(limit);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to set charging limit", e);
            return false;
        }
    }

    @Override
    public boolean isSupported() {
        return isHALModeSupported(ChargingControlSupportedMode.LIMIT);
    }

    @Override
    public boolean requiresBatteryLevelMonitoring() {
        return !isHALModeSupported(ChargingControlSupportedMode.BYPASS);
    }

    @Override
    public boolean isChargingControlModeSupported(int mode) {
        return mode == MODE_AUTO || mode == MODE_MANUAL || mode == MODE_LIMIT;
    }

    @Override
    public void dump(PrintWriter pw) {
        pw.println("Provider: " + getClass().getName());
    }
}
