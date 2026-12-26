// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.statusbar;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.StatusBarManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.UserHandle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService.Ranking;
import android.service.notification.NotificationListenerService.RankingMap;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.TextView;

import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Main-thread Scout features. All settings default to off. No notification history or network. */
public final class ScoutSurfaces implements SensorEventListener {
    private static final String TAG = "ScoutSurfaces";
    private static final String PREFIX = "scout_extras_";
    private static ScoutSurfaces sCurrent;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Context mContext;
    private final ViewGroup mRoot;
    private final Context mPanelContext;
    private final WindowManager mWindows;
    private final PowerManager mPower;
    private final KeyguardManager mLock;
    private final SensorManager mSensors;
    private final Sensor mProximity;
    private final AudioManager mAudio;
    private final ScoutPolicy.Wave mWave = new ScoutPolicy.Wave();
    private final Strip mStrip = new Strip();
    private final Runnable mHide = this::hide;
    private boolean mOwner;
    private boolean mListening;
    private boolean mLocked;
    private boolean mDozing;
    private boolean mStripAttached;
    private boolean mPublicInfo;
    private boolean mAlerts;
    private boolean mMusic;
    private int mClock;
    private int mAction;
    private ZoneId mZone;
    private String mWeatherApp;
    private String mWeatherKey;
    private String mDegrees;
    private String mTrackKey;
    private String mTrack;
    private String mAlertKey;
    private TextView mBanner;

