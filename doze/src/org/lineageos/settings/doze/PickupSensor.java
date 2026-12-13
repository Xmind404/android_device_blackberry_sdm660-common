/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.lineageos.settings.doze;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * "Lift to check phone" for sensor hubs without a pick up gesture sensor.
 *
 * Wake-up motion sensors, which run on the sensor hub while the phone sleeps, tell that the phone
 * started to move. The accelerometer is then read for a moment to find out whether the phone was
 * brought to a position in which the user looks at the screen. If so, and if the proximity sensor
 * isn't covered, the ambient display is pulsed, the screen is never fully woken up.
 *
 * To debug: adb shell setprop log.tag.PickupSensor DEBUG
 */
public class PickupSensor {

    private static final String TAG = "PickupSensor";

    // Absolute motion detector of the Qualcomm sensor hub, reports when the phone starts and stops
    // moving. It only wakes up the phone thanks to the sensors.ssc.so fixup in extract-files.py.
    private static final String QTI_AMD_SENSOR_TYPE = "com.qti.sensor.amd";

    // How long the position is watched after a motion event, and after the phone was last turned
    private static final long CHECK_DURATION_MS = 2500;
    // Limit for a phone that doesn't stop turning
    private static final long MAX_CHECK_DURATION_MS = 8000;
    private static final long WAKE_LOCK_TIMEOUT_MS = MAX_CHECK_DURATION_MS + 1000;
    private static final int ACCEL_PERIOD_US = 10 * 1000;

    // Right after the screen turned off the phone is usually still being put down, don't pulse
    // until it wasn't turned for this long
    private static final long SETTLE_DURATION_MS = 1000;
    // Minimum time between two pulses
    private static final long MIN_PULSE_INTERVAL_MS = 2000;

    // Weight of a new accelerometer sample in the gravity estimate
    private static final float GRAVITY_ALPHA = 0.3f;
    // The phone is being shaken or dropped outside of this range, in m/s^2
    private static final float MIN_GRAVITY = 8.0f;
    private static final float MAX_GRAVITY = 11.7f;

    // Viewing position, as fractions of the gravity: the phone is tilted by at least 15 degrees
    // from lying flat, in any direction, but it's not upside down and the screen doesn't face the
    // ground.
    private static final float MIN_VIEW_TILT = 0.25f;
    private static final float MIN_VIEW_Y = -0.3f;
    private static final float MIN_VIEW_Z = -0.1f;
    // Consecutive samples in that position needed
    private static final int MIN_VIEW_SAMPLES = 5;

    // Minimum rotation, since the motion event or since the phone was last at rest
    private static final double MIN_START_ANGLE_COS = Math.cos(Math.toRadians(12));
    private static final double MIN_REST_ANGLE_COS = Math.cos(Math.toRadians(15));
    // Rotation that shows that the phone is still being turned
    private static final double MIN_TURN_ANGLE_COS = Math.cos(Math.toRadians(5));

    private final Context mContext;
    private final SensorManager mSensorManager;
    private final List<Sensor> mMotionSensors;
    private final Sensor mAccelerometer;
    private final Sensor mProximity;
    private final PowerManager.WakeLock mWakeLock;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private boolean mEnabled;
    private boolean mChecking;
    private boolean mSettling;
    private long mIgnoreUntilMs;
    private long mCheckEndMs;
    private long mMaxCheckEndMs;

    // Gravity vectors
    private float[] mGravity;
    private float[] mStartGravity;
    private float[] mTurnGravity;
    private float[] mRestGravity;
    private int mViewSamples;

    // Null until the sensor reports
    private Boolean mProximityNear;

