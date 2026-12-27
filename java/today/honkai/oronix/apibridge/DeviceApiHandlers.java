package today.honkai.oronix.apibridge;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import java.io.Closeable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiPolicyStateLogic;

/**
 * Domain 0 ({@code device}) API handlers: info, battery, brightness, volume, vibrate,
 * torch, tts, sensor.list, and sensor.stream.
 */
final class DeviceApiHandlers {
    private static final int MAX_TTS_TEXT_LEN = 4000;
    private static final long TTS_INIT_TIMEOUT_MS = 10_000L;
    private static final long TTS_MAX_SPEAK_TIMEOUT_MS = 120_000L;
    private static final int MAX_STREAM_SENSORS = 16;
    private static final long MIN_SENSOR_DELAY_MS = 10L;
    private static final long MAX_SENSOR_DELAY_MS = 60_000L;

    private static final String[] VOLUME_STREAM_NAMES = {
        "music", "ring", "notification", "alarm", "call", "system"
    };

    private DeviceApiHandlers() {}

    static void register(ApiHandlerRegistry reg) {
        List<String> none = Collections.emptyList();
        reg.register(ApiBridgeLogic.METHOD_DEVICE_INFO, ApiBridgeLogic.DOMAIN_DEVICE, false, none,
            DeviceApiHandlers::handleDeviceInfo);
        reg.register(ApiBridgeLogic.METHOD_DEVICE_BATTERY, ApiBridgeLogic.DOMAIN_DEVICE, false, none,
            DeviceApiHandlers::handleBattery);
        reg.register(ApiBridgeLogic.METHOD_DEVICE_BRIGHTNESS, ApiBridgeLogic.DOMAIN_DEVICE, false, none,
            DeviceApiHandlers::handleBrightness);
        reg.register(ApiBridgeLogic.METHOD_DEVICE_VOLUME, ApiBridgeLogic.DOMAIN_DEVICE, false, none,
            DeviceApiHandlers::handleVolume);
        reg.register(ApiBridgeLogic.METHOD_DEVICE_VIBRATE, ApiBridgeLogic.DOMAIN_DEVICE, false, none,
            DeviceApiHandlers::handleVibrate);
        reg.register(ApiBridgeLogic.METHOD_DEVICE_TORCH, ApiBridgeLogic.DOMAIN_DEVICE, false, none,
            DeviceApiHandlers::handleTorch);
        reg.register(ApiBridgeLogic.METHOD_DEVICE_TTS, ApiBridgeLogic.DOMAIN_DEVICE, false, none,
            DeviceApiHandlers::handleTts);
        reg.register(ApiBridgeLogic.METHOD_DEVICE_SENSOR_LIST, ApiBridgeLogic.DOMAIN_DEVICE, false, none,
            DeviceApiHandlers::handleSensorList);
        reg.register(ApiBridgeLogic.METHOD_DEVICE_SENSOR_STREAM, ApiBridgeLogic.DOMAIN_DEVICE, true, none,
            DeviceApiHandlers::handleSensorStream);
    }

    /* ======================== 1. device.info ======================== */