    private final ContentObserver mChanges = new ContentObserver(mMain) {
        @Override public void onChange(boolean selfChange) {
            safely(() -> reload());
        }
    };
    private final BroadcastReceiver mEvents = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            safely(() -> {
                if (Intent.ACTION_USER_SWITCHED.equals(intent.getAction())) {
                    reload();
                } else {
                    if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) hide();
                    updateSensor();
                }
            });
        }
    };

    private static void safely(Runnable operation) {
        try {
            operation.run();
        } catch (RuntimeException failure) {
            // Optional surfaces must not interrupt shade or notification delivery.
            Log.w(TAG, "Optional surface unavailable: " + failure.getClass().getSimpleName());
        }
    }

    public static void attach(ViewGroup root) {
        if (!"scout".equals(Build.DEVICE) || root == null
                || root.getContext().getDisplayId() != Display.DEFAULT_DISPLAY) return;
        safely(() -> {
            if (sCurrent != null) sCurrent.detach();
            sCurrent = new ScoutSurfaces(root);
            sCurrent.start();
        });
    }

    public static void state(ViewGroup root, boolean dozing, boolean locked) {
        ScoutSurfaces ui = sCurrent;
        if (ui == null || ui.mRoot != root || (dozing == ui.mDozing && locked == ui.mLocked)) return;
        safely(() -> {
            ui.mDozing = dozing;
            ui.mLocked = locked;
            org.halcyon.liquid.Liquid.systemState(ui.mOwner, dozing);
            if (locked || dozing) ui.hide();
            ui.updateSensor();
            ui.drawStrip();
        });
    }

    public static void tick() {
        ScoutSurfaces ui = sCurrent;
        if (ui != null && ui.mDozing && ui.mClock != 0) safely(ui::drawStrip);
    }

    static void posted(StatusBarNotification sbn, RankingMap map, boolean fresh) {
        ScoutSurfaces ui = sCurrent;
        if (ui != null && ui.mOwner && (ui.mAlerts || ui.mClock != 0)) {
            safely(() -> ui.handle(sbn, map, fresh));
        }
    }

    static void removed(String key) {
        ScoutSurfaces ui = sCurrent;
        if (ui != null) safely(() -> ui.forget(key));
    }

    private ScoutSurfaces(ViewGroup root) {
        mRoot = root;
        mContext = root.getContext();
        // A shade WindowContext is tied to TYPE_NOTIFICATION_SHADE. Use a separate
        // context for this non-focusable status bar sub-panel.
        mPanelContext = mContext.getApplicationContext().createWindowContext(
                mContext.getDisplay(), WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL, null);
        mWindows = mPanelContext.getSystemService(WindowManager.class);
        mPower = mContext.getSystemService(PowerManager.class);
        mLock = mContext.getSystemService(KeyguardManager.class);
        mSensors = mContext.getSystemService(SensorManager.class);
        mProximity = mSensors.getDefaultSensor(Sensor.TYPE_PROXIMITY);
        mAudio = mContext.getSystemService(AudioManager.class);
    }

    @SuppressLint("RegisterReceiverViaContext")
    private void start() {
        for (String suffix : new String[]{"alerts", "wave", "clock", "zone", "music", "weather"}) {
            mContext.getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(PREFIX + suffix), false, mChanges, UserHandle.USER_SYSTEM);
        }
        mContext.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(
                Settings.Secure.LOCK_SCREEN_SHOW_NOTIFICATIONS), false, mChanges, UserHandle.USER_SYSTEM);
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(Intent.ACTION_USER_SWITCHED);
        mContext.registerReceiver(mEvents, filter, Context.RECEIVER_NOT_EXPORTED);
        mRoot.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { }
            @Override public void onViewDetachedFromWindow(View view) {
                view.removeOnAttachStateChangeListener(this);
                if (sCurrent == ScoutSurfaces.this) safely(ScoutSurfaces.this::detach);
            }
        });
        reload();
    }

    private void detach() {
        sCurrent = null;
        hide();
        mRoot.getOverlay().remove(mStrip);
        mSensors.unregisterListener(this);
        mContext.getContentResolver().unregisterContentObserver(mChanges);
        mContext.unregisterReceiver(mEvents);
    }

    private int option(String name) {
        return mOwner ? Settings.Secure.getIntForUser(mContext.getContentResolver(),
                PREFIX + name, 0, UserHandle.USER_SYSTEM) : 0;
    }

    private String text(String name) {
        return mOwner ? Settings.Secure.getStringForUser(mContext.getContentResolver(),
                PREFIX + name, UserHandle.USER_SYSTEM) : null;
    }

    private void reload() {
        hide();
        mOwner = ActivityManager.getCurrentUser() == UserHandle.USER_SYSTEM;
        org.halcyon.liquid.Liquid.systemState(mOwner, mDozing);
        mPublicInfo = mOwner && Settings.Secure.getIntForUser(mContext.getContentResolver(),
                Settings.Secure.LOCK_SCREEN_SHOW_NOTIFICATIONS, 0, UserHandle.USER_SYSTEM) != 0;
        mAlerts = option("alerts") == 1;
        mWave.reset();
        mAction = option("wave");
        mClock = option("clock");
        mMusic = option("music") == 1;
        String app = text("weather");
        if (!mPublicInfo || mClock == 0 || !TextUtils.equals(app, mWeatherApp)) {
            mWeatherKey = mDegrees = null;
        }
        mWeatherApp = app;
        if (!mPublicInfo || !mMusic || mClock == 0) mTrackKey = mTrack = null;
        String zone = text("zone");
        mZone = null;
        if (!TextUtils.isEmpty(zone) && ZoneId.getAvailableZoneIds().contains(zone)) {
            mZone = ZoneId.of(zone);
        }
        updateSensor();
        drawStrip();
    }

    private boolean unlocked() {
        return mOwner && !mLocked && !mDozing && mPower.isInteractive()
                && !mLock.isKeyguardLocked() && !mLock.isDeviceLocked();
    }

    private void updateSensor() {
        boolean want = mAction > 0 && mAction <= 3 && mProximity != null && unlocked();
        if (want == mListening) return;
        mWave.reset();
        if (want) {
            mListening = mSensors.registerListener(this, mProximity, SensorManager.SENSOR_DELAY_NORMAL,
                    mMain);
        } else {
            mSensors.unregisterListener(this);
            mListening = false;
        }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    @Override public void onSensorChanged(SensorEvent event) {
        if (!mListening || event.sensor != mProximity) return;
        boolean near = event.values[0] < Math.min(5f, mProximity.getMaximumRange());
        if (!mWave.sample(event.timestamp / 1_000_000L, near)) return;
        safely(() -> {
            if (!unlocked() || mAudio.getMode() != AudioManager.MODE_NORMAL) return;
            StatusBarManager bar = mContext.getSystemService(StatusBarManager.class);
            if (mAction == 1) bar.expandNotificationsPanel();
            if (mAction == 2) bar.expandSettingsPanel();
            if (mAction == 3) {
                BatteryManager battery = mContext.getSystemService(BatteryManager.class);
                int percent = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (percent >= 0 && percent <= 100) banner(percent + "%", null);
            }
        });
    }

    private void forget(String key) {
        if (key.equals(mAlertKey)) hide();
        if (key.equals(mWeatherKey)) mDegrees = mWeatherKey = null;
        if (key.equals(mTrackKey)) mTrack = mTrackKey = null;
        if (mStripAttached) drawStrip();
    }

    private void handle(StatusBarNotification sbn, RankingMap map, boolean fresh) {
        if (sbn.getUserId() != UserHandle.USER_SYSTEM) return;
        Notification n = sbn.getNotification();
        String key = sbn.getKey();
        boolean update = key.equals(mAlertKey);
        forget(key);
        Ranking rank = new Ranking();
        if (map == null || !map.getRanking(key, rank) || rank.isSuspended()
                || n.visibility == Notification.VISIBILITY_SECRET
                || (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        // AOD only accepts explicitly public metadata selected by the user.
        int visibility = rank.getLockscreenVisibilityOverride();
        if (mPublicInfo && mClock != 0 && n.visibility == Notification.VISIBILITY_PUBLIC
                && visibility != Notification.VISIBILITY_PRIVATE && visibility != Notification.VISIBILITY_SECRET
                && (rank.getSuppressedVisualEffects() & NotificationManager.Policy.SUPPRESSED_EFFECT_AMBIENT) == 0
                && n.extras != null) {
            if (sbn.isOngoing() && sbn.getPackageName().equals(mWeatherApp)) {
                String degrees = ScoutPolicy.temperature(n.extras.getCharSequence(Notification.EXTRA_TITLE));
                if (degrees == null) {
                    degrees = ScoutPolicy.temperature(n.extras.getCharSequence(Notification.EXTRA_TEXT));
                }
                if (degrees != null) {
                    mWeatherKey = key;
                    mDegrees = degrees;
                }
            }
            if (mMusic && n.isMediaNotification()) {
                CharSequence name = n.extras.getCharSequence(Notification.EXTRA_TITLE);
                if (!TextUtils.isEmpty(name)) {
                    mTrack = name.subSequence(0, Math.min(48, name.length())).toString()
                            .replaceAll("[\\p{Cc}\\p{Cf}]", " ").trim();
                    mTrackKey = key;
                }
            }
            if (mStripAttached) drawStrip();
        }
        if (!fresh || update || !mAlerts || !unlocked()) return;
        int suppressed = NotificationManager.Policy.SUPPRESSED_EFFECT_PEEK
                | NotificationManager.Policy.SUPPRESSED_EFFECT_STATUS_BAR
                | NotificationManager.Policy.SUPPRESSED_EFFECT_NOTIFICATION_LIST;
        if (!ScoutPolicy.canShow(!mLock.isKeyguardLocked(), mPower.isInteractive(),
                !rank.matchesInterruptionFilter(), (rank.getSuppressedVisualEffects() & suppressed) != 0,
                sbn.isOngoing(), rank.getImportance())) return;
        if (mContext.getSystemService(NotificationManager.class).getCurrentInterruptionFilter()
                != NotificationManager.INTERRUPTION_FILTER_ALL) return;
        // Only the app label is shown. Tapping opens the system shade, never the sender's intent.
        try {
            CharSequence label = mContext.getPackageManager().getApplicationLabel(
                    mContext.getPackageManager().getApplicationInfo(sbn.getPackageName(), 0));
            banner(label.toString(), key);
        } catch (android.content.pm.PackageManager.NameNotFoundException removed) {
            // Package was removed before delivery.
        }
    }

    private int dp(int value) {
        return Math.round(value * mRoot.getResources().getDisplayMetrics().density);
    }

    private void banner(String label, String key) {
        if (!unlocked() || mRoot.getResources().getConfiguration().orientation
                != Configuration.ORIENTATION_PORTRAIT) return;
        hide();
        WindowInsets insets = mRoot.getRootWindowInsets();
        DisplayCutout cutout = insets == null ? null : insets.getDisplayCutout();
        int safe = cutout == null ? dp(38) : cutout.getSafeInsetTop();
        TextView v = new TextView(mPanelContext);
        v.setText(label);
        v.setSingleLine();
        v.setEllipsize(TextUtils.TruncateAt.END);
        v.setGravity(Gravity.CENTER);
        v.setTextSize(14);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setTextColor(Color.WHITE);
        v.setPadding(dp(18), safe, dp(18), dp(10));
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(28));
        shape.setColor(0xe6000000);
        v.setBackground(shape);
        LiquidPanel.install(v, org.halcyon.liquid.LiquidPolicy.CUTOUT);
        v.setOnClickListener(view -> safely(() -> {
            hide();
            if (unlocked()) mContext.getSystemService(StatusBarManager.class).expandNotificationsPanel();
        }));
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(dp(188),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_SECURE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setFitInsetsTypes(0);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.setTitle("Scout cutout");
        mWindows.addView(v, lp);
        mBanner = v;
        mAlertKey = key;
        v.setAlpha(0f);
        v.setScaleX(0.52f);
        v.setScaleY(0.72f);
        v.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(220)
                .setInterpolator(new android.view.animation.OvershootInterpolator(1.1f))
                .start();
        mMain.postDelayed(mHide, 3200);
    }

    private void hide() {
        mMain.removeCallbacks(mHide);
        TextView old = mBanner;
        mBanner = null;
        mAlertKey = null;
        if (old != null) {
            old.animate().cancel();
            try {
                mWindows.removeViewImmediate(old);
            } catch (IllegalArgumentException alreadyDetached) {
                // The window may already have been removed with its display.
            }
        }
    }

    private void drawStrip() {
        boolean visible = mOwner && mDozing && mClock > 0 && mClock <= 3;
        if (visible != mStripAttached) {
            if (visible) mRoot.getOverlay().add(mStrip);
            else mRoot.getOverlay().remove(mStrip);
            mStripAttached = visible;
        }
        if (visible) {
            mStrip.setBounds(0, 0, mRoot.getWidth(), mRoot.getHeight());
            mStrip.refresh();
        }
    }

    /** A secondary clock, drawn only on the existing doze surface. No wakeup timer. */
    private final class Strip extends Drawable {
        private final android.text.TextPaint mPaint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
        private String mLine = "";
        private String mMedia = "";

        void refresh() {
            ZoneId zone = mZone == null ? ZoneId.systemDefault() : mZone;
            LocalTime now = LocalTime.now(zone);
            String pattern = mClock == 2 ? "h:mm a" : mClock == 3 ? "HH · mm" : "HH:mm";
            mLine = now.format(DateTimeFormatter.ofPattern(pattern, Locale.getDefault()));
            if (mZone != null) {
                String id = zone.getId();
                mLine += "  " + id.substring(id.lastIndexOf('/') + 1).replace('_', ' ');
            }
            if (mDegrees != null) mLine += "   " + mDegrees;
            mMedia = mMusic && mTrack != null && mAudio.isMusicActive() ? "♫  " + mTrack : "";
            invalidateSelf();
        }

        @Override public void draw(Canvas canvas) {
            int width = getBounds().width();
            if (width <= 0 || getBounds().height() < width) return;
            int phase = (int) ((System.currentTimeMillis() / 60000L) % 9);
            float x = width * .5f + dp((phase % 3 - 1) * 6);
            float y = getBounds().height() * .125f + dp((phase / 3 - 1) * 5);
            mPaint.setTextAlign(Paint.Align.CENTER);
            mPaint.setColor(0xffadbcbb);
            mPaint.setTypeface(mClock == 3 ? Typeface.MONOSPACE : Typeface.DEFAULT_BOLD);
            mPaint.setTextSize(dp(16));
            canvas.drawText(fit(mLine, width), x, y, mPaint);
            if (!mMedia.isEmpty()) {
                mPaint.setTextSize(dp(12));
                mPaint.setTypeface(Typeface.DEFAULT);
                canvas.drawText(fit(mMedia, width), x, y + dp(19), mPaint);
            }
        }

        private String fit(String line, int width) {
            return TextUtils.ellipsize(line, mPaint, width * .78f, TextUtils.TruncateAt.END).toString();
        }

        @Override public void setAlpha(int alpha) { mPaint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { mPaint.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
