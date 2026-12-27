package today.honkai.oronix.apibridge;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.hardware.ConsumerIrManager;
import android.nfc.NfcAdapter;
import android.os.Build;
import java.io.Closeable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiBridgeProtocol;
import today.honkai.oronix.api.ApiHardwareLogic;

/**
 * Domain 4 ({@code nearby}: Bluetooth, NFC, Consumer IR) API handlers:
 * {@code bt.status}, {@code bt.scan}, {@code nfc.status}, {@code ir.frequencies}, {@code ir.transmit}.
 */
final class NearbyApiHandlers {
    private static final long BT_SCAN_LEASE_WAIT_MS = 1_000L;

    private NearbyApiHandlers() {}

    static void register(ApiHandlerRegistry reg) {
        reg.register(
            ApiBridgeLogic.METHOD_BT_STATUS,
            ApiBridgeLogic.DOMAIN_NEARBY,
            false,
            Collections.emptyList(),
            NearbyApiHandlers::handleBtStatus);
        reg.register(
            ApiBridgeLogic.METHOD_BT_SCAN,
            ApiBridgeLogic.DOMAIN_NEARBY,
            true,
            btScanRequiredPermissions(),
            NearbyApiHandlers::handleBtScan);
        reg.register(
            ApiBridgeLogic.METHOD_NFC_STATUS,
            ApiBridgeLogic.DOMAIN_NEARBY,
            false,
            Collections.emptyList(),
            NearbyApiHandlers::handleNfcStatus);
        reg.register(
            ApiBridgeLogic.METHOD_IR_FREQUENCIES,
            ApiBridgeLogic.DOMAIN_NEARBY,
            false,
            Collections.emptyList(),
            NearbyApiHandlers::handleIrFrequencies);
        reg.register(
            ApiBridgeLogic.METHOD_IR_TRANSMIT,
            ApiBridgeLogic.DOMAIN_NEARBY,
            false,
            Collections.emptyList(),
            NearbyApiHandlers::handleIrTransmit);
    }

