package today.honkai.oronix.apibridge;

import android.Manifest;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.util.Size;
import android.util.SizeF;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiBridgeProtocol;
import today.honkai.oronix.api.ApiHardwareLogic;

/**
 * Domain 3 ({@code camera}) API handlers: {@code camera.info} and {@code camera.photo}.
 *
 * Uses Camera2 {@link SessionConfiguration} (API 28+, zero deprecated {@code createCaptureSession}),
 * mutually exclusive {@link ApiCallContext#LEASE_CAMERA_TORCH} resource lease, foreground camera
 * service lease, and deterministic zero-leak cleanup on success, error, timeout, or cancel.
 */
final class CameraApiHandlers {
    private static final long CAMERA_LEASE_WAIT_MS = 5_000L;

    private CameraApiHandlers() {}

    static void register(ApiHandlerRegistry reg) {
        reg.register(
            ApiBridgeLogic.METHOD_CAMERA_INFO,
            ApiBridgeLogic.DOMAIN_CAMERA,
            false,
            Collections.emptyList(),
            CameraApiHandlers::handleCameraInfo);
        reg.register(
            ApiBridgeLogic.METHOD_CAMERA_PHOTO,
            ApiBridgeLogic.DOMAIN_CAMERA,
            false,
            Collections.singletonList(Manifest.permission.CAMERA),
            CameraApiHandlers::handleCameraPhoto);
    }

    /* ======================== CAMERA.INFO ======================== */