    private static void handleDeviceInfo(ApiCallContext ctx) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("manufacturer", Build.MANUFACTURER);
        out.put("brand", Build.BRAND);
        out.put("model", Build.MODEL);
        out.put("device", Build.DEVICE);
        out.put("product", Build.PRODUCT);
        out.put("hardware", Build.HARDWARE);
        out.put("sdk_int", Integer.valueOf(Build.VERSION.SDK_INT));
        out.put("release", Build.VERSION.RELEASE);
        out.put("abis", Arrays.asList(Build.SUPPORTED_ABIS));
        out.put("security_patch", Build.VERSION.SECURITY_PATCH != null ? Build.VERSION.SECURITY_PATCH : "");
        ctx.succeedData(out);
    }

    /* ======================== 2. device.battery ======================== */

    private static void handleBattery(ApiCallContext ctx) {
        Context app = ctx.appContext();
        Intent sticky = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        BatteryManager bm = app.getSystemService(BatteryManager.class);

        int level = sticky != null ? sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) : -1;
        int scale = sticky != null ? sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100) : 100;
        int percentage;
        if (level >= 0 && scale > 0) {
            percentage = Math.max(0, Math.min(100, (level * 100) / scale));
        } else if (bm != null) {
            int cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            percentage = (cap >= 0 && cap <= 100) ? cap : -1;
        } else {
            percentage = -1;
        }

        int healthRaw = sticky != null
            ? sticky.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            : BatteryManager.BATTERY_HEALTH_UNKNOWN;
        int pluggedRaw = sticky != null ? sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) : 0;
        int statusRaw = sticky != null
            ? sticky.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            : BatteryManager.BATTERY_STATUS_UNKNOWN;
        int tempTenths = sticky != null ? sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) : 0;

        int currentNow = 0;
        if (bm != null) {
            int rawCur = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            if (rawCur != Integer.MIN_VALUE) {
                currentNow = rawCur;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("health", batteryHealthName(healthRaw));
        out.put("percentage", Integer.valueOf(percentage));
        out.put("plugged", batteryPluggedName(pluggedRaw));
        out.put("status", batteryStatusName(statusRaw));
        out.put("temperature", Double.valueOf(tempTenths / 10.0));
        out.put("current", Integer.valueOf(currentNow));
        ctx.succeedData(out);
    }

    private static String batteryHealthName(int h) {
        switch (h) {
            case BatteryManager.BATTERY_HEALTH_GOOD: return "GOOD";
            case BatteryManager.BATTERY_HEALTH_OVERHEAT: return "OVERHEAT";
            case BatteryManager.BATTERY_HEALTH_DEAD: return "DEAD";
            case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE: return "OVER_VOLTAGE";
            case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE: return "UNSPECIFIED_FAILURE";
            case BatteryManager.BATTERY_HEALTH_COLD: return "COLD";
            default: return "UNKNOWN";
        }
    }

    private static String batteryPluggedName(int p) {
        if (p == 0) return "UNPLUGGED";
        if ((p & BatteryManager.BATTERY_PLUGGED_AC) != 0) return "PLUGGED_AC";
        if ((p & BatteryManager.BATTERY_PLUGGED_USB) != 0) return "PLUGGED_USB";
        if ((p & BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0) return "PLUGGED_WIRELESS";
        if (Build.VERSION.SDK_INT >= 33 && (p & BatteryManager.BATTERY_PLUGGED_DOCK) != 0) {
            return "PLUGGED_DOCK";
        }
        return "PLUGGED_" + p;
    }

    private static String batteryStatusName(int s) {
        switch (s) {
            case BatteryManager.BATTERY_STATUS_CHARGING: return "CHARGING";
            case BatteryManager.BATTERY_STATUS_DISCHARGING: return "DISCHARGING";
            case BatteryManager.BATTERY_STATUS_FULL: return "FULL";
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING: return "NOT_CHARGING";
            default: return "UNKNOWN";
        }
    }

    /* ======================== 3. device.brightness ======================== */

    private static void handleBrightness(ApiCallContext ctx) {
        Context app = ctx.appContext();
        ContentResolver cr = app.getContentResolver();
        Map<String, Object> args = ctx.args();

        boolean hasBrightnessKey = args.containsKey("brightness") || args.containsKey("value");
        boolean hasAutoKey = args.containsKey("auto");
        boolean canWrite = Settings.System.canWrite(app);

        if (hasBrightnessKey || hasAutoKey) {
            if (!canWrite) {
                ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION,
                    "WRITE_SETTINGS permission is not granted for Oronix API");
                return;
            }
            Object rawVal = args.containsKey("brightness") ? args.get("brightness") : args.get("value");
            boolean wantAuto = ApiBridgeLogic.getJsonBoolean(args, "auto", false)
                || (rawVal instanceof String && "auto".equalsIgnoreCase(((String) rawVal).trim()));

            if (wantAuto) {
                Settings.System.putInt(
                    cr,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC);
            } else if (rawVal instanceof Number) {
                int clamped = ApiPolicyStateLogic.clampBrightness(((Number) rawVal).intValue());
                Settings.System.putInt(
                    cr,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, clamped);
            } else if (rawVal instanceof String) {
                try {
                    int parsed = Integer.parseInt(((String) rawVal).trim());
                    int clamped = ApiPolicyStateLogic.clampBrightness(parsed);
                    Settings.System.putInt(
                        cr,
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, clamped);
                } catch (NumberFormatException nfe) {
                    ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Invalid brightness value");
                    return;
                }
            } else if (hasAutoKey) {
                Settings.System.putInt(
                    cr,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            } else {
                ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Invalid brightness parameter");
                return;
            }
        }

        int current = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, -1);
        int mode = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("brightness", Integer.valueOf(current));
        out.put("auto", Boolean.valueOf(mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC));
        out.put("mode", mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC ? "auto" : "manual");
        out.put("can_write", Boolean.valueOf(canWrite));
        ctx.succeedData(out);
    }

    /* ======================== 4. device.volume ======================== */

    private static void handleVolume(ApiCallContext ctx) {
        AudioManager am = ctx.appContext().getSystemService(AudioManager.class);
        if (am == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "AudioManager unavailable");
            return;
        }
        Map<String, Object> args = ctx.args();
        String rawStream = ApiBridgeLogic.getJsonString(args, "stream", null);
        boolean hasVolume = args.containsKey("volume") && args.get("volume") instanceof Number;

        if (rawStream != null && !rawStream.trim().isEmpty()) {
            String norm = ApiPolicyStateLogic.normalizeVolumeStreamName(rawStream);
            if (norm == null) {
                ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Unknown audio stream: " + rawStream);
                return;
            }
            int streamType = audioStreamConst(norm);
            int minVol = am.getStreamMinVolume(streamType);
            int maxVol = am.getStreamMaxVolume(streamType);
            if (hasVolume) {
                int target = ApiBridgeLogic.getJsonInt(args, "volume", 0);
                int clamped = Math.max(minVol, Math.min(maxVol, target));
                try {
                    am.setStreamVolume(streamType, clamped, 0);
                } catch (SecurityException dnd) {
                    ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION,
                        "Cannot modify stream volume (Do Not Disturb or policy restriction)");
                    return;
                }
            }
            int curVol = am.getStreamVolume(streamType);
            Map<String, Object> item = makeStreamMap(norm, curVol, minVol, maxVol);
            item.put("streams", Collections.singletonList(makeStreamMap(norm, curVol, minVol, maxVol)));
            ctx.succeedData(item);
            return;
        }

        if (hasVolume) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "stream is required when setting volume");
            return;
        }

        List<Map<String, Object>> streams = new ArrayList<>(VOLUME_STREAM_NAMES.length);
        for (String name : VOLUME_STREAM_NAMES) {
            int st = audioStreamConst(name);
            streams.add(makeStreamMap(
                name,
                am.getStreamVolume(st),
                am.getStreamMinVolume(st),
                am.getStreamMaxVolume(st)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("streams", streams);
        ctx.succeedData(out);
    }

    private static int audioStreamConst(String normName) {
        switch (normName) {
            case "music": return AudioManager.STREAM_MUSIC;
            case "ring": return AudioManager.STREAM_RING;
            case "notification": return AudioManager.STREAM_NOTIFICATION;
            case "alarm": return AudioManager.STREAM_ALARM;
            case "call": return AudioManager.STREAM_VOICE_CALL;
            case "system": return AudioManager.STREAM_SYSTEM;
            default: return AudioManager.STREAM_MUSIC;
        }
    }

    private static Map<String, Object> makeStreamMap(String name, int vol, int min, int max) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("stream", name);
        m.put("volume", Integer.valueOf(vol));
        m.put("max_volume", Integer.valueOf(max));
        m.put("min_volume", Integer.valueOf(min));
        return m;
    }

    /* ======================== 5. device.vibrate ======================== */

    private static void handleVibrate(ApiCallContext ctx) {
        Closeable lease = ctx.acquireResourceLease(ApiCallContext.LEASE_VIBRATE, 2_000L);
        if (lease == null) {
            ctx.fail(ApiBridgeLogic.ERR_BUSY, "Vibrator busy");
            return;
        }

        Map<String, Object> args = ctx.args();
        long rawDuration = args.containsKey("duration_ms")
            ? ApiBridgeLogic.getJsonLong(args, "duration_ms", 1000L)
            : ApiBridgeLogic.getJsonLong(args, "duration", 1000L);
        long durationMs = ApiPolicyStateLogic.clampVibrateDurationMs(rawDuration);
        boolean force = ApiBridgeLogic.getJsonBoolean(args, "force", false);

        if (!force) {
            AudioManager am = ctx.appContext().getSystemService(AudioManager.class);
            if (am != null && am.getRingerMode() == AudioManager.RINGER_MODE_SILENT) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("vibrated", Boolean.FALSE);
                out.put("reason", "ringer_silent");
                out.put("duration_ms", Long.valueOf(durationMs));
                ctx.succeedData(out);
                return;
            }
        }

        Vibrator vibrator = ApiBridgeHub.getVibratorCompat(ctx.appContext());
        if (vibrator == null || !vibrator.hasVibrator()) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Device does not have a vibrator");
            return;
        }

        ctx.addCancelHook(() -> {
            if (ctx.isCancelled()) {
                try {
                    vibrator.cancel();
                } catch (Throwable ignored) {
                }
            }
        });

        vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("vibrated", Boolean.TRUE);
        out.put("duration_ms", Long.valueOf(durationMs));
        ctx.succeedData(out);
    }

    /* ======================== 6. device.torch ======================== */

    private static void handleTorch(ApiCallContext ctx) {
        Map<String, Object> args = ctx.args();
        Boolean wantOn = parseTorchEnabled(args);
        if (wantOn == null) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Expected 'enabled' boolean or 'state' ('on'/'off')");
            return;
        }

        Closeable lease = ctx.acquireResourceLease(ApiCallContext.LEASE_CAMERA_TORCH, 3_000L);
        if (lease == null) {
            ctx.fail(ApiBridgeLogic.ERR_BUSY, "Camera/torch resource busy");
            return;
        }

        CameraManager cm = ctx.appContext().getSystemService(CameraManager.class);
        if (cm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "CameraManager unavailable");
            return;
        }

        String requestedId = ApiBridgeLogic.getJsonString(args, "camera_id", null);
        String targetId = null;
        try {
            if (requestedId != null && !requestedId.isEmpty()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(requestedId);
                if (Boolean.TRUE.equals(cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                    targetId = requestedId;
                }
            } else {
                String fallbackFlashId = null;
                for (String id : cm.getCameraIdList()) {
                    CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                    if (!Boolean.TRUE.equals(cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                        continue;
                    }
                    Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                    if (facing != null && facing.intValue() == CameraCharacteristics.LENS_FACING_BACK) {
                        targetId = id;
                        break;
                    }
                    if (fallbackFlashId == null) {
                        fallbackFlashId = id;
                    }
                }
                if (targetId == null) {
                    targetId = fallbackFlashId;
                }
            }
            if (targetId == null) {
                ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "No flash-capable camera found");
                return;
            }
            cm.setTorchMode(targetId, wantOn.booleanValue());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("enabled", wantOn);
            out.put("camera_id", targetId);
            ctx.succeedData(out);
        } catch (CameraAccessException cae) {
            int reason = cae.getReason();
            if (reason == CameraAccessException.CAMERA_IN_USE
                    || reason == CameraAccessException.MAX_CAMERAS_IN_USE) {
                ctx.fail(ApiBridgeLogic.ERR_BUSY, "Camera in use: " + cae.getMessage());
            } else {
                ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "Camera torch error: " + cae.getMessage());
            }
        } catch (IllegalArgumentException iae) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Invalid camera_id");
        }
    }

    private static Boolean parseTorchEnabled(Map<String, Object> args) {
        Object en = args.get("enabled");
        if (en instanceof Boolean) {
            return (Boolean) en;
        }
        String st = ApiBridgeLogic.getJsonString(args, "state", null);
        if (st == null && en instanceof String) {
            st = (String) en;
        }
        if (st == null) return null;
        switch (st.trim().toLowerCase(Locale.ROOT)) {
            case "on":
            case "true":
            case "1":
                return Boolean.TRUE;
            case "off":
            case "false":
            case "0":
                return Boolean.FALSE;
            default:
                return null;
        }
    }

    /* ======================== 7. device.tts ======================== */

    private static void handleTts(ApiCallContext ctx) {
        Map<String, Object> args = ctx.args();
        String text = ApiBridgeLogic.getJsonString(args, "text", "");
        if (text.isEmpty()) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Non-empty 'text' is required");
            return;
        }
        if (text.length() > MAX_TTS_TEXT_LEN) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "TTS text exceeds max length (" + MAX_TTS_TEXT_LEN + ")");
            return;
        }

        Closeable lease = ctx.acquireResourceLease(ApiCallContext.LEASE_TTS, 5_000L);
        if (lease == null) {
            ctx.fail(ApiBridgeLogic.ERR_BUSY, "Text-to-speech engine busy");
            return;
        }

        String language = ApiBridgeLogic.getJsonString(args, "language", "");
        String region = ApiBridgeLogic.getJsonString(args, "region", "");
        String variant = ApiBridgeLogic.getJsonString(args, "variant", "");
        String engine = ApiBridgeLogic.getJsonString(args, "engine", "");
        String streamName = ApiBridgeLogic.getJsonString(args, "stream", "");
        float rate = ApiPolicyStateLogic.clampTtsRate((float) ApiBridgeLogic.getJsonDouble(args, "rate", 1.0));
        float pitch = ApiPolicyStateLogic.clampTtsPitch((float) ApiBridgeLogic.getJsonDouble(args, "pitch", 1.0));

        final AtomicReference<TextToSpeech> ttsRef = new AtomicReference<>();
        final AtomicBoolean initDone = new AtomicBoolean(false);
        final String utteranceId = "oronix_tts_" + ctx.sessionToken() + "_" + ctx.callId();

        Runnable initTimeoutTask = () -> {
            if (initDone.compareAndSet(false, true)) {
                ctx.fail(ApiBridgeLogic.ERR_TIMEOUT, "TTS engine initialization timed out");
            }
        };
        Runnable speakTimeoutTask = () ->
            ctx.fail(ApiBridgeLogic.ERR_TIMEOUT, "TTS playback timed out");

        ctx.addCancelHook(() -> {
            ctx.mainHandler().removeCallbacks(initTimeoutTask);
            ctx.mainHandler().removeCallbacks(speakTimeoutTask);
            TextToSpeech t = ttsRef.getAndSet(null);
            if (t != null) {
                try {
                    t.stop();
                } catch (Throwable ignored) {
                }
                try {
                    t.shutdown();
                } catch (Throwable ignored) {
                }
            }
        });

        ctx.mainHandler().postDelayed(initTimeoutTask, TTS_INIT_TIMEOUT_MS);

        TextToSpeech.OnInitListener initListener = status -> {
            if (!initDone.compareAndSet(false, true)) {
                return;
            }
            ctx.mainHandler().removeCallbacks(initTimeoutTask);
            if (ctx.isCancelled()) {
                return;
            }
            TextToSpeech tts = ttsRef.get();
            if (tts == null || status != TextToSpeech.SUCCESS) {
                ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "TTS engine initialization failed (status=" + status + ")");
                return;
            }
            try {
                if (!language.isEmpty()) {
                    Locale loc;
                    if (!region.isEmpty() || !variant.isEmpty()) {
                        loc = new Locale.Builder()
                            .setLanguage(language)
                            .setRegion(region)
                            .setVariant(variant)
                            .build();
                    } else {
                        loc = Locale.forLanguageTag(language.replace('_', '-'));
                    }
                    tts.setLanguage(loc);
                }
                tts.setSpeechRate(rate);
                tts.setPitch(pitch);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String id) {}

                    @Override
                    public void onDone(String id) {
                        if (utteranceId.equals(id)) {
                            Map<String, Object> out = new LinkedHashMap<>();
                            out.put("spoken", Boolean.TRUE);
                            out.put("chars", Integer.valueOf(text.length()));
                            ctx.succeedData(out);
                        }
                    }

                    @Override
                    public void onError(String id, int errorCode) {
                        if (utteranceId.equals(id)) {
                            ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "TTS synthesis error: " + errorCode);
                        }
                    }

                    @Override
                    @SuppressWarnings("deprecation")
                    public void onError(String id) {
                        if (utteranceId.equals(id)) {
                            ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "TTS synthesis error");
                        }
                    }

                    @Override
                    public void onStop(String id, boolean interrupted) {
                        if (utteranceId.equals(id) && !ctx.isCancelled()) {
                            ctx.fail(ApiBridgeLogic.ERR_CANCELLED, "TTS interrupted");
                        }
                    }
                });

                Bundle params = new Bundle();
                if (!streamName.isEmpty()) {
                    String normStream = ApiPolicyStateLogic.normalizeVolumeStreamName(streamName);
                    if (normStream != null) {
                        params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, audioStreamConst(normStream));
                    }
                }
                long speakTimeout = Math.min(
                    TTS_MAX_SPEAK_TIMEOUT_MS,
                    Math.max(15_000L, text.length() * 250L));
                ctx.mainHandler().postDelayed(speakTimeoutTask, speakTimeout);

                int rc = tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId);
                if (rc != TextToSpeech.SUCCESS) {
                    ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "TTS speak rejected (rc=" + rc + ")");
                }
            } catch (Throwable err) {
                ctx.fail(ApiBridgeLogic.ERR_INTERNAL,
                    "TTS error: " + (err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName()));
            }
        };

        try {
            TextToSpeech created = !engine.isEmpty()
                ? new TextToSpeech(ctx.appContext(), initListener, engine)
                : new TextToSpeech(ctx.appContext(), initListener);
            ttsRef.set(created);
            if (ctx.isCancelled()) {
                TextToSpeech t = ttsRef.getAndSet(null);
                if (t != null) {
                    try {
                        t.shutdown();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable err) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Failed to create TextToSpeech engine");
        }
    }

    /* ======================== 8. device.sensor.list ======================== */

    private static void handleSensorList(ApiCallContext ctx) {
        SensorManager sm = ctx.appContext().getSystemService(SensorManager.class);
        if (sm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "SensorManager unavailable");
            return;
        }
        List<Sensor> all = sm.getSensorList(Sensor.TYPE_ALL);
        List<Map<String, Object>> sensors = new ArrayList<>();
        int approxBytes = 64;
        boolean truncated = false;
        if (all != null) {
            for (Sensor s : all) {
                String sName = s.getName() != null ? s.getName() : "";
                String sType = s.getStringType() != null ? s.getStringType() : "";
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", sName);
                item.put("type", Integer.valueOf(s.getType()));
                item.put("string_type", sType);
                item.put("vendor", s.getVendor() != null ? s.getVendor() : "");
                item.put("power", Float.valueOf(s.getPower()));
                item.put("min_delay", Integer.valueOf(s.getMinDelay()));
                item.put("max_range", Float.valueOf(s.getMaximumRange()));
                item.put("resolution", Float.valueOf(s.getResolution()));
                item.put("wakeup", Boolean.valueOf(s.isWakeUpSensor()));
                int est = 192 + sName.length() + sType.length();
                if (approxBytes + est > ApiBridgeLogic.MAX_JSON_BYTES - 1024) {
                    truncated = true;
                    break;
                }
                approxBytes += est;
                sensors.add(item);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sensors", sensors);
        out.put("count", Integer.valueOf(sensors.size()));
        if (truncated) {
            out.put("truncated", Boolean.TRUE);
        }
        ctx.succeedData(out);
    }

    /* ======================== 9. device.sensor.stream ======================== */

    private static void handleSensorStream(ApiCallContext ctx) {
        SensorManager sm = ctx.appContext().getSystemService(SensorManager.class);
        if (sm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "SensorManager unavailable");
            return;
        }
        Map<String, Object> args = ctx.args();
        boolean wantAll = ApiBridgeLogic.getJsonBoolean(args, "all", false);
        List<String> nameFilters = new ArrayList<>(ApiBridgeLogic.getJsonStringList(args, "sensors"));
        String singleSensor = ApiBridgeLogic.getJsonString(args, "sensor", null);
        if (singleSensor != null && !singleSensor.trim().isEmpty()) {
            nameFilters.add(singleSensor.trim());
        }
        boolean hasTypeFilter = args.containsKey("type") && args.get("type") instanceof Number;
        int typeFilter = hasTypeFilter ? ApiBridgeLogic.getJsonInt(args, "type", -1) : -1;

        if (!wantAll && nameFilters.isEmpty() && !hasTypeFilter) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Specify 'sensors', 'sensor', 'type', or 'all': true");
            return;
        }

        int defaultLimit = ctx.isStreaming() ? 0 : 1;
        int limit = ApiBridgeLogic.getJsonInt(args, "limit", defaultLimit);
        if (limit < 0) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "'limit' must be >= 0");
            return;
        }

        long rawDelay = args.containsKey("delay_ms")
            ? ApiBridgeLogic.getJsonLong(args, "delay_ms", 200L)
            : ApiBridgeLogic.getJsonLong(args, "delay", 200L);
        long delayMs = Math.max(MIN_SENSOR_DELAY_MS, Math.min(MAX_SENSOR_DELAY_MS, rawDelay));

        List<Sensor> matched = matchSensors(sm, wantAll, nameFilters, hasTypeFilter, typeFilter);
        if (matched.isEmpty()) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "No matching sensors found");
            return;
        }

        boolean longRunning = (limit == 0) || (limit > 1) || ((long) limit * delayMs >= 2_000L);
        if (longRunning) {
            String fgsLabel = "Sensor: " + matched.get(0).getName();
            ctx.acquireForegroundLease(ApiCallContext.FGS_TYPE_SPECIAL_USE, fgsLabel);
        }

        HandlerThread sensorThread = new HandlerThread("ApiSensorStream-" + ctx.callId());
        sensorThread.start();
        Handler sensorHandler = new Handler(sensorThread.getLooper());

        final AtomicBoolean cleanedUp = new AtomicBoolean(false);
        final AtomicInteger emittedCount = new AtomicInteger(0);
        final Map<Integer, Long> lastEmitBySensor = new HashMap<>();
        final List<String> matchedNames = new ArrayList<>(matched.size());
        for (Sensor s : matched) {
            matchedNames.add(s.getName());
        }

        final SensorEventListener listener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
                if (ctx.isCancelled() || cleanedUp.get() || event == null || event.sensor == null) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                int sensorKey = System.identityHashCode(event.sensor);
                Long prev = lastEmitBySensor.get(sensorKey);
                if (prev != null && (now - prev.longValue()) < delayMs) {
                    return;
                }
                lastEmitBySensor.put(sensorKey, Long.valueOf(now));

                int sampleNum = emittedCount.incrementAndGet();
                if (limit > 0 && sampleNum > limit) {
                    return;
                }

                List<Double> vals = new ArrayList<>(event.values.length);
                for (float v : event.values) {
                    vals.add(Double.valueOf(v));
                }
                Map<String, Object> pkt = new LinkedHashMap<>();
                pkt.put("sensor", event.sensor.getName() != null ? event.sensor.getName() : "");
                pkt.put("type", Integer.valueOf(event.sensor.getType()));
                pkt.put("string_type", event.sensor.getStringType() != null ? event.sensor.getStringType() : "");
                pkt.put("accuracy", Integer.valueOf(event.accuracy));
                pkt.put("timestamp_ns", Long.valueOf(event.timestamp));
                pkt.put("values", vals);
                pkt.put("sample", Integer.valueOf(sampleNum));
                ctx.emitDataEvent(pkt);

                if (limit > 0 && sampleNum >= limit) {
                    Map<String, Object> done = new LinkedHashMap<>();
                    done.put("completed", Boolean.TRUE);
                    done.put("samples", Integer.valueOf(sampleNum));
                    done.put("sensors", matchedNames);
                    ctx.succeedData(done);
                }
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };

        ctx.addCancelHook(() -> {
            if (cleanedUp.compareAndSet(false, true)) {
                try {
                    sm.unregisterListener(listener);
                } catch (Throwable ignored) {
                }
                try {
                    sensorThread.quitSafely();
                } catch (Throwable ignored) {
                }
            }
        });

        int samplingPeriodUs = (int) Math.min(Integer.MAX_VALUE, delayMs * 1000L);
        int registeredCount = 0;
        for (Sensor s : matched) {
            if (ctx.isCancelled()) {
                return;
            }
            if (sm.registerListener(listener, s, samplingPeriodUs, sensorHandler)) {
                registeredCount++;
            }
        }
        if (registeredCount == 0) {
            ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "Failed to register any sensor listener");
        }
    }

    private static List<Sensor> matchSensors(
            SensorManager sm,
            boolean wantAll,
            List<String> nameFilters,
            boolean hasTypeFilter,
            int typeFilter) {
        List<Sensor> all = sm.getSensorList(Sensor.TYPE_ALL);
        if (all == null || all.isEmpty()) {
            return Collections.emptyList();
        }
        List<Sensor> matched = new ArrayList<>();
        if (wantAll) {
            for (Sensor s : all) {
                matched.add(s);
                if (matched.size() >= MAX_STREAM_SENSORS) break;
            }
            return matched;
        }
        if (hasTypeFilter) {
            Sensor def = sm.getDefaultSensor(typeFilter);
            if (def != null) {
                matched.add(def);
            } else {
                for (Sensor s : all) {
                    if (s.getType() == typeFilter) {
                        matched.add(s);
                        break;
                    }
                }
            }
        }
        for (String rawFilter : nameFilters) {
            if (rawFilter == null || rawFilter.trim().isEmpty()) continue;
            String needle = rawFilter.trim().toLowerCase(Locale.ROOT);
            for (Sensor s : all) {
                if (matched.contains(s)) continue;
                String sName = s.getName() != null ? s.getName().toLowerCase(Locale.ROOT) : "";
                String sType = s.getStringType() != null ? s.getStringType().toLowerCase(Locale.ROOT) : "";
                if (sName.contains(needle) || sType.contains(needle)) {
                    matched.add(s);
                    break;
                }
            }
            if (matched.size() >= MAX_STREAM_SENSORS) break;
        }
        return matched;
    }
}
