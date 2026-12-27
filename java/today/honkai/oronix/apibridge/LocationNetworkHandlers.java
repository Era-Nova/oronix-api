package today.honkai.oronix.apibridge;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TransportInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiSsid;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Looper;
import android.os.SystemClock;
import java.io.Closeable;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiBridgeProtocol;
import today.honkai.oronix.api.ApiHardwareLogic;

/**
 * Domain 2 ({@code location} &amp; Wi-Fi/Network) API handlers:
 * {@code location.get}, {@code location.watch}, {@code network.info}, {@code wifi.info}, {@code wifi.scan}.
 */
final class LocationNetworkHandlers {
    private LocationNetworkHandlers() {}

    static void register(ApiHandlerRegistry reg) {
        reg.register(
            ApiBridgeLogic.METHOD_LOCATION_GET,
            ApiBridgeLogic.DOMAIN_LOCATION,
            false,
            Collections.singletonList(Manifest.permission.ACCESS_COARSE_LOCATION),
            LocationNetworkHandlers::handleLocationGet);
        reg.register(
            ApiBridgeLogic.METHOD_LOCATION_WATCH,
            ApiBridgeLogic.DOMAIN_LOCATION,
            true,
            Collections.singletonList(Manifest.permission.ACCESS_COARSE_LOCATION),
            LocationNetworkHandlers::handleLocationWatch);
        reg.register(
            ApiBridgeLogic.METHOD_NETWORK_INFO,
            ApiBridgeLogic.DOMAIN_LOCATION,
            false,
            Collections.singletonList(Manifest.permission.ACCESS_NETWORK_STATE),
            LocationNetworkHandlers::handleNetworkInfo);
        reg.register(
            ApiBridgeLogic.METHOD_WIFI_INFO,
            ApiBridgeLogic.DOMAIN_LOCATION,
            false,
            Collections.singletonList(Manifest.permission.ACCESS_WIFI_STATE),
            LocationNetworkHandlers::handleWifiInfo);
        reg.register(
            ApiBridgeLogic.METHOD_WIFI_SCAN,
            ApiBridgeLogic.DOMAIN_LOCATION,
            false,
            Arrays.asList(
                Manifest.permission.ACCESS_WIFI_STATE,
                Manifest.permission.ACCESS_FINE_LOCATION),
            LocationNetworkHandlers::handleWifiScan);
    }

    /* ======================== COMPAT LOCATION LISTENER ======================== */

    /**
     * Explicit {@link LocationListener} implementation covering methods that were abstract on
     * Android 10 (API 29) to avoid {@link AbstractMethodError} on API 29 devices.
     */
    private abstract static class CompatLocationListener implements LocationListener {
        @Override
        public void onProviderEnabled(String provider) {}

        @Override
        public void onProviderDisabled(String provider) {}

        @Override
        @SuppressWarnings("deprecation")
        public void onStatusChanged(String provider, int status, Bundle extras) {}
    }

    /* ======================== LOCATION.GET ======================== */

