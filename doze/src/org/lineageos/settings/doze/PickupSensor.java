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
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * "Lift to check phone" for sensor hubs without a pick up gesture sensor: pulses the ambient
 * display when the wake-up tilt detector fires, i.e. when the phone is tilted by more than
 * 35 degrees, as it is when it's picked up from a table.
 */
public class PickupSensor implements SensorEventListener {

    private static final boolean DEBUG = false;
    private static final String TAG = "PickupSensor";

    private static final String QTI_TILT_SENSOR_TYPE = "qti.sensor.tilt";

    // Some sensor hubs report an event as soon as the sensor is enabled: ignore events in the
    // first second, while the phone is usually still being put down anyway.
    private static final long ACTIVATION_GRACE_NS = 1000L * 1000 * 1000;
    // Minimum time between two pulses
    private static final long MIN_PULSE_INTERVAL_NS = 2000L * 1000 * 1000;

    private final Context mContext;
    private final SensorManager mSensorManager;
    private final Sensor mSensor;
    private final ExecutorService mExecutorService;

    private volatile long mIgnoreUntilNs;

    public PickupSensor(Context context) {
        mContext = context;
        mSensorManager = context.getSystemService(SensorManager.class);
        mSensor = findSensor(mSensorManager);
        mExecutorService = Executors.newSingleThreadExecutor();
        if (DEBUG) Log.d(TAG, "Using sensor " + mSensor);
    }

    /**
     * The sensor that can tell the phone was picked up, or null if there is none or if SystemUI
     * handles the gesture itself with a pick up gesture sensor.
     */
    protected static Sensor findSensor(SensorManager sensorManager) {
        if (sensorManager.getDefaultSensor(Sensor.TYPE_PICK_UP_GESTURE) != null) {
            return null;
        }
        Sensor sensor = sensorManager.getDefaultSensor(Sensor.TYPE_TILT_DETECTOR, true);
        if (sensor != null) {
            return sensor;
        }
        for (Sensor candidate : sensorManager.getSensorList(Sensor.TYPE_ALL)) {
            if (QTI_TILT_SENSOR_TYPE.equals(candidate.getStringType())
                    && candidate.isWakeUpSensor()) {
                return candidate;
            }
        }
        return null;
    }

    protected boolean isAvailable() {
        return mSensor != null;
    }

    private Future<?> submit(Runnable runnable) {
        return mExecutorService.submit(runnable);
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.timestamp < mIgnoreUntilNs) {
            return;
        }
        if (DEBUG) Log.d(TAG, "Picked up");
        mIgnoreUntilNs = event.timestamp + MIN_PULSE_INTERVAL_NS;
        Utils.wakeOrLaunchDozePulse(mContext);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        /* Empty */
    }

    protected void enable() {
        if (mSensor == null) {
            return;
        }
        if (DEBUG) Log.d(TAG, "Enabling");
        mIgnoreUntilNs = SystemClock.elapsedRealtimeNanos() + ACTIVATION_GRACE_NS;
        submit(() -> {
            mSensorManager.registerListener(this, mSensor,
                    SensorManager.SENSOR_DELAY_NORMAL);
        });
    }

    protected void disable() {
        if (mSensor == null) {
            return;
        }
        if (DEBUG) Log.d(TAG, "Disabling");
        submit(() -> {
            mSensorManager.unregisterListener(this, mSensor);
        });
    }
}