    private static List<String> btScanRequiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return Collections.singletonList(Manifest.permission.BLUETOOTH_SCAN);
        }
        return Arrays.asList(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.BLUETOOTH_ADMIN);
    }

    /* ======================== BT.STATUS ======================== */

    private static void handleBtStatus(ApiCallContext ctx) {
        BluetoothManager bm = (BluetoothManager) ctx.appContext().getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        if (adapter == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Bluetooth hardware unavailable");
            return;
        }

        boolean enabled = false;
        int state = ApiHardwareLogic.BT_STATE_OFF;
        try {
            enabled = adapter.isEnabled();
            state = adapter.getState();
        } catch (SecurityException se) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "Bluetooth status permission denied");
            return;
        }

        boolean canConnect = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ? ctx.hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
            : ctx.hasPermission(Manifest.permission.BLUETOOTH);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("supported", Boolean.TRUE);
        result.put("enabled", Boolean.valueOf(enabled));
        result.put("state", ApiHardwareLogic.bluetoothAdapterStateName(state));
        result.put("connect_permission_granted", Boolean.valueOf(canConnect));

        if (canConnect) {
            try {
                String name = adapter.getName();
                result.put("name", name != null ? name : "");
            } catch (SecurityException ignored) {
            }
            try {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                result.put("bonded_count", Integer.valueOf(bonded != null ? bonded.size() : 0));
            } catch (SecurityException ignored) {
            }
        }

        ctx.succeedData(result);
    }

    /* ======================== BT.SCAN ======================== */

    private static void handleBtScan(ApiCallContext ctx) {
        final int durationMs;
        try {
            durationMs = ApiHardwareLogic.parseBtScanDurationMs(ctx.args());
        } catch (IllegalArgumentException e) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, e.getMessage());
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!ctx.hasPermission(Manifest.permission.BLUETOOTH_SCAN)) {
                ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "BLUETOOTH_SCAN permission required");
                return;
            }
        } else {
            if (!ctx.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    || !ctx.hasPermission(Manifest.permission.BLUETOOTH_ADMIN)) {
                ctx.fail(
                    ApiBridgeLogic.ERR_NO_PERMISSION,
                    "ACCESS_FINE_LOCATION and BLUETOOTH_ADMIN permissions required");
                return;
            }
        }

        BluetoothManager bm = (BluetoothManager) ctx.appContext().getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        if (adapter == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Bluetooth hardware unavailable");
            return;
        }
        if (!adapter.isEnabled()) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Bluetooth adapter is disabled");
            return;
        }

        final BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Bluetooth LE scanner unavailable");
            return;
        }

        final Closeable scanLease = ctx.acquireResourceLease(ApiCallContext.LEASE_BT_SCAN, BT_SCAN_LEASE_WAIT_MS);
        if (scanLease == null) {
            ctx.fail(
                ctx.isCancelled() ? ApiBridgeLogic.ERR_CANCELLED : ApiBridgeLogic.ERR_BUSY,
                "Bluetooth scan is already in progress");
            return;
        }

        final boolean canReadDeviceName = Build.VERSION.SDK_INT < Build.VERSION_CODES.S
            || ctx.hasPermission(Manifest.permission.BLUETOOTH_CONNECT);

        final Object stateLock = new Object();
        final AtomicBoolean done = new AtomicBoolean(false);
        final Map<String, Map<String, Object>> seenDevices = new LinkedHashMap<>();
        final boolean[] truncated = {false};
        final boolean[] scanStarted = {false};
        final boolean[] cleanedUp = {false};
        final Runnable[] stopTimerRef = new Runnable[1];
        final ScanCallback[] callbackRef = new ScanCallback[1];

        final Runnable cleanup = () -> {
            ScanCallback cb;
            boolean shouldStop;
            Runnable timer;
            synchronized (stateLock) {
                if (cleanedUp[0]) return;
                cleanedUp[0] = true;
                cb = callbackRef[0];
                shouldStop = scanStarted[0];
                scanStarted[0] = false;
                timer = stopTimerRef[0];
            }
            if (timer != null) {
                ctx.mainHandler().removeCallbacks(timer);
            }
            if (shouldStop && cb != null) {
                try {
                    scanner.stopScan(cb);
                } catch (RuntimeException ignored) {
                }
            }
            ApiBridgeProtocol.closeQuietly(scanLease);
        };

        final Runnable completeScan = () -> {
            if (!done.compareAndSet(false, true)) return;
            cleanup.run();
            ctx.workerExecutor().execute(() -> {
                List<Map<String, Object>> devices;
                boolean wasTruncated;
                synchronized (stateLock) {
                    devices = new ArrayList<>(seenDevices.values());
                    wasTruncated = truncated[0];
                }
                List<Map<String, Object>> bounded = ApiHardwareLogic.trimEntriesToJsonBudget(
                    devices, ApiHardwareLogic.BT_SCAN_MAX_DEVICES, ApiHardwareLogic.SAFE_JSON_PAYLOAD_BUDGET);
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("devices", bounded);
                summary.put("count", Integer.valueOf(bounded.size()));
                summary.put("duration_ms", Integer.valueOf(durationMs));
                summary.put("truncated", Boolean.valueOf(wasTruncated || bounded.size() < devices.size()));
                ctx.succeedData(summary);
            });
        };

        final ScanCallback scanCallback = new ScanCallback() {
            private void processResult(ScanResult result) {
                if (result == null || done.get() || ctx.isCancelled()) return;
                BluetoothDevice dev = result.getDevice();
                if (dev == null) return;
                String address = dev.getAddress();
                if (address == null || address.isEmpty()) return;

                String name = null;
                ScanRecord record = result.getScanRecord();
                if (record != null) {
                    name = record.getDeviceName();
                }
                if ((name == null || name.isEmpty()) && canReadDeviceName) {
                    try {
                        name = dev.getName();
                    } catch (SecurityException ignored) {
                    }
                }

                int rssi = result.getRssi();
                boolean connectable = result.isConnectable();
                int rawTx = result.getTxPower();
                Integer txPower = (rawTx == ScanResult.TX_POWER_NOT_PRESENT)
                    ? null
                    : Integer.valueOf(rawTx);

                Map<String, Object> eventMap = null;
                boolean hitCap = false;
                synchronized (stateLock) {
                    if (cleanedUp[0] || done.get()) return;
                    if (seenDevices.containsKey(address)) return;
                    if (seenDevices.size() >= ApiHardwareLogic.BT_SCAN_MAX_DEVICES) {
                        truncated[0] = true;
                        hitCap = true;
                    } else {
                        eventMap = ApiHardwareLogic.buildBtScanDeviceMap(
                            address, name, rssi, connectable, txPower);
                        seenDevices.put(address, eventMap);
                    }
                }

                if (eventMap != null) {
                    ctx.emitDataEvent(eventMap);
                }
                if (hitCap) {
                    completeScan.run();
                }
            }

            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                processResult(result);
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                if (results == null) return;
                for (ScanResult r : results) {
                    processResult(r);
                }
            }

            @Override
            public void onScanFailed(int errorCode) {
                if (done.compareAndSet(false, true)) {
                    cleanup.run();
                    ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "BLE scan failed (code=" + errorCode + ")");
                }
            }
        };

        synchronized (stateLock) {
            callbackRef[0] = scanCallback;
            stopTimerRef[0] = completeScan;
        }

        ctx.addCancelHook(() -> {
            done.set(true);
            cleanup.run();
        });

        if (done.get() || ctx.isCancelled()) {
            cleanup.run();
            return;
        }

        ScanSettings settings = new ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build();

        try {
            scanner.startScan(null, settings, scanCallback);
        } catch (SecurityException se) {
            if (done.compareAndSet(false, true)) {
                cleanup.run();
                ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "Bluetooth scan permission denied: " + se.getMessage());
            }
            return;
        } catch (IllegalStateException ise) {
            if (done.compareAndSet(false, true)) {
                cleanup.run();
                ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Bluetooth adapter unavailable for scanning");
            }
            return;
        } catch (RuntimeException e) {
            if (done.compareAndSet(false, true)) {
                cleanup.run();
                ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "Failed to start BLE scan: " + e.getMessage());
            }
            return;
        }

        boolean alreadyClosed;
        synchronized (stateLock) {
            alreadyClosed = cleanedUp[0] || done.get();
            if (!alreadyClosed) {
                scanStarted[0] = true;
            }
        }
        if (alreadyClosed) {
            try {
                scanner.stopScan(scanCallback);
            } catch (RuntimeException ignored) {
            }
            return;
        }

        ctx.mainHandler().postDelayed(completeScan, durationMs);
        if (done.get() || ctx.isCancelled()) {
            ctx.mainHandler().removeCallbacks(completeScan);
            cleanup.run();
        }
    }

    /* ======================== NFC.STATUS ======================== */

    private static void handleNfcStatus(ApiCallContext ctx) {
        NfcAdapter adapter = NfcAdapter.getDefaultAdapter(ctx.appContext());
        if (adapter == null) {
            ctx.succeedData(ApiHardwareLogic.buildNfcStatusMap(false, false, false, false));
            return;
        }

        boolean enabled = false;
        boolean secureSupported = false;
        boolean secureEnabled = false;
        try {
            enabled = adapter.isEnabled();
        } catch (RuntimeException ignored) {
        }
        try {
            secureSupported = adapter.isSecureNfcSupported();
        } catch (RuntimeException ignored) {
        }
        if (secureSupported) {
            try {
                secureEnabled = adapter.isSecureNfcEnabled();
            } catch (RuntimeException ignored) {
            }
        }

        ctx.succeedData(ApiHardwareLogic.buildNfcStatusMap(true, enabled, secureSupported, secureEnabled));
    }

    /* ======================== IR.FREQUENCIES ======================== */

    private static void handleIrFrequencies(ApiCallContext ctx) {
        ConsumerIrManager ir = (ConsumerIrManager) ctx.appContext().getSystemService(Context.CONSUMER_IR_SERVICE);
        if (ir == null || !hasIrEmitterSafe(ir)) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Consumer IR emitter not available");
            return;
        }

        List<ApiHardwareLogic.IrFrequencyRange> ranges = readIrRanges(ir);
        List<Map<String, Object>> freqMaps = new ArrayList<>(ranges.size());
        for (ApiHardwareLogic.IrFrequencyRange r : ranges) {
            freqMaps.add(r.toMap());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("frequencies", freqMaps);
        result.put("count", Integer.valueOf(freqMaps.size()));
        ctx.succeedData(result);
    }

    /* ======================== IR.TRANSMIT ======================== */

    private static void handleIrTransmit(ApiCallContext ctx) {
        if (!ctx.hasPermission(Manifest.permission.TRANSMIT_IR)) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "TRANSMIT_IR permission required");
            return;
        }
        ConsumerIrManager ir = (ConsumerIrManager) ctx.appContext().getSystemService(Context.CONSUMER_IR_SERVICE);
        if (ir == null || !hasIrEmitterSafe(ir)) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Consumer IR emitter not available");
            return;
        }

        List<ApiHardwareLogic.IrFrequencyRange> supportedRanges = readIrRanges(ir);
        final ApiHardwareLogic.IrTransmitParams params;
        try {
            params = ApiHardwareLogic.validateIrTransmitArgs(ctx.args(), supportedRanges);
        } catch (IllegalArgumentException e) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, e.getMessage());
            return;
        }

        try {
            ir.transmit(params.frequency, params.pattern);
        } catch (SecurityException se) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "IR transmit permission denied");
            return;
        } catch (IllegalArgumentException iae) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Invalid IR transmission parameters: " + iae.getMessage());
            return;
        } catch (UnsupportedOperationException uoe) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "IR transmission unsupported on this device");
            return;
        } catch (RuntimeException e) {
            ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "IR transmission failed: " + e.getMessage());
            return;
        }

        ctx.succeedData(ApiHardwareLogic.buildIrTransmitResultMap(params.frequency, params.pattern));
    }

    /* ======================== IR HELPERS ======================== */

    private static boolean hasIrEmitterSafe(ConsumerIrManager ir) {
        try {
            return ir.hasIrEmitter();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static List<ApiHardwareLogic.IrFrequencyRange> readIrRanges(ConsumerIrManager ir) {
        ConsumerIrManager.CarrierFrequencyRange[] raw;
        try {
            raw = ir.getCarrierFrequencies();
        } catch (RuntimeException ignored) {
            return Collections.emptyList();
        }
        if (raw == null || raw.length == 0) return Collections.emptyList();
        List<ApiHardwareLogic.IrFrequencyRange> out = new ArrayList<>(raw.length);
        for (ConsumerIrManager.CarrierFrequencyRange r : raw) {
            if (r != null) {
                out.add(new ApiHardwareLogic.IrFrequencyRange(r.getMinFrequency(), r.getMaxFrequency()));
            }
        }
        return out;
    }
}
