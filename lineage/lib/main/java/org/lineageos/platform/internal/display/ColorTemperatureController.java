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

    /**
     * Same as {@link #PROP_NIGHT_LIGHT_HW} for Extra dim (reduce bright colors): its dimming goes
     * through the color calibration HAL, multiplied with Night Light, and ColorDisplayService
     * leaves its matrix as identity.
     */
    private static final String PROP_EXTRA_DIM_HW = "ro.livedisplay.extra_dim_hw";

    private static final Uri REDUCE_BRIGHT_COLORS_ACTIVATED =
            Settings.Secure.getUriFor(Settings.Secure.REDUCE_BRIGHT_COLORS_ACTIVATED);
    private static final Uri REDUCE_BRIGHT_COLORS_LEVEL =
            Settings.Secure.getUriFor(Settings.Secure.REDUCE_BRIGHT_COLORS_LEVEL);

    /** Display gamma, to turn Extra dim's linear-space scale into a display-space one. */
    private static final double DISPLAY_GAMMA = 2.2;

    private final boolean mNightLightInHardware;
    private final float[] mNightLightCoefficients;
    private final float[] mNightLightCoefficientsNative;
    private final int mNightLightDefaultTemperature;
    private final int mNightLightMinTemperature;
    private final int mNightLightMaxTemperature;

    /** How much Night Light's steps are bent, see {@link #nightLightRgb}. */
    private static final float NIGHT_LIGHT_BEND = 0.12f;
    private float[] mNightLightRgb = new float[] { 1.0f, 1.0f, 1.0f };

    private final boolean mExtraDimInHardware;
    private final float[] mExtraDimCoefficients;
    private final float[] mExtraDimCoefficientsNonlinear;
    private final int mExtraDimDefaultLevel;
    private float mExtraDimScale = 1.0f;

    /** Whether this controller applies Night Light and/or Extra dim in hardware. */
    private final boolean mTintInHardware;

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
        mNightLightMinTemperature = getFrameworkInteger(
                "config_nightDisplayColorTemperatureMin", 2596);
        mNightLightMaxTemperature = getFrameworkInteger(
                "config_nightDisplayColorTemperatureMax", 4082);

        // Not with LiveDisplay's own color temperature, which uses the same adjustment slot.
        mExtraDimInHardware = !mUseTemperatureAdjustment
                && SystemProperties.getBoolean(PROP_EXTRA_DIM_HW, false)
                && mDisplayHardware.hasColorAdjustment();
        mExtraDimCoefficients = getFrameworkFloats("config_reduceBrightColorsCoefficients");
        mExtraDimCoefficientsNonlinear = getFrameworkFloats(
                "config_reduceBrightColorsCoefficientsNonlinear");
        mExtraDimDefaultLevel = getFrameworkInteger(
                "config_reduceBrightColorsStrengthDefault", 50);

        mTintInHardware = mNightLightInHardware || mExtraDimInHardware;
    }

    @Override
    public void onStart() {
        if (mTintInHardware) {
            // Applied from onUpdate(): LiveDisplay's state (screen on, etc.) isn't set yet here,
            // and the color animation reads it.
            if (mNightLightInHardware) {
                registerSettings(NIGHT_DISPLAY_ACTIVATED, NIGHT_DISPLAY_COLOR_TEMPERATURE);
            }
            if (mExtraDimInHardware) {
                registerSettings(REDUCE_BRIGHT_COLORS_ACTIVATED, REDUCE_BRIGHT_COLORS_LEVEL);
            }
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
        // Following Night Light / Extra dim adds no LiveDisplay mode, but the feature must stay
        // running.
        return mUseTemperatureAdjustment || mTintInHardware;
    }

    @Override
    protected void onUpdate() {
        if (mTintInHardware) {
            mStateReady = true;
            updateHardwareTint();
            return;
        }
        updateColorTemperature();
    }

    @Override
    protected void onScreenStateChanged() {
        if (mTintInHardware) {
            if (isScreenOn()) {
                updateHardwareTint();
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
        if (mTintInHardware) {
            updateHardwareTint();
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
        pw.println("    mExtraDimInHardware=" + mExtraDimInHardware);
        pw.println("    mExtraDimScale=" + mExtraDimScale);
    }

    /**
     * Applies Android's Night Light tint and Extra dim through the color calibration HAL (KCAL on
     * hlte), from their own settings, multiplied into one additional adjustment, so
     * ColorDisplayService doesn't need SurfaceFlinger matrices for them.
     */
    private synchronized void updateHardwareTint() {
        if (!mStateReady) {
            // A settings change before LiveDisplay's first update: onUpdate() applies it.
            return;
        }
        final boolean linear = isLinearColorMatrix();

        mNightLightRgb = new float[] { 1.0f, 1.0f, 1.0f };
        boolean nightLight = false;
        int cct = -1;
        if (mNightLightInHardware) {
            nightLight = getSecureInt(Settings.Secure.NIGHT_DISPLAY_ACTIVATED, 0) == 1;
            cct = getSecureInt(Settings.Secure.NIGHT_DISPLAY_COLOR_TEMPERATURE, -1);
            if (cct < 0) {
                cct = mNightLightDefaultTemperature;
            }
            if (nightLight) {
                mNightLightRgb = nightLightRgb(cct, linear);
            }
        }

        mExtraDimScale = 1.0f;
        boolean extraDim = false;
        int level = -1;
        if (mExtraDimInHardware) {
            extraDim = getSecureInt(Settings.Secure.REDUCE_BRIGHT_COLORS_ACTIVATED, 0) == 1;
            level = getSecureInt(Settings.Secure.REDUCE_BRIGHT_COLORS_LEVEL,
                    mExtraDimDefaultLevel);
            if (extraDim) {
                mExtraDimScale = extraDimScale(level, linear);
            }
        }

        final float[] rgb = new float[3];
        for (int i = 0; i < 3; i++) {
            rgb[i] = mNightLightRgb[i] * mExtraDimScale;
        }
        if (DEBUG) {
            Slog.d(TAG, "Night Light " + (nightLight ? cct + "K" : "off") + ", Extra dim "
                    + (extraDim ? level + "%" : "off") + " -> " + java.util.Arrays.toString(rgb));
        }
        mDisplayHardware.setAdditionalAdjustment(rgb);
    }

    /**
     * Reads a Settings.Secure integer for the current user.
     *
     * @param name setting name
     * @param def value when unset
     * @return the setting's value, or def
     */
    private int getSecureInt(String name, int def) {
        return Settings.Secure.getIntForUser(mContext.getContentResolver(), name, def,
                UserHandle.USER_CURRENT);
    }

    /**
     * Tells whether ColorDisplayService applies its tints in linear space, which it does in every
     * color mode but "saturated".
     *
     * @return true for linear-space tints (they then need converting to display gamma)
     */
    private boolean isLinearColorMatrix() {
        try {
            final ColorDisplayManager cdm = mContext.getSystemService(ColorDisplayManager.class);
            return cdm.getColorMode() != ColorDisplayManager.COLOR_MODE_SATURATED;
        } catch (RuntimeException e) {
            Slog.w(TAG, "Can't read the color mode, assuming linear color matrices", e);
            return true;
        }
    }

    /**
     * Computes Extra dim's scale for a strength level, with the same coefficients as
     * ReduceBrightColorsTintController, converted to display (gamma) space when it would apply
     * it in linear space.
     *
     * @param level strength in percent (0-100)
     * @param linear whether ColorDisplayService uses linear-space matrices
     * @return the scale for all three channels, between 0 and 1
     */
    private float extraDimScale(int level, boolean linear) {
        final float[] c = linear ? mExtraDimCoefficients : mExtraDimCoefficientsNonlinear;
        if (c.length < 3) {
            return 1.0f;
        }
        final float p = MathUtils.constrain(level, 0, 100) / 100f;
        final float v = MathUtils.constrain(p * p * c[0] + p * c[1] + c[2], 0.0f, 1.0f);
        return linear ? (float) Math.pow(v, 1.0 / DISPLAY_GAMMA) : v;
    }

    /**
     * Computes Night Light's per-channel scale for a color temperature, with the same
     * coefficients as ColorDisplayService. They are not converted to display (gamma) space:
     * SurfaceFlinger's RenderEngine applies them to the encoded pixel values, too, even if they
     * are meant for linear ones. Converted ones only have half the effect (at the strongest
     * setting 70 % of the blue is left instead of 46 %).
     *
     * Only the two ends of the slider come from the coefficients. In between, equal steps of the
     * slider lead to steps of about the same visible size (CIEDE2000 on white and grey, biggest
     * against smallest: 1.2 and 1.1 instead of 1.2 and 1.4).
     *
     * @param cct color temperature in Kelvin
     * @param linear whether ColorDisplayService uses linear-space matrices
     * @return red, green and blue scales between 0 and 1
     */
    private float[] nightLightRgb(int cct, boolean linear) {
        final float[] c = linear ? mNightLightCoefficients : mNightLightCoefficientsNative;
        final float[] rgb = new float[] { 1.0f, 1.0f, 1.0f };
        if (c.length < 9 || mNightLightMaxTemperature <= mNightLightMinTemperature) {
            return rgb;
        }
        final float position = MathUtils.constrain((float) (cct - mNightLightMinTemperature)
                / (mNightLightMaxTemperature - mNightLightMinTemperature), 0.0f, 1.0f);
        final float share = position * (1.0f + NIGHT_LIGHT_BEND * (1.0f - position));
        for (int i = 0; i < 3; i++) {
            final float strong = nightLightScale(c, i, mNightLightMinTemperature);
            final float weak = nightLightScale(c, i, mNightLightMaxTemperature);
            rgb[i] = strong + (weak - strong) * share;
        }
        return rgb;
    }

    /**
     * Computes what AOSP's coefficients say for one channel.
     *
     * @param c nine coefficients, three for each channel
     * @param channel 0 for red, 1 for green, 2 for blue
     * @param cct color temperature in Kelvin
     * @return the scale of the channel, between 0 and 1
     */
    private static float nightLightScale(float[] c, int channel, int cct) {
        return MathUtils.constrain((float) cct * cct * c[channel * 3]
                + cct * c[channel * 3 + 1] + c[channel * 3 + 2], 0.0f, 1.0f);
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