    private final SensorEventListener mMotionListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            if (isDebug()) {
                Log.d(TAG, "Motion: " + event.sensor.getStringType() + " " + event.values[0]);
            }
            startCheck();
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
            /* Empty */
        }
    };

    private final SensorEventListener mAccelerometerListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            onAcceleration(event.values);
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
            /* Empty */
        }
    };

    private final SensorEventListener mProximityListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            mProximityNear = event.values[0] < event.sensor.getMaximumRange();
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
            /* Empty */
        }
    };

    private final Runnable mCheckTimeoutRunnable = this::onCheckTimeout;

    public PickupSensor(Context context) {
        mContext = context;
        mSensorManager = context.getSystemService(SensorManager.class);
        mMotionSensors = findMotionSensors(mSensorManager);
        mAccelerometer = mSensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        mProximity = mSensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY);
        mWakeLock = context.getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG + ":check");
        mWakeLock.setReferenceCounted(false);
        if (isDebug()) Log.d(TAG, "Using sensors " + mMotionSensors);
    }

    private static boolean isDebug() {
        return Log.isLoggable(TAG, Log.DEBUG);
    }

    /**
     * Whether the phone can tell it was picked up with this class. False if SystemUI handles the
     * gesture itself with a pick up gesture sensor.
     */
    protected static boolean isSupported(SensorManager sensorManager) {
        return sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
                && !findMotionSensors(sensorManager).isEmpty();
    }

    private static List<Sensor> findMotionSensors(SensorManager sensorManager) {
        final List<Sensor> sensors = new ArrayList<>();
        if (sensorManager.getDefaultSensor(Sensor.TYPE_PICK_UP_GESTURE) != null) {
            return sensors;
        }
        for (Sensor sensor : sensorManager.getSensorList(Sensor.TYPE_ALL)) {
            if (QTI_AMD_SENSOR_TYPE.equals(sensor.getStringType()) && sensor.isWakeUpSensor()) {
                sensors.add(sensor);
                break;
            }
        }
        // Slower, but it also reports when the phone is turned while it's already moving, e.g.
        // when it's taken out of a pocket while walking
        final Sensor tilt = sensorManager.getDefaultSensor(Sensor.TYPE_TILT_DETECTOR, true);
        if (tilt != null) {
            sensors.add(tilt);
        }
        return sensors;
    }

    private void startCheck() {
        if (!mEnabled) {
            return;
        }
        final long now = SystemClock.elapsedRealtime();
        if (mChecking) {
            extendCheck(now);
            return;
        }
        mChecking = true;
        mGravity = null;
        mStartGravity = null;
        mTurnGravity = null;
        mViewSamples = 0;
        mProximityNear = null;
        mMaxCheckEndMs = now + MAX_CHECK_DURATION_MS;
        extendCheck(now);
        mWakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
        mSensorManager.registerListener(mAccelerometerListener, mAccelerometer, ACCEL_PERIOD_US,
                mHandler);
        if (mProximity != null) {
            mSensorManager.registerListener(mProximityListener, mProximity,
                    SensorManager.SENSOR_DELAY_FASTEST, mHandler);
        }
        mHandler.postDelayed(mCheckTimeoutRunnable, mCheckEndMs - now);
    }

    private void extendCheck(long now) {
        mCheckEndMs = Math.min(now + (mSettling ? SETTLE_DURATION_MS : CHECK_DURATION_MS),
                mMaxCheckEndMs);
    }

    private void onCheckTimeout() {
        final long remainingMs = mCheckEndMs - SystemClock.elapsedRealtime();
        if (remainingMs > 0) {
            // The end was moved in the meantime
            mHandler.postDelayed(mCheckTimeoutRunnable, remainingMs);
        } else {
            stopCheck();
        }
    }

    private void stopCheck() {
        if (!mChecking) {
            return;
        }
        mChecking = false;
        mSettling = false;
        mHandler.removeCallbacks(mCheckTimeoutRunnable);
        mSensorManager.unregisterListener(mAccelerometerListener);
        mSensorManager.unregisterListener(mProximityListener);
        if (mGravity != null) {
            // The next lift is compared to this position
            mRestGravity = mGravity;
        }
        mWakeLock.release();
    }

    private void onAcceleration(float[] values) {
        if (!mChecking) {
            return;
        }

        if (mGravity == null) {
            mGravity = new float[] { values[0], values[1], values[2] };
            mStartGravity = mGravity.clone();
            mTurnGravity = mGravity.clone();
            return;
        }
        for (int i = 0; i < 3; i++) {
            mGravity[i] += GRAVITY_ALPHA * (values[i] - mGravity[i]);
        }

        final long now = SystemClock.elapsedRealtime();
        if (angleCos(mGravity, mTurnGravity) < MIN_TURN_ANGLE_COS) {
            mTurnGravity = mGravity.clone();
            extendCheck(now);
        }

        if (mSettling || !isViewingPosition() || !hasRotated()) {
            mViewSamples = 0;
            return;
        }

        if (++mViewSamples < MIN_VIEW_SAMPLES || now < mIgnoreUntilMs) {
            return;
        }
        if (Boolean.TRUE.equals(mProximityNear)) {
            // In a pocket, it may still be taken out
            return;
        }

        if (isDebug()) Log.d(TAG, "Picked up, proximity near: " + mProximityNear);
        mIgnoreUntilMs = now + MIN_PULSE_INTERVAL_MS;
        // SystemUI checks the proximity itself if the sensor didn't report yet
        Utils.launchDozePulse(mContext, mProximityNear != null /* proximityChecked */);
        stopCheck();
    }

    private boolean isViewingPosition() {
        final float norm = norm(mGravity);
        return norm >= MIN_GRAVITY && norm <= MAX_GRAVITY
                && Math.hypot(mGravity[0], mGravity[1]) >= MIN_VIEW_TILT * norm
                && mGravity[1] >= MIN_VIEW_Y * norm
                && mGravity[2] >= MIN_VIEW_Z * norm;
    }

    /** Whether the phone was turned, and not just moved while already in the viewing position. */
    private boolean hasRotated() {
        return angleCos(mGravity, mStartGravity) < MIN_START_ANGLE_COS
                || (mRestGravity != null
                        && angleCos(mGravity, mRestGravity) < MIN_REST_ANGLE_COS);
    }

    private static float norm(float[] v) {
        return (float) Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
    }

    private static double angleCos(float[] a, float[] b) {
        final float norms = norm(a) * norm(b);
        return norms == 0 ? 1 : (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / norms;
    }

    protected void enable() {
        if (mEnabled || mMotionSensors.isEmpty() || mAccelerometer == null) {
            return;
        }
        if (isDebug()) Log.d(TAG, "Enabling");
        mEnabled = true;
        mRestGravity = null;
        mSettling = true;
        for (Sensor sensor : mMotionSensors) {
            mSensorManager.registerListener(mMotionListener, sensor,
                    SensorManager.SENSOR_DELAY_NORMAL, mHandler);
        }
        // Find out the current position
        startCheck();
    }

    protected void disable() {
        if (!mEnabled) {
            return;
        }
        if (isDebug()) Log.d(TAG, "Disabling");
        mEnabled = false;
        mSensorManager.unregisterListener(mMotionListener);
        stopCheck();
    }
}
