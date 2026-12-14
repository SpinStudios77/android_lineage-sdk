/*
 * SPDX-FileCopyrightText: 2016 The CyanogenMod Project
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.platform.internal.display;

import static lineageos.hardware.LiveDisplayManager.MODE_AUTO;
import static lineageos.hardware.LiveDisplayManager.MODE_DAY;
import static lineageos.hardware.LiveDisplayManager.MODE_NIGHT;
import static lineageos.hardware.LiveDisplayManager.MODE_OFF;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Resources;
import android.hardware.display.ColorDisplayManager;
import android.net.Uri;
import android.os.Handler;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.format.DateUtils;
import android.util.MathUtils;
import android.util.Range;
import android.util.Slog;
import android.view.animation.AccelerateDecelerateInterpolator;

import lineageos.hardware.LineageHardwareManager;
import lineageos.hardware.LiveDisplayManager;
import lineageos.providers.LineageSettings;
import lineageos.util.ColorUtils;

import org.lineageos.platform.internal.display.TwilightTracker.TwilightState;

import java.io.PrintWriter;
import java.util.BitSet;

public class ColorTemperatureController extends LiveDisplayFeature {

    private final DisplayHardwareController mDisplayHardware;

    private final boolean mUseTemperatureAdjustment;
    private final boolean mUseColorBalance;
    private final Range<Integer> mColorBalanceRange;
    private final Range<Integer> mColorTemperatureRange;
    private final double[] mColorBalanceCurve;

    private final int mDefaultDayTemperature;
    private final int mDefaultNightTemperature;

    private int mColorTemperature = -1;
    private int mDayTemperature;
    private int mNightTemperature;

    private final AccelerateDecelerateInterpolator mInterpolator;
    private ValueAnimator mAnimator;

    private final LineageHardwareManager mHardware;

    private static final long TWILIGHT_ADJUSTMENT_TIME = DateUtils.HOUR_IN_MILLIS / 2;

    private static final Uri DISPLAY_TEMPERATURE_DAY =
            LineageSettings.System.getUriFor(LineageSettings.System.DISPLAY_TEMPERATURE_DAY);
    private static final Uri DISPLAY_TEMPERATURE_NIGHT =
            LineageSettings.System.getUriFor(LineageSettings.System.DISPLAY_TEMPERATURE_NIGHT);

    /**
     * Devices whose display hardware can't apply color matrices (e.g. HWC 1.x) set this so
     * Android's Night Light tint goes through the color calibration HAL (in hardware) instead of
     * a SurfaceFlinger color matrix, which would force GPU composition. ColorDisplayService then
     * leaves the Night Light matrix as identity.
     */
    private static final String PROP_NIGHT_LIGHT_HW = "ro.livedisplay.night_light_hw";

    private static final Uri NIGHT_DISPLAY_ACTIVATED =
            Settings.Secure.getUriFor(Settings.Secure.NIGHT_DISPLAY_ACTIVATED);
    private static final Uri NIGHT_DISPLAY_COLOR_TEMPERATURE =
            Settings.Secure.getUriFor(Settings.Secure.NIGHT_DISPLAY_COLOR_TEMPERATURE);

    /** Display gamma, to turn Night Light's linear-space tint into a display-space scale. */
    private static final double DISPLAY_GAMMA = 2.2;

    private final boolean mNightLightInHardware;
    private final float[] mNightLightCoefficients;
    private final float[] mNightLightCoefficientsNative;
    private final int mNightLightDefaultTemperature;
    private float[] mNightLightRgb = new float[] { 1.0f, 1.0f, 1.0f };
    /** Set by the first onUpdate(): LiveDisplay's state exists from then on. */
    private boolean mStateReady;

    public ColorTemperatureController(Context context,
            Handler handler, DisplayHardwareController displayHardware) {
        super(context, handler);
        mDisplayHardware = displayHardware;
        mHardware = LineageHardwareManager.getInstance(mContext);

        mUseColorBalance = mHardware
                .isSupported(LineageHardwareManager.FEATURE_COLOR_BALANCE);
        mColorBalanceRange = mHardware.getColorBalanceRange();

        mUseTemperatureAdjustment = !mNightDisplayAvailable &&
                (mUseColorBalance || mDisplayHardware.hasColorAdjustment());

        mDefaultDayTemperature = mContext.getResources().getInteger(
                org.lineageos.platform.internal.R.integer.config_dayColorTemperature);
        mDefaultNightTemperature = mContext.getResources().getInteger(
                org.lineageos.platform.internal.R.integer.config_nightColorTemperature);

        mColorTemperatureRange = Range.create(
                mContext.getResources().getInteger(
                        org.lineageos.platform.internal.R.integer.config_minColorTemperature),
                mContext.getResources().getInteger(
                        org.lineageos.platform.internal.R.integer.config_maxColorTemperature));

        mColorBalanceCurve = org.lineageos.internal.util.MathUtils.powerCurve(
                mColorTemperatureRange.getLower(),
                mDefaultDayTemperature,
                mColorTemperatureRange.getUpper());

        mInterpolator = new AccelerateDecelerateInterpolator();

        mNightLightInHardware = mNightDisplayAvailable
                && SystemProperties.getBoolean(PROP_NIGHT_LIGHT_HW, false)
                && mDisplayHardware.hasColorAdjustment();
        mNightLightCoefficients = getFrameworkFloats(
                "config_nightDisplayColorTemperatureCoefficients");
        mNightLightCoefficientsNative = getFrameworkFloats(
                "config_nightDisplayColorTemperatureCoefficientsNative");
        mNightLightDefaultTemperature = getFrameworkInteger(
                "config_nightDisplayColorTemperatureDefault", 2850);
    }

    @Override
    public void onStart() {
        if (mNightLightInHardware) {
            // Applied from onUpdate(): LiveDisplay's state (screen on, etc.) isn't set yet here,
            // and the color animation reads it.
            registerSettings(NIGHT_DISPLAY_ACTIVATED, NIGHT_DISPLAY_COLOR_TEMPERATURE);
            return;
        }
        if (!mUseTemperatureAdjustment) {
            return;
        }

        mDayTemperature = getDayColorTemperature();
        mNightTemperature = getNightColorTemperature();

        registerSettings(DISPLAY_TEMPERATURE_DAY, DISPLAY_TEMPERATURE_NIGHT);
    }

    @Override
    public boolean getCapabilities(final BitSet caps) {
        if (mUseTemperatureAdjustment) {
            caps.set(MODE_AUTO);
            caps.set(MODE_DAY);
            caps.set(MODE_NIGHT);
            if (mUseColorBalance) {
                caps.set(LiveDisplayManager.FEATURE_COLOR_BALANCE);
            }
        }
        // Following Night Light adds no LiveDisplay mode, but the feature must stay running.
        return mUseTemperatureAdjustment || mNightLightInHardware;
    }

    @Override
    protected void onUpdate() {
        if (mNightLightInHardware) {
            mStateReady = true;
            updateNightLight();
            return;
        }
        updateColorTemperature();
    }

    @Override
    protected void onScreenStateChanged() {
        if (mNightLightInHardware) {
            if (isScreenOn()) {
                updateNightLight();
            }
            return;
        }
        if (mAnimator != null && mAnimator.isRunning() && !isScreenOn()) {
            mAnimator.cancel();
        } else {
            updateColorTemperature();
        }
    }

    @Override
    protected void onTwilightUpdated() {
        updateColorTemperature();
    }

    @Override
    protected synchronized void onSettingsChanged(Uri uri) {
        if (mNightLightInHardware) {
            updateNightLight();
            return;
        }
        if (uri == null || uri.equals(DISPLAY_TEMPERATURE_DAY)) {
            mDayTemperature = getDayColorTemperature();
        }
        if (uri == null || uri.equals(DISPLAY_TEMPERATURE_NIGHT)) {
            mNightTemperature = getNightColorTemperature();
        }
        updateColorTemperature();
    }

    @Override
    public void dump(PrintWriter pw) {
        pw.println();
        pw.println("ColorTemperatureController Configuration:");
        pw.println("  mDayTemperature=" + mDayTemperature);
        pw.println("  mNightTemperature=" + mNightTemperature);
        pw.println();
        pw.println("  ColorTemperatureController State:");
        pw.println("    mColorTemperature=" + mColorTemperature);
        pw.println("    isTransitioning=" + isTransitioning());
        pw.println("    mNightLightInHardware=" + mNightLightInHardware);
        pw.println("    mNightLightRgb=" + java.util.Arrays.toString(mNightLightRgb));
    }

    /**
     * Applies Android's Night Light tint through the color calibration HAL (KCAL on hlte), from
     * Night Light's own settings, so ColorDisplayService doesn't need a SurfaceFlinger matrix.
     */
    private synchronized void updateNightLight() {
        if (!mStateReady) {
            // A settings change before LiveDisplay's first update: onUpdate() applies it.
            return;
        }
        final boolean activated = Settings.Secure.getIntForUser(mContext.getContentResolver(),
                Settings.Secure.NIGHT_DISPLAY_ACTIVATED, 0, UserHandle.USER_CURRENT) == 1;
        int cct = Settings.Secure.getIntForUser(mContext.getContentResolver(),
                Settings.Secure.NIGHT_DISPLAY_COLOR_TEMPERATURE, -1, UserHandle.USER_CURRENT);
        if (cct < 0) {
            cct = mNightLightDefaultTemperature;
        }

        mNightLightRgb = activated ? nightLightRgb(cct) : new float[] { 1.0f, 1.0f, 1.0f };
        if (DEBUG) {
            Slog.d(TAG, "Night Light " + (activated ? cct + "K" : "off") + " -> "
                    + java.util.Arrays.toString(mNightLightRgb));
        }
        mDisplayHardware.setAdditionalAdjustment(mNightLightRgb);
    }

    /**
     * Computes Night Light's per-channel scale for a color temperature, with the same
     * coefficients as ColorDisplayService. When it would use them in linear space (every color
     * mode but "saturated"), the scale is converted to display (gamma) space, since the hardware
     * scales the encoded pixel values.
     *
     * @param cct color temperature in Kelvin
     * @return red, green and blue scales between 0 and 1
     */
    private float[] nightLightRgb(int cct) {
        boolean linear = true;
        try {
            final ColorDisplayManager cdm = mContext.getSystemService(ColorDisplayManager.class);
            linear = cdm.getColorMode() != ColorDisplayManager.COLOR_MODE_SATURATED;
        } catch (RuntimeException e) {
            Slog.w(TAG, "Can't read the color mode, assuming a linear Night Light matrix", e);
        }
        final float[] c = linear ? mNightLightCoefficients : mNightLightCoefficientsNative;
        final float[] rgb = new float[3];
        for (int i = 0; i < 3; i++) {
            float v = (c.length >= 9)
                    ? (float) cct * cct * c[i * 3] + cct * c[i * 3 + 1] + c[i * 3 + 2]
                    : 1.0f;
            v = MathUtils.constrain(v, 0.0f, 1.0f);
            rgb[i] = linear ? (float) Math.pow(v, 1.0 / DISPLAY_GAMMA) : v;
        }
        return rgb;
    }

    /**
     * Reads a float string-array resource of the framework (android package).
     *
     * @param name resource name
     * @return the parsed values, or an empty array if the resource is missing
     */
    private static float[] getFrameworkFloats(String name) {
        final Resources res = Resources.getSystem();
        final int id = res.getIdentifier(name, "array", "android");
        if (id == 0) {
            return new float[0];
        }
        final String[] values = res.getStringArray(id);
        final float[] out = new float[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = Float.parseFloat(values[i]);
        }
        return out;
    }

    /**
     * Reads an integer resource of the framework (android package).
     *
     * @param name resource name
     * @param def value to use if the resource is missing
     * @return the resource's value, or def
     */
    private static int getFrameworkInteger(String name, int def) {
        final Resources res = Resources.getSystem();
        final int id = res.getIdentifier(name, "integer", "android");
        return id == 0 ? def : res.getInteger(id);
    }

    private final Runnable mTransitionRunnable = this::updateColorTemperature;

    private boolean isTransitioning() {
        return getMode() == MODE_AUTO &&
                mColorTemperature != mDayTemperature &&
                mColorTemperature != mNightTemperature;
    }

    private synchronized void updateColorTemperature() {
        if (!mUseTemperatureAdjustment || !isScreenOn()) {
            return;
        }
        int temperature = mDayTemperature;
        int mode = getMode();

        if (mode == MODE_OFF) {
            temperature = mDefaultDayTemperature;
        } else if (mode == MODE_NIGHT) {
            temperature = mNightTemperature;
        } else if (mode == MODE_AUTO) {
            temperature = getTwilightK();
        }

        if (DEBUG) {
            Slog.d(TAG, "updateColorTemperature mode=" + mode +
                       " temperature=" + temperature + " mColorTemperature=" + mColorTemperature);
        }

        setDisplayTemperature(temperature);

        if (isTransitioning()) {
            // fire again in 30 seconds
            mHandler.postDelayed(mTransitionRunnable, DateUtils.MINUTE_IN_MILLIS / 2);
        }
    }

    /**
     * Smoothly animate the current display color balance
     */
    private synchronized void animateColorBalance(int balance) {

        // always start with the current values in the hardware
        int current = mHardware.getColorBalance();

        if (current == balance) {
            return;
        }

        long duration = 5L * Math.abs(current - balance);


        if (DEBUG) {
            Slog.d(TAG, "animateDisplayColor current=" + current +
                    " target=" + balance + " duration=" + duration);
        }

        if (mAnimator != null) {
            mAnimator.cancel();
            mAnimator.removeAllUpdateListeners();
        }

        mAnimator = ValueAnimator.ofInt(current, balance);
        mAnimator.setDuration(duration);
        mAnimator.setInterpolator(mInterpolator);
        mAnimator.addUpdateListener(animation -> {
            synchronized (ColorTemperatureController.this) {
                if (isScreenOn()) {
                    int value = (int) animation.getAnimatedValue();
                    mHardware.setColorBalance(value);
                }
            }
        });
        mAnimator.start();
    }

    /*
     * Map the color temperature to a color balance value using a power curve. This assumes the
     * correct configuration at the device level!
     */
    private int mapColorTemperatureToBalance(int temperature) {
        double z = org.lineageos.internal.util.MathUtils.powerCurveToLinear(mColorBalanceCurve,
                temperature);
        return Math.round(MathUtils.lerp((float)mColorBalanceRange.getLower(),
                (float)mColorBalanceRange.getUpper(), (float)z));
    }

    private synchronized void setDisplayTemperature(int temperature) {
        if (!mColorTemperatureRange.contains(temperature)) {
            Slog.e(TAG, "Color temperature out of range: " + temperature);
            return;
        }

        mColorTemperature = temperature;

        if (mUseColorBalance) {
            int balance = mapColorTemperatureToBalance(temperature);
            Slog.d(TAG, "Set color balance = " + balance + " (temperature=" + temperature + ")");
            animateColorBalance(balance);
            return;
        }

        final float[] rgb = ColorUtils.temperatureToRGB(temperature);
        if (mDisplayHardware.setAdditionalAdjustment(rgb)) {
            if (DEBUG) {
                Slog.d(TAG, "Adjust display temperature to " + temperature + "K");
            }
        }
    }

    /**
     * Where is the sun anyway? This calculation determines day or night, and scales
     * the value around sunset/sunrise for a smooth transition.
     *
     * @param now
     * @param sunset
     * @param sunrise
     * @return float between 0 and 1
     */
    private float adj(long now, long sunset, long sunrise) {
        if (sunset < 0 || sunrise < 0
                || now < (sunset - TWILIGHT_ADJUSTMENT_TIME)
                || now > (sunrise + TWILIGHT_ADJUSTMENT_TIME)) {
            // More than 0.5hr after civil sunrise or before civil sunset
            return 1.0f;
        }

        // Scale the transition into night mode in 0.5hr before civil sunset
        if (now <= sunset) {
            return mInterpolator.getInterpolation((float) (sunset - now)
                    / TWILIGHT_ADJUSTMENT_TIME);
        }

        // Scale the transition into day mode in 0.5hr after civil sunrise
        if (now >= sunrise) {
            return mInterpolator.getInterpolation((float) (now - sunrise)
                    / TWILIGHT_ADJUSTMENT_TIME);
        }

        // More than 0.5hr past civil sunset
        return 0.0f;
    }

    /**
     * Determine the color temperature we should use for the display based on
     * the position of the sun.
     *
     * @return color temperature in Kelvin
     */
    private int getTwilightK() {
        float adjustment = 1.0f;
        final TwilightState twilight = getTwilight();

        if (twilight != null) {
            final long now = System.currentTimeMillis();
            adjustment = adj(now, twilight.getYesterdaySunset(), twilight.getTodaySunrise()) *
                    adj(now, twilight.getTodaySunset(), twilight.getTomorrowSunrise());
        }

        return (int)MathUtils.lerp(mNightTemperature, mDayTemperature, adjustment);
    }

    int getDefaultDayTemperature() {
        return mDefaultDayTemperature;
    }

    int getDefaultNightTemperature() {
        return mDefaultNightTemperature;
    }

    int getColorTemperature() {
        return mColorTemperature;
    }

    int getDayColorTemperature() {
        return getInt(LineageSettings.System.DISPLAY_TEMPERATURE_DAY,
                mDefaultDayTemperature);
    }

    void setDayColorTemperature(int temperature) {
        putInt(LineageSettings.System.DISPLAY_TEMPERATURE_DAY, temperature);
    }

    int getNightColorTemperature() {
        return getInt(LineageSettings.System.DISPLAY_TEMPERATURE_NIGHT,
                mDefaultNightTemperature);
    }

    void setNightColorTemperature(int temperature) {
        putInt(LineageSettings.System.DISPLAY_TEMPERATURE_NIGHT, temperature);
    }

    Range<Integer> getColorTemperatureRange() {
        return mColorTemperatureRange;
    }

    Range<Integer> getColorBalanceRange() {
        return mColorBalanceRange;
    }
}