    private static void handleCameraInfo(ApiCallContext ctx) {
        CameraManager cm = (CameraManager) ctx.appContext().getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "CameraManager unavailable");
            return;
        }

        String[] ids;
        try {
            ids = cm.getCameraIdList();
        } catch (CameraAccessException e) {
            ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "Failed to enumerate cameras: " + e.getMessage());
            return;
        } catch (RuntimeException e) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Camera enumeration unsupported: " + e.getMessage());
            return;
        }

        List<Map<String, Object>> cameras = new ArrayList<>();
        if (ids != null) {
            for (String id : ids) {
                if (id == null) continue;
                try {
                    CameraCharacteristics chars = cm.getCameraCharacteristics(id);
                    cameras.add(describeCamera(id, chars));
                } catch (CameraAccessException | RuntimeException ignored) {
                }
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cameras", cameras);
        result.put("count", Integer.valueOf(cameras.size()));
        ctx.succeedData(result);
    }

    private static Map<String, Object> describeCamera(String id, CameraCharacteristics chars) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("facing", ApiHardwareLogic.cameraFacingName(chars.get(CameraCharacteristics.LENS_FACING)));

        List<ApiHardwareLogic.Size2D> jpegSizes = readJpegSizes(chars);
        List<ApiHardwareLogic.Size2D> sortedSizes = ApiHardwareLogic.sortSizesDescending(jpegSizes);
        List<Map<String, Object>> sizeMaps = new ArrayList<>(sortedSizes.size());
        for (ApiHardwareLogic.Size2D s : sortedSizes) {
            sizeMaps.add(s.toMap());
        }
        m.put("jpeg_output_sizes", sizeMaps);

        float[] focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        List<Double> focalList = new ArrayList<>();
        if (focalLengths != null) {
            for (float f : focalLengths) {
                focalList.add(Double.valueOf(f));
            }
        }
        m.put("focal_lengths", focalList);

        int[] aeModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
        List<String> aeList = new ArrayList<>();
        if (aeModes != null) {
            for (int mode : aeModes) {
                aeList.add(ApiHardwareLogic.aeModeName(mode));
            }
        }
        m.put("auto_exposure_modes", aeList);

        SizeF phys = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (phys != null) {
            Map<String, Object> physMap = new LinkedHashMap<>();
            physMap.put("width", Double.valueOf(phys.getWidth()));
            physMap.put("height", Double.valueOf(phys.getHeight()));
            m.put("physical_size", physMap);
        } else {
            m.put("physical_size", null);
        }

        int[] caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        List<String> capList = new ArrayList<>();
        if (caps != null) {
            for (int cap : caps) {
                capList.add(ApiHardwareLogic.cameraCapabilityName(cap));
            }
        }
        m.put("capabilities", capList);

        Boolean flashAvail = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        m.put("flash_available", Boolean.valueOf(Boolean.TRUE.equals(flashAvail)));

        Integer sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        m.put("sensor_orientation", Integer.valueOf(sensorOrientation != null ? sensorOrientation.intValue() : 0));
        return m;
    }

    private static List<ApiHardwareLogic.Size2D> readJpegSizes(CameraCharacteristics chars) {
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return Collections.emptyList();
        Size[] sizes = map.getOutputSizes(ImageFormat.JPEG);
        if (sizes == null || sizes.length == 0) return Collections.emptyList();
        List<ApiHardwareLogic.Size2D> out = new ArrayList<>(sizes.length);
        for (Size s : sizes) {
            if (s != null && s.getWidth() > 0 && s.getHeight() > 0) {
                out.add(new ApiHardwareLogic.Size2D(s.getWidth(), s.getHeight()));
            }
        }
        return out;
    }

    /* ======================== CAMERA.PHOTO ======================== */

    private static void handleCameraPhoto(ApiCallContext ctx) {
        final ApiHardwareLogic.CameraPhotoParams params;
        try {
            params = ApiHardwareLogic.parseCameraPhotoParams(ctx.args());
        } catch (IllegalArgumentException e) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, e.getMessage());
            return;
        }

        if (!ctx.hasPermission(Manifest.permission.CAMERA)) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "CAMERA permission required");
            return;
        }

        CameraManager cm = (CameraManager) ctx.appContext().getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "CameraManager unavailable");
            return;
        }

        String[] rawIds;
        try {
            rawIds = cm.getCameraIdList();
        } catch (CameraAccessException e) {
            ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "Failed to query cameras: " + e.getMessage());
            return;
        } catch (RuntimeException e) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Camera unavailable: " + e.getMessage());
            return;
        }
        if (rawIds == null || rawIds.length == 0) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "No cameras available on device");
            return;
        }

        List<String> allIds = Arrays.asList(rawIds);
        String resolvedId;
        if (params.cameraId != null) {
            if (!allIds.contains(params.cameraId)) {
                ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Unknown camera_id: " + params.cameraId);
                return;
            }
            resolvedId = params.cameraId;
        } else {
            Map<String, Integer> facingById = new LinkedHashMap<>();
            for (String id : allIds) {
                try {
                    facingById.put(id, cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING));
                } catch (CameraAccessException | RuntimeException ignored) {
                }
            }
            resolvedId = ApiHardwareLogic.selectDefaultCameraId(allIds, facingById);
            if (resolvedId == null) {
                ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Unable to select default camera");
                return;
            }
        }

        CameraCharacteristics chars;
        try {
            chars = cm.getCameraCharacteristics(resolvedId);
        } catch (CameraAccessException e) {
            ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "Failed to read camera characteristics: " + e.getMessage());
            return;
        }

        ApiHardwareLogic.Size2D jpegSize = ApiHardwareLogic.selectJpegSize(
            readJpegSizes(chars), params.targetWidth, params.targetHeight);
        if (jpegSize == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Camera does not support JPEG output");
            return;
        }

        Boolean flashAvailObj = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        boolean flashAvailable = Boolean.TRUE.equals(flashAvailObj);
        Integer orientObj = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int sensorOrientation = orientObj != null ? orientObj.intValue() : 0;
        int[] availableAeModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
        int[] availableAfModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);

        Closeable resourceLease = ctx.acquireResourceLease(ApiCallContext.LEASE_CAMERA_TORCH, CAMERA_LEASE_WAIT_MS);
        if (resourceLease == null) {
            ctx.fail(
                ctx.isCancelled() ? ApiBridgeLogic.ERR_CANCELLED : ApiBridgeLogic.ERR_BUSY,
                "Camera/torch hardware is busy");
            return;
        }

        Closeable fgsLease = ctx.acquireForegroundLease(ApiCallContext.FGS_TYPE_CAMERA, "camera");

        CameraPhotoSession session = new CameraPhotoSession(
            ctx, cm, resolvedId, jpegSize, params, flashAvailable, sensorOrientation,
            availableAeModes, availableAfModes, resourceLease, fgsLease);
        session.start();
    }

    /**
     * Self-contained single-shot Camera2 JPEG capture state machine with deterministic zero-leak
     * teardown across success, error, timeout, and cancellation paths.
     */
    private static final class CameraPhotoSession {
        private final ApiCallContext ctx;
        private final CameraManager cameraManager;
        private final String cameraId;
        private final ApiHardwareLogic.Size2D size;
        private final ApiHardwareLogic.CameraPhotoParams params;
        private final boolean flashAvailable;
        private final int sensorOrientation;
        private final int[] availableAeModes;
        private final int[] availableAfModes;
        private final Closeable resourceLease;
        private final Closeable fgsLease;

        private final Object lock = new Object();
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private boolean closed = false;

        private HandlerThread cameraThread;
        private Handler cameraHandler;
        private ImageReader imageReader;
        private CameraDevice cameraDevice;
        private CameraCaptureSession captureSession;
        private Runnable timeoutTask;

        CameraPhotoSession(
                ApiCallContext ctx,
                CameraManager cameraManager,
                String cameraId,
                ApiHardwareLogic.Size2D size,
                ApiHardwareLogic.CameraPhotoParams params,
                boolean flashAvailable,
                int sensorOrientation,
                int[] availableAeModes,
                int[] availableAfModes,
                Closeable resourceLease,
                Closeable fgsLease) {
            this.ctx = ctx;
            this.cameraManager = cameraManager;
            this.cameraId = cameraId;
            this.size = size;
            this.params = params;
            this.flashAvailable = flashAvailable;
            this.sensorOrientation = sensorOrientation;
            this.availableAeModes = availableAeModes;
            this.availableAfModes = availableAfModes;
            this.resourceLease = resourceLease;
            this.fgsLease = fgsLease;
        }

        void start() {
            ctx.addCancelHook(() -> {
                finished.set(true);
                closeAll();
            });

            if (isDoneOrClosed()) {
                closeAll();
                return;
            }

            HandlerThread thread = new HandlerThread("OronixApiCam-" + ctx.callId());
            thread.start();
            Handler handler = new Handler(thread.getLooper());
            Runnable timeout = () -> finishError(ApiBridgeLogic.ERR_TIMEOUT, "Camera photo capture timed out");

            boolean alreadyClosed;
            synchronized (lock) {
                alreadyClosed = closed || finished.get();
                if (!alreadyClosed) {
                    this.cameraThread = thread;
                    this.cameraHandler = handler;
                    this.timeoutTask = timeout;
                }
            }
            if (alreadyClosed) {
                thread.quitSafely();
                return;
            }

            ctx.mainHandler().postDelayed(timeout, params.timeoutMs);
            if (isDoneOrClosed()) {
                ctx.mainHandler().removeCallbacks(timeout);
                closeAll();
                return;
            }

            ImageReader reader;
            try {
                reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1);
            } catch (RuntimeException e) {
                finishError(ApiBridgeLogic.ERR_INTERNAL, "Failed to allocate ImageReader: " + e.getMessage());
                return;
            }

            synchronized (lock) {
                alreadyClosed = closed || finished.get();
                if (!alreadyClosed) {
                    this.imageReader = reader;
                }
            }
            if (alreadyClosed) {
                safeClose(reader);
                return;
            }

            reader.setOnImageAvailableListener(this::onImageAvailable, handler);

            Executor cameraExecutor = command -> {
                if (command == null) return;
                if (!handler.post(command)) {
                    /* HandlerThread already quit: still deliver late onOpened/onConfigured
                       on workerExecutor so late CameraDevice/Session handles are closed. */
                    ctx.workerExecutor().execute(command);
                }
            };

            try {
                cameraManager.openCamera(cameraId, cameraExecutor, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice device) {
                        handleCameraOpened(device, cameraExecutor);
                    }

                    @Override
                    public void onDisconnected(CameraDevice device) {
                        adoptOrCloseDevice(device);
                        finishError(ApiBridgeLogic.ERR_INTERNAL, "Camera disconnected");
                    }

                    @Override
                    public void onError(CameraDevice device, int error) {
                        adoptOrCloseDevice(device);
                        int code = (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE)
                            ? ApiBridgeLogic.ERR_BUSY
                            : ApiBridgeLogic.ERR_INTERNAL;
                        finishError(code, "Camera device error (" + error + ")");
                    }
                });
            } catch (CameraAccessException e) {
                int reason = e.getReason();
                int code = (reason == CameraAccessException.CAMERA_IN_USE
                        || reason == CameraAccessException.MAX_CAMERAS_IN_USE)
                    ? ApiBridgeLogic.ERR_BUSY
                    : ApiBridgeLogic.ERR_INTERNAL;
                finishError(code, "Failed to open camera: " + e.getMessage());
            } catch (SecurityException se) {
                finishError(ApiBridgeLogic.ERR_NO_PERMISSION, "Camera permission denied");
            } catch (RuntimeException e) {
                finishError(ApiBridgeLogic.ERR_INTERNAL, "Camera open failed: " + e.getMessage());
            }
        }

        private void handleCameraOpened(CameraDevice device, Executor cameraExecutor) {
            ImageReader reader;
            boolean alreadyClosed;
            synchronized (lock) {
                alreadyClosed = closed || finished.get() || this.imageReader == null;
                reader = this.imageReader;
                if (!alreadyClosed) {
                    this.cameraDevice = device;
                }
            }
            if (alreadyClosed) {
                safeClose(device);
                return;
            }

            try {
                OutputConfiguration outCfg = new OutputConfiguration(reader.getSurface());
                SessionConfiguration sessCfg = new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    Collections.singletonList(outCfg),
                    cameraExecutor,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            handleSessionConfigured(device, session, reader);
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            adoptOrCloseSession(session);
                            finishError(ApiBridgeLogic.ERR_INTERNAL, "Camera capture session configuration failed");
                        }
                    });
                device.createCaptureSession(sessCfg);
            } catch (CameraAccessException | RuntimeException e) {
                finishError(ApiBridgeLogic.ERR_INTERNAL, "Failed to create capture session: " + e.getMessage());
            }
        }

        private void handleSessionConfigured(
                CameraDevice device, CameraCaptureSession session, ImageReader reader) {
            Handler handler;
            boolean alreadyClosed;
            synchronized (lock) {
                alreadyClosed = closed || finished.get();
                handler = this.cameraHandler;
                if (!alreadyClosed) {
                    this.captureSession = session;
                }
            }
            if (alreadyClosed) {
                safeClose(session);
                return;
            }

            try {
                CaptureRequest.Builder req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                req.addTarget(reader.getSurface());
                req.set(CaptureRequest.JPEG_QUALITY, Byte.valueOf((byte) params.quality));
                req.set(CaptureRequest.JPEG_ORIENTATION, Integer.valueOf(sensorOrientation));
                if (supportsMode(availableAfModes, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
                    req.set(CaptureRequest.CONTROL_AF_MODE, Integer.valueOf(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE));
                } else if (supportsMode(availableAfModes, CaptureRequest.CONTROL_AF_MODE_AUTO)) {
                    req.set(CaptureRequest.CONTROL_AF_MODE, Integer.valueOf(CaptureRequest.CONTROL_AF_MODE_AUTO));
                }
                applyFlashSettings(req);

                session.capture(req.build(), new CameraCaptureSession.CaptureCallback() {
                    @Override
                    public void onCaptureFailed(
                            CameraCaptureSession s, CaptureRequest request, CaptureFailure failure) {
                        int reason = failure != null ? failure.getReason() : -1;
                        finishError(ApiBridgeLogic.ERR_INTERNAL, "Camera capture failed (reason=" + reason + ")");
                    }
                }, handler);
            } catch (CameraAccessException | RuntimeException e) {
                finishError(ApiBridgeLogic.ERR_INTERNAL, "Failed to submit still capture: " + e.getMessage());
            }
        }

        private void applyFlashSettings(CaptureRequest.Builder req) {
            if (ApiHardwareLogic.CAMERA_FLASH_ON.equals(params.flash) && flashAvailable) {
                if (supportsAeMode(CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH)) {
                    req.set(CaptureRequest.CONTROL_AE_MODE, Integer.valueOf(CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH));
                } else {
                    req.set(CaptureRequest.CONTROL_AE_MODE, Integer.valueOf(CameraMetadata.CONTROL_AE_MODE_ON));
                    req.set(CaptureRequest.FLASH_MODE, Integer.valueOf(CameraMetadata.FLASH_MODE_SINGLE));
                }
            } else if (ApiHardwareLogic.CAMERA_FLASH_AUTO.equals(params.flash)
                    && flashAvailable
                    && supportsAeMode(CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH)) {
                req.set(CaptureRequest.CONTROL_AE_MODE, Integer.valueOf(CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH));
            } else {
                req.set(CaptureRequest.CONTROL_AE_MODE, Integer.valueOf(CameraMetadata.CONTROL_AE_MODE_ON));
                req.set(CaptureRequest.FLASH_MODE, Integer.valueOf(CameraMetadata.FLASH_MODE_OFF));
            }
        }

        private boolean supportsAeMode(int mode) {
            return supportsMode(availableAeModes, mode);
        }

        private static boolean supportsMode(int[] modes, int target) {
            if (modes == null) return false;
            for (int m : modes) {
                if (m == target) return true;
            }
            return false;
        }

        private void onImageAvailable(ImageReader reader) {
            byte[] jpegBytes;
            Image img = null;
            try {
                img = reader.acquireLatestImage();
                if (img == null) return;
                if (isDoneOrClosed()) return;
                Image.Plane[] planes = img.getPlanes();
                if (planes == null || planes.length == 0 || planes[0] == null) {
                    finishError(ApiBridgeLogic.ERR_INTERNAL, "Empty JPEG image plane");
                    return;
                }
                ByteBuffer buf = planes[0].getBuffer();
                jpegBytes = new byte[buf.remaining()];
                buf.get(jpegBytes);
            } catch (RuntimeException e) {
                finishError(ApiBridgeLogic.ERR_INTERNAL, "Failed reading JPEG buffer: " + e.getMessage());
                return;
            } finally {
                if (img != null) {
                    try {
                        img.close();
                    } catch (Throwable ignored) {
                    }
                }
            }

            if (isDoneOrClosed()) return;

            File tmp = null;
            ParcelFileDescriptor pfd = null;
            boolean handedOff = false;
            try {
                tmp = ctx.createTempCacheFile("cam-", ".jpg");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(jpegBytes);
                    fos.flush();
                }
                pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY);
                /* Unlink immediately after opening read-only FD (POSIX keeps inode alive until FD closes). */
                tmp.delete();
                tmp = null;

                if (finished.compareAndSet(false, true)) {
                    closeAll();
                    handedOff = true;
                    Map<String, Object> meta = ApiHardwareLogic.buildCameraPhotoResultMap(
                        cameraId, size.width, size.height, jpegBytes.length);
                    ctx.succeedData(meta, pfd);
                }
            } catch (IOException | RuntimeException e) {
                finishError(ApiBridgeLogic.ERR_INTERNAL, "Failed staging JPEG output: " + e.getMessage());
            } finally {
                if (!handedOff) {
                    ApiBridgeProtocol.closeQuietly(pfd);
                }
                if (tmp != null) {
                    tmp.delete();
                }
            }
        }

        private void adoptOrCloseDevice(CameraDevice device) {
            if (device == null) return;
            boolean closeNow;
            synchronized (lock) {
                closeNow = closed;
                if (!closeNow && this.cameraDevice == null) {
                    this.cameraDevice = device;
                }
            }
            if (closeNow) {
                safeClose(device);
            }
        }

        private void adoptOrCloseSession(CameraCaptureSession session) {
            if (session == null) return;
            boolean closeNow;
            synchronized (lock) {
                closeNow = closed;
                if (!closeNow && this.captureSession == null) {
                    this.captureSession = session;
                }
            }
            if (closeNow) {
                safeClose(session);
            }
        }

        private boolean isDoneOrClosed() {
            if (finished.get() || ctx.isCancelled()) return true;
            synchronized (lock) {
                return closed;
            }
        }

        private void finishError(int code, String message) {
            boolean won = finished.compareAndSet(false, true);
            closeAll();
            if (won) {
                ctx.fail(code, message);
            }
        }

        private void closeAll() {
            CameraCaptureSession sess;
            CameraDevice dev;
            ImageReader reader;
            HandlerThread thread;
            Runnable timeout;
            synchronized (lock) {
                if (closed) return;
                closed = true;
                sess = this.captureSession;
                this.captureSession = null;
                dev = this.cameraDevice;
                this.cameraDevice = null;
                reader = this.imageReader;
                this.imageReader = null;
                thread = this.cameraThread;
                this.cameraThread = null;
                this.cameraHandler = null;
                timeout = this.timeoutTask;
                this.timeoutTask = null;
            }

            if (timeout != null) {
                ctx.mainHandler().removeCallbacks(timeout);
            }
            safeClose(sess);
            safeClose(dev);
            safeClose(reader);
            if (thread != null) {
                try {
                    thread.quitSafely();
                } catch (Throwable ignored) {
                }
            }
            ApiBridgeProtocol.closeQuietly(fgsLease);
            ApiBridgeProtocol.closeQuietly(resourceLease);
        }

        private static void safeClose(AutoCloseable c) {
            if (c == null) return;
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