    private static void handleLocationGet(ApiCallContext ctx) {
        final ApiHardwareLogic.LocationGetParams params;
        try {
            params = ApiHardwareLogic.parseLocationGetParams(ctx.args());
        } catch (IllegalArgumentException e) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, e.getMessage());
            return;
        }

        boolean hasFine = ctx.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION);
        boolean hasCoarse = ctx.hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (!checkLocationPermission(ctx, params.provider, hasFine, hasCoarse)) {
            return;
        }

        LocationManager lm = (LocationManager) ctx.appContext().getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "LocationManager unavailable");
            return;
        }

        if (ApiHardwareLogic.LOCATION_REQUEST_LAST.equals(params.request)) {
            handleLocationLast(ctx, lm, params.provider, hasFine);
            return;
        }

        List<String> providers = resolveEnabledProviders(lm, params.provider, hasFine);
        if (providers.isEmpty()) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "No enabled location provider available for: " + params.provider);
            return;
        }

        final Closeable fgsLease = ctx.acquireForegroundLease(ApiCallContext.FGS_TYPE_LOCATION, "location");
        final Object stateLock = new Object();
        final AtomicBoolean done = new AtomicBoolean(false);
        final List<CancellationSignal> signals = new ArrayList<>();
        final List<LocationListener> listeners = new ArrayList<>();
        final boolean[] cleanedUp = {false};

        final Runnable[] timeoutRef = new Runnable[1];
        final Runnable cleanup = () -> {
            List<CancellationSignal> toCancel;
            List<LocationListener> toRemove;
            Runnable t;
            synchronized (stateLock) {
                if (cleanedUp[0]) return;
                cleanedUp[0] = true;
                toCancel = new ArrayList<>(signals);
                signals.clear();
                toRemove = new ArrayList<>(listeners);
                listeners.clear();
                t = timeoutRef[0];
            }
            if (t != null) {
                ctx.mainHandler().removeCallbacks(t);
            }
            for (CancellationSignal sig : toCancel) {
                try {
                    sig.cancel();
                } catch (Throwable ignored) {
                }
            }
            for (LocationListener l : toRemove) {
                try {
                    lm.removeUpdates(l);
                } catch (Throwable ignored) {
                }
            }
            ApiBridgeProtocol.closeQuietly(fgsLease);
        };

        timeoutRef[0] = () -> {
            if (done.compareAndSet(false, true)) {
                cleanup.run();
                ctx.fail(ApiBridgeLogic.ERR_TIMEOUT, "Location request timed out");
            }
        };

        ctx.addCancelHook(() -> {
            done.set(true);
            cleanup.run();
        });

        if (done.get() || ctx.isCancelled()) {
            cleanup.run();
            return;
        }

        ctx.mainHandler().postDelayed(timeoutRef[0], params.timeoutMs);
        if (done.get() || ctx.isCancelled()) {
            ctx.mainHandler().removeCallbacks(timeoutRef[0]);
            cleanup.run();
            return;
        }

        boolean useOnceApi = ApiHardwareLogic.LOCATION_REQUEST_ONCE.equals(params.request);
        if (useOnceApi && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            final AtomicInteger remaining = new AtomicInteger(providers.size());
            int started = 0;
            for (String prov : providers) {
                CancellationSignal sig = new CancellationSignal();
                boolean active;
                synchronized (stateLock) {
                    active = !cleanedUp[0] && !done.get();
                    if (active) {
                        signals.add(sig);
                    }
                }
                if (!active) {
                    sig.cancel();
                    return;
                }
                try {
                    lm.getCurrentLocation(prov, sig, ctx.workerExecutor(), new Consumer<Location>() {
                        @Override
                        public void accept(Location loc) {
                            if (loc != null) {
                                if (done.compareAndSet(false, true)) {
                                    cleanup.run();
                                    ctx.succeedData(locationToMap(loc));
                                }
                            } else if (remaining.decrementAndGet() <= 0) {
                                if (done.compareAndSet(false, true)) {
                                    cleanup.run();
                                    ctx.fail(ApiBridgeLogic.ERR_TIMEOUT, "Unable to obtain current location fix");
                                }
                            }
                        }
                    });
                    started++;
                } catch (SecurityException se) {
                    if (remaining.decrementAndGet() <= 0 && done.compareAndSet(false, true)) {
                        cleanup.run();
                        ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "Location permission denied: " + se.getMessage());
                        return;
                    }
                } catch (RuntimeException e) {
                    if (remaining.decrementAndGet() <= 0 && done.compareAndSet(false, true)) {
                        cleanup.run();
                        ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Failed to obtain current location: " + e.getMessage());
                        return;
                    }
                }
            }
            if (started == 0 && done.compareAndSet(false, true)) {
                cleanup.run();
                ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Failed to start current location request");
            }
            return;
        }

        /* API 29 fallback for request="once" (requestSingleUpdate) or request="updates" on API 29-35. */
        final LocationListener listener = new CompatLocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                if (loc == null) return;
                if (done.compareAndSet(false, true)) {
                    cleanup.run();
                    ctx.succeedData(locationToMap(loc));
                }
            }
        };

        boolean active;
        synchronized (stateLock) {
            active = !cleanedUp[0] && !done.get();
            if (active) {
                listeners.add(listener);
            }
        }
        if (!active) {
            cleanup.run();
            return;
        }

        int started = 0;
        SecurityException lastSec = null;
        for (String prov : providers) {
            if (done.get() || ctx.isCancelled()) break;
            try {
                if (useOnceApi) {
                    requestSingleUpdateLegacy(lm, prov, listener, ctx.mainHandler().getLooper());
                } else {
                    lm.requestLocationUpdates(prov, 0L, 0.0f, listener, ctx.mainHandler().getLooper());
                }
                started++;
            } catch (SecurityException se) {
                lastSec = se;
            } catch (RuntimeException ignored) {
            }
        }
        if (started == 0) {
            if (done.compareAndSet(false, true)) {
                cleanup.run();
                if (lastSec != null) {
                    ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "Location permission denied");
                } else {
                    ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Failed to subscribe to location provider");
                }
            }
        } else if (done.get() || ctx.isCancelled()) {
            cleanup.run();
            try {
                lm.removeUpdates(listener);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void handleLocationLast(
            ApiCallContext ctx, LocationManager lm, String requestedProvider, boolean hasFine) {
        List<String> candidates = new ArrayList<>(
            ApiHardwareLogic.candidateLocationProviders(requestedProvider, hasFine));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && ApiHardwareLogic.LOCATION_PROVIDER_AUTO.equals(requestedProvider)
                && !candidates.contains(LocationManager.FUSED_PROVIDER)) {
            candidates.add(0, LocationManager.FUSED_PROVIDER);
        }
        Location best = null;
        SecurityException lastSec = null;
        for (String prov : candidates) {
            if (!hasProviderSafe(lm, prov)) continue;
            try {
                Location loc = lm.getLastKnownLocation(prov);
                if (loc == null) continue;
                if (best == null || ApiHardwareLogic.isBetterLocation(
                        loc.getTime(), loc.getAccuracy(), loc.hasAccuracy(),
                        best.getTime(), best.getAccuracy(), best.hasAccuracy())) {
                    best = loc;
                }
            } catch (SecurityException se) {
                lastSec = se;
            } catch (RuntimeException ignored) {
            }
        }
        if (best != null) {
            ctx.succeedData(locationToMap(best));
        } else if (lastSec != null) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "Location permission denied");
        } else {
            ctx.fail(ApiBridgeLogic.ERR_TIMEOUT, "No last known location available");
        }
    }

    /* ======================== LOCATION.WATCH ======================== */

    private static void handleLocationWatch(ApiCallContext ctx) {
        final ApiHardwareLogic.LocationWatchParams params;
        try {
            params = ApiHardwareLogic.parseLocationWatchParams(ctx.args());
        } catch (IllegalArgumentException e) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, e.getMessage());
            return;
        }

        boolean hasFine = ctx.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION);
        boolean hasCoarse = ctx.hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (!checkLocationPermission(ctx, params.provider, hasFine, hasCoarse)) {
            return;
        }

        LocationManager lm = (LocationManager) ctx.appContext().getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "LocationManager unavailable");
            return;
        }

        List<String> providers = resolveEnabledProviders(lm, params.provider, hasFine);
        if (providers.isEmpty()) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "No enabled location provider available for: " + params.provider);
            return;
        }

        final Closeable fgsLease = ctx.acquireForegroundLease(ApiCallContext.FGS_TYPE_LOCATION, "location");
        final Object stateLock = new Object();
        final AtomicBoolean done = new AtomicBoolean(false);
        final AtomicInteger emitted = new AtomicInteger(0);
        final boolean[] cleanedUp = {false};
        final LocationListener[] listenerRef = new LocationListener[1];

        final Runnable cleanup = () -> {
            LocationListener l;
            synchronized (stateLock) {
                if (cleanedUp[0]) return;
                cleanedUp[0] = true;
                l = listenerRef[0];
                listenerRef[0] = null;
            }
            if (l != null) {
                try {
                    lm.removeUpdates(l);
                } catch (Throwable ignored) {
                }
            }
            ApiBridgeProtocol.closeQuietly(fgsLease);
        };

        final LocationListener listener = new CompatLocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                if (loc == null || done.get() || ctx.isCancelled()) return;
                int n = emitted.incrementAndGet();
                if (params.count > 0 && n > params.count) {
                    return;
                }
                ctx.emitDataEvent(locationToMap(loc));
                if (params.count > 0 && n == params.count) {
                    if (done.compareAndSet(false, true)) {
                        cleanup.run();
                        Map<String, Object> summary = new LinkedHashMap<>();
                        summary.put("count", Integer.valueOf(n));
                        summary.put("provider", params.provider);
                        ctx.succeedData(summary);
                    }
                }
            }
        };

        synchronized (stateLock) {
            listenerRef[0] = listener;
        }

        ctx.addCancelHook(() -> {
            done.set(true);
            cleanup.run();
        });

        if (done.get() || ctx.isCancelled()) {
            cleanup.run();
            return;
        }

        int started = 0;
        SecurityException lastSec = null;
        for (String prov : providers) {
            if (done.get() || ctx.isCancelled()) break;
            try {
                lm.requestLocationUpdates(
                    prov,
                    params.minTimeMs,
                    params.minDistanceM,
                    listener,
                    ctx.mainHandler().getLooper());
                started++;
            } catch (SecurityException se) {
                lastSec = se;
            } catch (RuntimeException ignored) {
            }
        }
        if (started == 0) {
            if (done.compareAndSet(false, true)) {
                cleanup.run();
                if (lastSec != null) {
                    ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "Location permission denied");
                } else {
                    ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Failed to start location updates");
                }
            }
        } else if (done.get() || ctx.isCancelled()) {
            cleanup.run();
            try {
                lm.removeUpdates(listener);
            } catch (Throwable ignored) {
            }
        }
    }

    /* ======================== NETWORK.INFO ======================== */

    private static void handleNetworkInfo(ApiCallContext ctx) {
        if (!ctx.hasPermission(Manifest.permission.ACCESS_NETWORK_STATE)) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "ACCESS_NETWORK_STATE permission required");
            return;
        }
        ConnectivityManager cm = (ConnectivityManager) ctx.appContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "ConnectivityManager unavailable");
            return;
        }

        Network active;
        try {
            active = cm.getActiveNetwork();
        } catch (SecurityException se) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "Network state access denied");
            return;
        }
        if (active == null) {
            ctx.succeedData(ApiHardwareLogic.buildNetworkInfoMap(
                false,
                Collections.emptyList(),
                false,
                false,
                "",
                Collections.emptyList(),
                Collections.emptyList()));
            return;
        }

        NetworkCapabilities caps = null;
        LinkProperties lp = null;
        try {
            caps = cm.getNetworkCapabilities(active);
            lp = cm.getLinkProperties(active);
        } catch (SecurityException se) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "Network metadata access denied");
            return;
        }

        List<String> transports = new ArrayList<>();
        boolean validated = false;
        boolean metered = false;
        if (caps != null) {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports.add("wifi");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports.add("cellular");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports.add("ethernet");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transports.add("vpn");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) transports.add("bluetooth");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI_AWARE)) transports.add("wifi_aware");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_LOWPAN)) transports.add("lowpan");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)) {
                transports.add("usb");
            }
            validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        } else {
            try {
                metered = cm.isActiveNetworkMetered();
            } catch (SecurityException ignored) {
            }
        }

        String iface = "";
        List<String> linkAddrs = new ArrayList<>();
        List<String> dnsServers = new ArrayList<>();
        if (lp != null) {
            if (lp.getInterfaceName() != null) {
                iface = lp.getInterfaceName();
            }
            for (LinkAddress la : lp.getLinkAddresses()) {
                if (la == null || la.getAddress() == null) continue;
                String host = la.getAddress().getHostAddress();
                if (host != null) {
                    linkAddrs.add(host + "/" + la.getPrefixLength());
                }
            }
            for (InetAddress dns : lp.getDnsServers()) {
                if (dns == null) continue;
                String host = dns.getHostAddress();
                if (host != null) {
                    dnsServers.add(host);
                }
            }
        }

        ctx.succeedData(ApiHardwareLogic.buildNetworkInfoMap(
            true, transports, validated, metered, iface, linkAddrs, dnsServers));
    }

    /* ======================== WIFI.INFO ======================== */

    private static void handleWifiInfo(ApiCallContext ctx) {
        if (!ctx.hasPermission(Manifest.permission.ACCESS_WIFI_STATE)) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "ACCESS_WIFI_STATE permission required");
            return;
        }
        boolean hasFineLocation = ctx.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION);
        Context appCtx = ctx.appContext().getApplicationContext();
        WifiManager wm = (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "WifiManager unavailable");
            return;
        }

        WifiInfo info = null;
        String ipFromLink = null;
        if (ctx.hasPermission(Manifest.permission.ACCESS_NETWORK_STATE)) {
            ConnectivityManager cm = (ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                try {
                    Network active = cm.getActiveNetwork();
                    if (active != null) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                        if (caps != null) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                TransportInfo ti = caps.getTransportInfo();
                                if (ti instanceof WifiInfo) {
                                    info = (WifiInfo) ti;
                                }
                            }
                            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                                LinkProperties lp = cm.getLinkProperties(active);
                                ipFromLink = extractFirstIpv4(lp);
                            }
                        }
                    }
                } catch (SecurityException ignored) {
                }
            }
        }

        if (info == null) {
            try {
                info = getLegacyConnectionInfo(wm);
            } catch (SecurityException se) {
                ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "Wi-Fi state access denied");
                return;
            }
        }

        if (info == null) {
            ctx.succeedData(ApiHardwareLogic.buildWifiInfoMap(
                "", -1, "0.0.0.0", -1, "", -1, -127, "", false, "DISCONNECTED", hasFineLocation));
            return;
        }

        String bssid = "";
        String ssid = "";
        String mac = "";
        int freq = -1;
        int linkSpeed = -1;
        int networkId = -1;
        int rssi = -127;
        boolean hidden = false;
        String supplicant = "UNKNOWN";

        try {
            bssid = info.getBSSID();
        } catch (SecurityException ignored) {
        }
        try {
            ssid = info.getSSID();
        } catch (SecurityException ignored) {
        }
        try {
            mac = info.getMacAddress();
        } catch (SecurityException ignored) {
        }
        freq = info.getFrequency();
        linkSpeed = info.getLinkSpeed();
        networkId = info.getNetworkId();
        rssi = info.getRssi();
        hidden = info.getHiddenSSID();
        SupplicantState ss = info.getSupplicantState();
        if (ss != null) {
            supplicant = ss.name();
        }

        String ip = ipFromLink;
        if (ip == null || ip.isEmpty()) {
            ip = ApiHardwareLogic.formatIpv4LittleEndian(getLegacyIpAddress(info));
        }

        ctx.succeedData(ApiHardwareLogic.buildWifiInfoMap(
            bssid, freq, ip, linkSpeed, mac, networkId, rssi, ssid, hidden, supplicant, hasFineLocation));
    }

    /* ======================== WIFI.SCAN ======================== */

    private static void handleWifiScan(ApiCallContext ctx) {
        if (!ctx.hasPermission(Manifest.permission.ACCESS_WIFI_STATE)) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "ACCESS_WIFI_STATE permission required");
            return;
        }
        if (!ctx.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "ACCESS_FINE_LOCATION permission required for Wi-Fi scan");
            return;
        }

        final ApiHardwareLogic.WifiScanParams params;
        try {
            params = ApiHardwareLogic.parseWifiScanParams(ctx.args());
        } catch (IllegalArgumentException e) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, e.getMessage());
            return;
        }

        final Context appCtx = ctx.appContext().getApplicationContext();
        final WifiManager wm = (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "WifiManager unavailable");
            return;
        }

        boolean canTrigger = params.fresh && ctx.hasPermission(Manifest.permission.CHANGE_WIFI_STATE);
        if (!canTrigger) {
            deliverWifiScanResults(ctx, wm, false);
            return;
        }

        final Object stateLock = new Object();
        final AtomicBoolean done = new AtomicBoolean(false);
        final boolean[] registered = {false};
        final boolean[] cleanedUp = {false};
        final Runnable[] timeoutRef = new Runnable[1];
        final BroadcastReceiver[] receiverRef = new BroadcastReceiver[1];

        final Runnable cleanup = () -> {
            BroadcastReceiver rx;
            boolean wasReg;
            Runnable t;
            synchronized (stateLock) {
                if (cleanedUp[0]) return;
                cleanedUp[0] = true;
                rx = receiverRef[0];
                wasReg = registered[0];
                registered[0] = false;
                t = timeoutRef[0];
            }
            if (t != null) {
                ctx.mainHandler().removeCallbacks(t);
            }
            if (wasReg && rx != null) {
                try {
                    appCtx.unregisterReceiver(rx);
                } catch (RuntimeException ignored) {
                }
            }
        };

        final BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                boolean updated = intent != null
                    && intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, true);
                if (done.compareAndSet(false, true)) {
                    cleanup.run();
                    ctx.workerExecutor().execute(() -> deliverWifiScanResults(ctx, wm, updated));
                }
            }
        };

        timeoutRef[0] = () -> {
            if (done.compareAndSet(false, true)) {
                cleanup.run();
                ctx.workerExecutor().execute(() -> deliverWifiScanResults(ctx, wm, false));
            }
        };

        synchronized (stateLock) {
            receiverRef[0] = receiver;
        }

        ctx.addCancelHook(() -> {
            done.set(true);
            cleanup.run();
        });

        if (done.get() || ctx.isCancelled()) {
            cleanup.run();
            return;
        }

        IntentFilter filter = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        boolean regOk = false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appCtx.registerReceiver(receiver, filter);
            }
            regOk = true;
        } catch (RuntimeException e) {
            if (done.compareAndSet(false, true)) {
                cleanup.run();
                deliverWifiScanResults(ctx, wm, false);
            }
            return;
        }

        boolean alreadyClosed;
        synchronized (stateLock) {
            alreadyClosed = cleanedUp[0] || done.get();
            if (!alreadyClosed) {
                registered[0] = regOk;
            }
        }
        if (alreadyClosed) {
            try {
                appCtx.unregisterReceiver(receiver);
            } catch (RuntimeException ignored) {
            }
            return;
        }

        ctx.mainHandler().postDelayed(timeoutRef[0], params.timeoutMs);
        if (done.get() || ctx.isCancelled()) {
            ctx.mainHandler().removeCallbacks(timeoutRef[0]);
            cleanup.run();
            return;
        }

        boolean started = false;
        try {
            started = startLegacyWifiScan(wm);
        } catch (RuntimeException ignored) {
        }

        if (!started) {
            /* Android throttled or rejected active scan trigger; immediately return latest cached results. */
            if (done.compareAndSet(false, true)) {
                cleanup.run();
                deliverWifiScanResults(ctx, wm, false);
            }
        } else if (done.get() || ctx.isCancelled()) {
            cleanup.run();
        }
    }

    private static void deliverWifiScanResults(ApiCallContext ctx, WifiManager wm, boolean fresh) {
        if (ctx.isCancelled()) return;
        List<ScanResult> raw;
        try {
            raw = wm.getScanResults();
        } catch (SecurityException se) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "Wi-Fi scan results permission denied");
            return;
        } catch (RuntimeException e) {
            ctx.fail(ApiBridgeLogic.ERR_INTERNAL, "Failed to read Wi-Fi scan results: " + e.getMessage());
            return;
        }

        List<Map<String, Object>> items = new ArrayList<>();
        if (raw != null) {
            for (ScanResult sr : raw) {
                if (sr == null) continue;
                String ssid = extractScanResultSsid(sr);
                items.add(ApiHardwareLogic.buildWifiScanResultMap(
                    sr.BSSID,
                    sr.frequency,
                    sr.level,
                    ssid,
                    sr.timestamp,
                    sr.channelWidth,
                    sr.centerFreq0));
            }
        }

        List<Map<String, Object>> bounded = ApiHardwareLogic.trimEntriesToJsonBudget(
            items, ApiHardwareLogic.WIFI_SCAN_MAX_RESULTS, ApiHardwareLogic.SAFE_JSON_PAYLOAD_BUDGET);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("results", bounded);
        result.put("count", Integer.valueOf(bounded.size()));
        result.put("fresh", Boolean.valueOf(fresh));
        result.put("truncated", Boolean.valueOf(bounded.size() < items.size()));
        ctx.succeedData(result);
    }

    /* ======================== INTERNAL HELPERS ======================== */

    private static boolean checkLocationPermission(
            ApiCallContext ctx, String provider, boolean hasFine, boolean hasCoarse) {
        if (ApiHardwareLogic.LOCATION_PROVIDER_GPS.equals(provider)) {
            if (!hasFine) {
                ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "ACCESS_FINE_LOCATION required for gps provider");
                return false;
            }
            return true;
        }
        if (!hasFine && !hasCoarse) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "ACCESS_FINE_LOCATION or ACCESS_COARSE_LOCATION required");
            return false;
        }
        return true;
    }

    private static List<String> resolveEnabledProviders(
            LocationManager lm, String requestedProvider, boolean hasFine) {
        if (ApiHardwareLogic.LOCATION_PROVIDER_AUTO.equals(requestedProvider)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && hasProviderSafe(lm, LocationManager.FUSED_PROVIDER)
                    && isProviderEnabledSafe(lm, LocationManager.FUSED_PROVIDER)) {
                return Collections.singletonList(LocationManager.FUSED_PROVIDER);
            }
            List<String> enabled = new ArrayList<>(2);
            if (hasFine && hasProviderSafe(lm, LocationManager.GPS_PROVIDER)
                    && isProviderEnabledSafe(lm, LocationManager.GPS_PROVIDER)) {
                enabled.add(LocationManager.GPS_PROVIDER);
            }
            if (hasProviderSafe(lm, LocationManager.NETWORK_PROVIDER)
                    && isProviderEnabledSafe(lm, LocationManager.NETWORK_PROVIDER)) {
                enabled.add(LocationManager.NETWORK_PROVIDER);
            }
            if (enabled.isEmpty()
                    && hasProviderSafe(lm, LocationManager.PASSIVE_PROVIDER)
                    && isProviderEnabledSafe(lm, LocationManager.PASSIVE_PROVIDER)) {
                enabled.add(LocationManager.PASSIVE_PROVIDER);
            }
            return enabled;
        }
        if (hasProviderSafe(lm, requestedProvider) && isProviderEnabledSafe(lm, requestedProvider)) {
            return Collections.singletonList(requestedProvider);
        }
        return Collections.emptyList();
    }

    private static boolean hasProviderSafe(LocationManager lm, String provider) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                return lm.hasProvider(provider);
            }
            List<String> all = lm.getAllProviders();
            return all != null && all.contains(provider);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean isProviderEnabledSafe(LocationManager lm, String provider) {
        try {
            return lm.isProviderEnabled(provider);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static Map<String, Object> locationToMap(Location loc) {
        long elapsedMs = ApiHardwareLogic.computeElapsedMs(
            SystemClock.elapsedRealtimeNanos(), loc.getElapsedRealtimeNanos());
        return ApiHardwareLogic.buildLocationMap(
            loc.getLatitude(),
            loc.getLongitude(),
            loc.hasAltitude() ? loc.getAltitude() : 0.0,
            loc.hasAccuracy() ? loc.getAccuracy() : 0.0f,
            loc.hasVerticalAccuracy() ? loc.getVerticalAccuracyMeters() : 0.0f,
            loc.hasVerticalAccuracy(),
            loc.hasBearing() ? loc.getBearing() : 0.0f,
            loc.hasSpeed() ? loc.getSpeed() : 0.0f,
            elapsedMs,
            loc.getProvider());
    }

    private static String extractFirstIpv4(LinkProperties lp) {
        if (lp == null) return null;
        for (LinkAddress la : lp.getLinkAddresses()) {
            if (la != null && la.getAddress() instanceof Inet4Address) {
                String host = la.getAddress().getHostAddress();
                if (host != null && !host.isEmpty()) return host;
            }
        }
        return null;
    }

    private static String extractScanResultSsid(ScanResult sr) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            WifiSsid ws = sr.getWifiSsid();
            if (ws == null) return "";
            byte[] bytes = ws.getBytes();
            if (bytes == null || bytes.length == 0) return "";
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return getLegacyScanResultSsid(sr);
    }

    /* ======================== ISOLATED LEGACY API 29-32 FALLBACKS ======================== */

    @SuppressWarnings("deprecation")
    private static void requestSingleUpdateLegacy(
            LocationManager lm, String provider, LocationListener listener, Looper looper) {
        lm.requestSingleUpdate(provider, listener, looper);
    }

    @SuppressWarnings("deprecation")
    private static WifiInfo getLegacyConnectionInfo(WifiManager wm) {
        return wm.getConnectionInfo();
    }

    @SuppressWarnings("deprecation")
    private static int getLegacyIpAddress(WifiInfo info) {
        return info.getIpAddress();
    }

    @SuppressWarnings("deprecation")
    private static boolean startLegacyWifiScan(WifiManager wm) {
        return wm.startScan();
    }

    @SuppressWarnings("deprecation")
    private static String getLegacyScanResultSsid(ScanResult sr) {
        return sr.SSID != null ? sr.SSID : "";
    }
}
