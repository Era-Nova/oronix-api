package today.honkai.oronix.api;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-JVM hardware parameter validation, clamping, resolution selection, IPv4/SSID formatting,
 * IR carrier/pattern validation, and Termux-compatible JSON payload builders for Domains 2-4
 * ({@code location}, {@code camera}, {@code nearby}).
 *
 * Strictly zero Android SDK and zero JUnit dependencies.
 */
public final class ApiHardwareLogic {
    /* ======================== LOCATION CONSTANTS ======================== */

    public static final String LOCATION_PROVIDER_AUTO = "auto";
    public static final String LOCATION_PROVIDER_GPS = "gps";
    public static final String LOCATION_PROVIDER_NETWORK = "network";
    public static final String LOCATION_PROVIDER_PASSIVE = "passive";

    public static final String LOCATION_REQUEST_ONCE = "once";
    public static final String LOCATION_REQUEST_LAST = "last";
    public static final String LOCATION_REQUEST_UPDATES = "updates";

    public static final int LOCATION_TIMEOUT_MIN_MS = 1_000;
    public static final int LOCATION_TIMEOUT_MAX_MS = 60_000;
    public static final int LOCATION_TIMEOUT_DEFAULT_MS = 15_000;

    public static final int LOCATION_WATCH_MIN_TIME_MIN_MS = 200;
    public static final int LOCATION_WATCH_MIN_TIME_MAX_MS = 60_000;
    public static final int LOCATION_WATCH_MIN_TIME_DEFAULT_MS = 1_000;
    public static final float LOCATION_WATCH_MIN_DIST_MAX_M = 100_000.0f;
    public static final int LOCATION_WATCH_MAX_COUNT = 10_000;

    public static final long LOCATION_SIGNIFICANT_TIME_DELTA_MS = 120_000L;

    /* ======================== WIFI / NETWORK CONSTANTS ======================== */

    public static final int WIFI_SCAN_TIMEOUT_MIN_MS = 1_000;
    public static final int WIFI_SCAN_TIMEOUT_MAX_MS = 30_000;
    public static final int WIFI_SCAN_TIMEOUT_DEFAULT_MS = 10_000;
    public static final int WIFI_SCAN_MAX_RESULTS = 256;
    public static final int SAFE_JSON_PAYLOAD_BUDGET = 60_000;

    /* Mirrors ScanResult.CHANNEL_WIDTH_* integer codes without Android dependency. */
    public static final int WIFI_CHANNEL_WIDTH_20MHZ = 0;
    public static final int WIFI_CHANNEL_WIDTH_40MHZ = 1;
    public static final int WIFI_CHANNEL_WIDTH_80MHZ = 2;
    public static final int WIFI_CHANNEL_WIDTH_160MHZ = 3;
    public static final int WIFI_CHANNEL_WIDTH_80MHZ_PLUS_MHZ = 4;
    public static final int WIFI_CHANNEL_WIDTH_320MHZ = 5;

    /* ======================== CAMERA CONSTANTS ======================== */

    public static final int CAMERA_QUALITY_MIN = 1;
    public static final int CAMERA_QUALITY_MAX = 100;
    public static final int CAMERA_QUALITY_DEFAULT = 90;

    public static final int CAMERA_TIMEOUT_MIN_MS = 2_000;
    public static final int CAMERA_TIMEOUT_MAX_MS = 30_000;
    public static final int CAMERA_TIMEOUT_DEFAULT_MS = 15_000;

    public static final String CAMERA_FLASH_OFF = "off";
    public static final String CAMERA_FLASH_ON = "on";
    public static final String CAMERA_FLASH_AUTO = "auto";

    /* Mirrors CameraMetadata.LENS_FACING_* integer codes without Android dependency. */
    public static final int LENS_FACING_FRONT = 0;
    public static final int LENS_FACING_BACK = 1;
    public static final int LENS_FACING_EXTERNAL = 2;

    /** Default auto-selection pixel cap (~12.6 MP) to prevent OOM on 48-200 MP sensors unless requested. */
    public static final long CAMERA_DEFAULT_MAX_PIXELS = 4096L * 3072L;

    /* ======================== NEARBY (BT / NFC / IR) CONSTANTS ======================== */

    public static final int BT_SCAN_DURATION_MIN_MS = 1_000;
    public static final int BT_SCAN_DURATION_MAX_MS = 30_000;
    public static final int BT_SCAN_DURATION_DEFAULT_MS = 5_000;
    public static final int BT_SCAN_MAX_DEVICES = 128;

    /* Mirrors BluetoothAdapter.STATE_* integer codes without Android dependency. */
    public static final int BT_STATE_OFF = 10;
    public static final int BT_STATE_TURNING_ON = 11;
    public static final int BT_STATE_ON = 12;
    public static final int BT_STATE_TURNING_OFF = 13;

    public static final int IR_MIN_FREQ_HZ = 1;
    public static final int IR_MAX_FREQ_HZ = 1_000_000;
    public static final int IR_MAX_PATTERN_LEN = 2_048;
    public static final int IR_MAX_PULSE_US = 2_000_000;
    public static final long IR_MAX_TOTAL_DURATION_US = 2_000_000L;

    private ApiHardwareLogic() {}

    /* ======================== COMMON CLAMP / PARSE HELPERS ======================== */

    public static int clampInt(int value, int min, int max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    public static long clampLong(long value, long min, long max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    public static float clampFloat(float value, float min, float max) {
        if (Float.isNaN(value) || value < min) return min;
        if (Float.isInfinite(value) || value > max) return max;
        return value;
    }

    public static String normalizeToken(String raw, String fallback) {
        if (raw == null) return fallback;
        String t = raw.trim().toLowerCase(Locale.ROOT);
        return t.isEmpty() ? fallback : t;
    }

    /**
     * Parses a strict integral value from a JSON {@link Number} or decimal {@link String}.
     * Returns {@code null} if {@code raw} is null, non-numeric, non-integral, or out of int range.
     */
    public static Integer parseStrictInt(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Integer || raw instanceof Short || raw instanceof Byte) {
            return Integer.valueOf(((Number) raw).intValue());
        }
        if (raw instanceof Long) {
            long lv = ((Long) raw).longValue();
            if (lv < Integer.MIN_VALUE || lv > Integer.MAX_VALUE) return null;
            return Integer.valueOf((int) lv);
        }
        if (raw instanceof Number) {
            double dv = ((Number) raw).doubleValue();
            if (Double.isNaN(dv) || Double.isInfinite(dv)) return null;
            if (Math.rint(dv) != dv) return null;
            if (dv < Integer.MIN_VALUE || dv > Integer.MAX_VALUE) return null;
            return Integer.valueOf((int) dv);
        }
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.isEmpty()) return null;
            try {
                return Integer.valueOf(Integer.parseInt(s, 10));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public static Double parseStrictDouble(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number) {
            double dv = ((Number) raw).doubleValue();
            if (Double.isNaN(dv) || Double.isInfinite(dv)) return null;
            return Double.valueOf(dv);
        }
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.isEmpty()) return null;
            try {
                double dv = Double.parseDouble(s);
                if (Double.isNaN(dv) || Double.isInfinite(dv)) return null;
                return Double.valueOf(dv);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static int getOptionalInt(Map<String, Object> args, String key, int fallback) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) return fallback;
        Integer parsed = parseStrictInt(args.get(key));
        if (parsed == null) {
            throw new IllegalArgumentException("Invalid integer parameter: " + key);
        }
        return parsed.intValue();
    }

    private static double getOptionalDouble(Map<String, Object> args, String key, double fallback) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) return fallback;
        Double parsed = parseStrictDouble(args.get(key));
        if (parsed == null) {
            throw new IllegalArgumentException("Invalid numeric parameter: " + key);
        }
        return parsed.doubleValue();
    }

    private static String getOptionalString(Map<String, Object> args, String key, String fallback) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) return fallback;
        Object v = args.get(key);
        if (!(v instanceof String)) {
            throw new IllegalArgumentException("Invalid string parameter: " + key);
        }
        return (String) v;
    }

    /* ======================== LOCATION HELPERS ======================== */

    public static final class LocationGetParams {
        public final String provider;
        public final String request;
        public final int timeoutMs;

        public LocationGetParams(String provider, String request, int timeoutMs) {
            this.provider = provider;
            this.request = request;
            this.timeoutMs = timeoutMs;
        }
    }

    public static final class LocationWatchParams {
        public final String provider;
        public final int minTimeMs;
        public final float minDistanceM;
        public final int count;

        public LocationWatchParams(String provider, int minTimeMs, float minDistanceM, int count) {
            this.provider = provider;
            this.minTimeMs = minTimeMs;
            this.minDistanceM = minDistanceM;
            this.count = count;
        }
    }

    public static boolean isValidLocationProvider(String provider) {
        return LOCATION_PROVIDER_AUTO.equals(provider)
            || LOCATION_PROVIDER_GPS.equals(provider)
            || LOCATION_PROVIDER_NETWORK.equals(provider)
            || LOCATION_PROVIDER_PASSIVE.equals(provider);
    }

    public static boolean isValidLocationRequest(String request) {
        return LOCATION_REQUEST_ONCE.equals(request)
            || LOCATION_REQUEST_LAST.equals(request)
            || LOCATION_REQUEST_UPDATES.equals(request);
    }

    public static LocationGetParams parseLocationGetParams(Map<String, Object> args) {
        String provider = normalizeToken(getOptionalString(args, "provider", LOCATION_PROVIDER_AUTO), LOCATION_PROVIDER_AUTO);
        if (!isValidLocationProvider(provider)) {
            throw new IllegalArgumentException("Invalid location provider: " + provider);
        }
        String request = normalizeToken(getOptionalString(args, "request", LOCATION_REQUEST_ONCE), LOCATION_REQUEST_ONCE);
        if (!isValidLocationRequest(request)) {
            throw new IllegalArgumentException("Invalid location request mode: " + request);
        }
        int rawTimeout = getOptionalInt(args, "timeout_ms", LOCATION_TIMEOUT_DEFAULT_MS);
        int timeoutMs = clampInt(rawTimeout, LOCATION_TIMEOUT_MIN_MS, LOCATION_TIMEOUT_MAX_MS);
        return new LocationGetParams(provider, request, timeoutMs);
    }

    public static LocationWatchParams parseLocationWatchParams(Map<String, Object> args) {
        String provider = normalizeToken(getOptionalString(args, "provider", LOCATION_PROVIDER_AUTO), LOCATION_PROVIDER_AUTO);
        if (!isValidLocationProvider(provider)) {
            throw new IllegalArgumentException("Invalid location provider: " + provider);
        }
        int rawMinTime = (args != null && args.containsKey("min_time_ms") && args.get("min_time_ms") != null)
            ? getOptionalInt(args, "min_time_ms", LOCATION_WATCH_MIN_TIME_DEFAULT_MS)
            : getOptionalInt(args, "interval_ms", LOCATION_WATCH_MIN_TIME_DEFAULT_MS);
        int minTimeMs = clampInt(rawMinTime, LOCATION_WATCH_MIN_TIME_MIN_MS, LOCATION_WATCH_MIN_TIME_MAX_MS);

        double rawDist = getOptionalDouble(args, "min_distance_m", 0.0);
        if (rawDist < 0.0) {
            throw new IllegalArgumentException("min_distance_m must be >= 0");
        }
        float minDistanceM = clampFloat((float) rawDist, 0.0f, LOCATION_WATCH_MIN_DIST_MAX_M);

        int rawCount = (args != null && args.containsKey("count") && args.get("count") != null)
            ? getOptionalInt(args, "count", 0)
            : getOptionalInt(args, "limit", 0);
        if (rawCount < 0) {
            throw new IllegalArgumentException("count must be >= 0");
        }
        int count = rawCount == 0 ? 0 : clampInt(rawCount, 1, LOCATION_WATCH_MAX_COUNT);
        return new LocationWatchParams(provider, minTimeMs, minDistanceM, count);
    }

    /**
     * Returns ordered candidate provider names for {@code requestedProvider}.
     * When {@code hasFinePermission} is false, {@code "gps"} is omitted from {@code "auto"}.
     */
    public static List<String> candidateLocationProviders(String requestedProvider, boolean hasFinePermission) {
        if (LOCATION_PROVIDER_AUTO.equals(requestedProvider)) {
            List<String> list = new ArrayList<>(3);
            if (hasFinePermission) {
                list.add(LOCATION_PROVIDER_GPS);
            }
            list.add(LOCATION_PROVIDER_NETWORK);
            list.add(LOCATION_PROVIDER_PASSIVE);
            return list;
        }
        return Collections.singletonList(requestedProvider);
    }

    /**
     * Returns {@code true} if candidate fix A is preferable to existing best fix B.
     * Prefers significantly newer fixes (&gt; 2 min), otherwise prefers higher accuracy (smaller meters).
     */
    public static boolean isBetterLocation(
            long timeMsA, float accuracyA, boolean hasAccuracyA,
            long timeMsB, float accuracyB, boolean hasAccuracyB) {
        long timeDelta = timeMsA - timeMsB;
        boolean significantlyNewer = timeDelta > LOCATION_SIGNIFICANT_TIME_DELTA_MS;
        boolean significantlyOlder = timeDelta < -LOCATION_SIGNIFICANT_TIME_DELTA_MS;
        if (significantlyNewer) return true;
        if (significantlyOlder) return false;

        boolean newer = timeDelta > 0L;
        if (hasAccuracyA && hasAccuracyB) {
            float accDelta = accuracyA - accuracyB;
            boolean moreAccurate = accDelta < 0.0f;
            boolean significantlyLessAccurate = accDelta > 200.0f;
            if (moreAccurate) return true;
            if (newer && !significantlyLessAccurate) return true;
            return false;
        }
        if (hasAccuracyA && !hasAccuracyB) return true;
        if (!hasAccuracyA && hasAccuracyB) return false;
        return newer;
    }

    public static long computeElapsedMs(long nowElapsedNanos, long fixElapsedNanos) {
        if (fixElapsedNanos <= 0L || nowElapsedNanos <= fixElapsedNanos) return 0L;
        return (nowElapsedNanos - fixElapsedNanos) / 1_000_000L;
    }

    public static Map<String, Object> buildLocationMap(
            double latitude,
            double longitude,
            double altitude,
            float accuracy,
            float verticalAccuracy,
            boolean hasVerticalAccuracy,
            float bearing,
            float speed,
            long elapsedMs,
            String provider) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("latitude", Double.valueOf(latitude));
        m.put("longitude", Double.valueOf(longitude));
        m.put("altitude", Double.valueOf(altitude));
        m.put("accuracy", Double.valueOf(accuracy));
        m.put("vertical_accuracy", Double.valueOf(hasVerticalAccuracy ? verticalAccuracy : 0.0));
        m.put("bearing", Double.valueOf(bearing));
        m.put("speed", Double.valueOf(speed));
        m.put("elapsedMs", Long.valueOf(Math.max(0L, elapsedMs)));
        m.put("provider", provider != null ? provider : "");
        return m;
    }

    /* ======================== NETWORK & WIFI HELPERS ======================== */

    public static final class WifiScanParams {
        public final boolean fresh;
        public final int timeoutMs;

        public WifiScanParams(boolean fresh, int timeoutMs) {
            this.fresh = fresh;
            this.timeoutMs = timeoutMs;
        }
    }

    public static WifiScanParams parseWifiScanParams(Map<String, Object> args) {
        boolean fresh = ApiBridgeLogic.getJsonBoolean(args, "fresh", true);
        int rawTimeout = getOptionalInt(args, "timeout_ms", WIFI_SCAN_TIMEOUT_DEFAULT_MS);
        int timeoutMs = clampInt(rawTimeout, WIFI_SCAN_TIMEOUT_MIN_MS, WIFI_SCAN_TIMEOUT_MAX_MS);
        return new WifiScanParams(fresh, timeoutMs);
    }

    /** Formats Android {@code WifiInfo.getIpAddress()} little-endian integer into dotted IPv4. */
    public static String formatIpv4LittleEndian(int ipAddress) {
        int b0 = ipAddress & 0xFF;
        int b1 = (ipAddress >>> 8) & 0xFF;
        int b2 = (ipAddress >>> 16) & 0xFF;
        int b3 = (ipAddress >>> 24) & 0xFF;
        return b0 + "." + b1 + "." + b2 + "." + b3;
    }

    /** Strips surrounding quotes from Android Wi-Fi SSID strings while preserving {@code <unknown ssid>}. */
    public static String stripSsidQuotes(String rawSsid) {
        if (rawSsid == null) return "";
        if (rawSsid.length() >= 2 && rawSsid.charAt(0) == '"' && rawSsid.charAt(rawSsid.length() - 1) == '"') {
            return rawSsid.substring(1, rawSsid.length() - 1);
        }
        return rawSsid;
    }

    public static int wifiChannelBandwidthMhz(int channelWidth) {
        switch (channelWidth) {
            case WIFI_CHANNEL_WIDTH_20MHZ: return 20;
            case WIFI_CHANNEL_WIDTH_40MHZ: return 40;
            case WIFI_CHANNEL_WIDTH_80MHZ: return 80;
            case WIFI_CHANNEL_WIDTH_160MHZ: return 160;
            case WIFI_CHANNEL_WIDTH_80MHZ_PLUS_MHZ: return 160;
            case WIFI_CHANNEL_WIDTH_320MHZ: return 320;
            default: return 20;
        }
    }

    public static int wifiCenterFrequencyMhz(int primaryFrequencyMhz, int channelWidth, int centerFreq0Mhz) {
        if (channelWidth == WIFI_CHANNEL_WIDTH_20MHZ || centerFreq0Mhz <= 0) {
            return primaryFrequencyMhz;
        }
        return centerFreq0Mhz;
    }

    public static Map<String, Object> buildNetworkInfoMap(
            boolean connected,
            List<String> transports,
            boolean validated,
            boolean metered,
            String interfaceName,
            List<String> linkAddresses,
            List<String> dnsServers) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connected", Boolean.valueOf(connected));
        m.put("transports", transports != null ? new ArrayList<>(transports) : Collections.emptyList());
        m.put("validated", Boolean.valueOf(validated));
        m.put("metered", Boolean.valueOf(metered));
        m.put("interface_name", interfaceName != null ? interfaceName : "");
        m.put("link_addresses", linkAddresses != null ? new ArrayList<>(linkAddresses) : Collections.emptyList());
        m.put("dns_servers", dnsServers != null ? new ArrayList<>(dnsServers) : Collections.emptyList());
        return m;
    }

    public static Map<String, Object> buildWifiInfoMap(
            String bssid,
            int frequencyMhz,
            String ip,
            int linkSpeedMbps,
            String macAddress,
            int networkId,
            int rssi,
            String ssid,
            boolean ssidHidden,
            String supplicantState,
            boolean locationPermissionGranted) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bssid", bssid != null ? bssid : "");
        m.put("frequency_mhz", Integer.valueOf(frequencyMhz));
        m.put("ip", (ip != null && !ip.isEmpty()) ? ip : "0.0.0.0");
        m.put("link_speed_mbps", Integer.valueOf(linkSpeedMbps));
        m.put("mac_address", macAddress != null ? macAddress : "");
        m.put("network_id", Integer.valueOf(networkId));
        m.put("rssi", Integer.valueOf(rssi));
        m.put("ssid", stripSsidQuotes(ssid));
        m.put("ssid_hidden", Boolean.valueOf(ssidHidden));
        m.put("supplicant_state", (supplicantState != null && !supplicantState.isEmpty()) ? supplicantState : "UNKNOWN");
        m.put("location_permission_granted", Boolean.valueOf(locationPermissionGranted));
        return m;
    }

    public static Map<String, Object> buildWifiScanResultMap(
            String bssid,
            int frequencyMhz,
            int rssi,
            String ssid,
            long timestamp,
            int channelWidth,
            int centerFreq0Mhz) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bssid", bssid != null ? bssid : "");
        m.put("frequency_mhz", Integer.valueOf(frequencyMhz));
        m.put("rssi", Integer.valueOf(rssi));
        m.put("ssid", stripSsidQuotes(ssid));
        m.put("timestamp", Long.valueOf(timestamp));
        m.put("channel_bandwidth_mhz", Integer.valueOf(wifiChannelBandwidthMhz(channelWidth)));
        m.put("center_frequency_mhz", Integer.valueOf(wifiCenterFrequencyMhz(frequencyMhz, channelWidth, centerFreq0Mhz)));
        return m;
    }

    /**
     * Bounds a list of JSON-serializable map entries so the encoded UTF-8 payload stays safely
     * under {@code maxBytes} without mid-JSON truncation.
     */
    public static List<Map<String, Object>> trimEntriesToJsonBudget(
            List<Map<String, Object>> entries, int maxCount, int maxBytes) {
        if (entries == null || entries.isEmpty() || maxCount <= 0 || maxBytes <= 0) {
            return Collections.emptyList();
        }
        int cap = Math.min(entries.size(), maxCount);
        List<Map<String, Object>> out = new ArrayList<>(cap);
        int usedBytes = 256; /* Reserve headroom for wrapper keys and delimiters. */
        for (int i = 0; i < cap; i++) {
            Map<String, Object> item = entries.get(i);
            if (item == null) continue;
            int itemBytes = ApiBridgeLogic.toJson(item).getBytes(StandardCharsets.UTF_8).length + 1;
            if (usedBytes + itemBytes > maxBytes) {
                break;
            }
            out.add(item);
            usedBytes += itemBytes;
        }
        return out;
    }

    /* ======================== CAMERA HELPERS ======================== */

    public static final class Size2D {
        public final int width;
        public final int height;

        public Size2D(int width, int height) {
            this.width = width;
            this.height = height;
        }

        public long area() {
            return (long) width * (long) height;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("width", Integer.valueOf(width));
            m.put("height", Integer.valueOf(height));
            return m;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Size2D)) return false;
            Size2D other = (Size2D) o;
            return width == other.width && height == other.height;
        }

        @Override
        public int hashCode() {
            return 31 * width + height;
        }

        @Override
        public String toString() {
            return width + "x" + height;
        }
    }

    public static final class CameraPhotoParams {
        public final String cameraId;
        public final int targetWidth;
        public final int targetHeight;
        public final int quality;
        public final String flash;
        public final int timeoutMs;

        public CameraPhotoParams(
                String cameraId,
                int targetWidth,
                int targetHeight,
                int quality,
                String flash,
                int timeoutMs) {
            this.cameraId = cameraId;
            this.targetWidth = targetWidth;
            this.targetHeight = targetHeight;
            this.quality = quality;
            this.flash = flash;
            this.timeoutMs = timeoutMs;
        }
    }

    public static CameraPhotoParams parseCameraPhotoParams(Map<String, Object> args) {
        String rawId = getOptionalString(args, "camera_id", null);
        String cameraId = (rawId != null && !rawId.trim().isEmpty()) ? rawId.trim() : null;

        int targetWidth = 0;
        if (args != null && args.containsKey("width") && args.get("width") != null) {
            targetWidth = getOptionalInt(args, "width", 0);
            if (targetWidth <= 0) {
                throw new IllegalArgumentException("width must be > 0");
            }
        }
        int targetHeight = 0;
        if (args != null && args.containsKey("height") && args.get("height") != null) {
            targetHeight = getOptionalInt(args, "height", 0);
            if (targetHeight <= 0) {
                throw new IllegalArgumentException("height must be > 0");
            }
        }

        int rawQuality = getOptionalInt(args, "quality", CAMERA_QUALITY_DEFAULT);
        int quality = clampInt(rawQuality, CAMERA_QUALITY_MIN, CAMERA_QUALITY_MAX);

        String flash = normalizeToken(getOptionalString(args, "flash", CAMERA_FLASH_OFF), CAMERA_FLASH_OFF);
        if (!CAMERA_FLASH_OFF.equals(flash) && !CAMERA_FLASH_ON.equals(flash) && !CAMERA_FLASH_AUTO.equals(flash)) {
            throw new IllegalArgumentException("Invalid flash mode: " + flash);
        }

        int rawTimeout = getOptionalInt(args, "timeout_ms", CAMERA_TIMEOUT_DEFAULT_MS);
        int timeoutMs = clampInt(rawTimeout, CAMERA_TIMEOUT_MIN_MS, CAMERA_TIMEOUT_MAX_MS);

        return new CameraPhotoParams(cameraId, targetWidth, targetHeight, quality, flash, timeoutMs);
    }

    /**
     * Selects the best JPEG output size from {@code available}:
     * - When both {@code targetWidth} and {@code targetHeight} are positive, minimizes squared
     *   Euclidean dimension error (tie-breaking by preferring sizes &gt;= target, then smaller area).
     * - When only one dimension is positive, minimizes error along that dimension (tie-breaking by larger area).
     * - When neither is specified, picks the largest size &lt;= {@link #CAMERA_DEFAULT_MAX_PIXELS}
     *   (falling back to the smallest available size if all exceed the cap).
     */
    public static Size2D selectJpegSize(List<Size2D> available, int targetWidth, int targetHeight) {
        if (available == null || available.isEmpty()) return null;
        List<Size2D> valid = new ArrayList<>(available.size());
        for (Size2D s : available) {
            if (s != null && s.width > 0 && s.height > 0) {
                valid.add(s);
            }
        }
        if (valid.isEmpty()) return null;

        if (targetWidth > 0 && targetHeight > 0) {
            Size2D best = null;
            long bestScore = Long.MAX_VALUE;
            boolean bestCovers = false;
            for (Size2D s : valid) {
                long dw = (long) s.width - targetWidth;
                long dh = (long) s.height - targetHeight;
                long score = dw * dw + dh * dh;
                boolean covers = s.width >= targetWidth && s.height >= targetHeight;
                if (best == null
                        || score < bestScore
                        || (score == bestScore && covers && !bestCovers)
                        || (score == bestScore && covers == bestCovers && s.area() < best.area())) {
                    best = s;
                    bestScore = score;
                    bestCovers = covers;
                }
            }
            return best;
        }

        if (targetWidth > 0) {
            Size2D best = null;
            int bestDiff = Integer.MAX_VALUE;
            for (Size2D s : valid) {
                int diff = Math.abs(s.width - targetWidth);
                if (best == null || diff < bestDiff || (diff == bestDiff && s.area() > best.area())) {
                    best = s;
                    bestDiff = diff;
                }
            }
            return best;
        }

        if (targetHeight > 0) {
            Size2D best = null;
            int bestDiff = Integer.MAX_VALUE;
            for (Size2D s : valid) {
                int diff = Math.abs(s.height - targetHeight);
                if (best == null || diff < bestDiff || (diff == bestDiff && s.area() > best.area())) {
                    best = s;
                    bestDiff = diff;
                }
            }
            return best;
        }

        Size2D bestUnderCap = null;
        Size2D smallestOverCap = null;
        for (Size2D s : valid) {
            long area = s.area();
            if (area <= CAMERA_DEFAULT_MAX_PIXELS) {
                if (bestUnderCap == null || area > bestUnderCap.area()) {
                    bestUnderCap = s;
                }
            } else {
                if (smallestOverCap == null || area < smallestOverCap.area()) {
                    smallestOverCap = s;
                }
            }
        }
        return bestUnderCap != null ? bestUnderCap : smallestOverCap;
    }

    public static List<Size2D> sortSizesDescending(List<Size2D> sizes) {
        if (sizes == null || sizes.isEmpty()) return Collections.emptyList();
        List<Size2D> out = new ArrayList<>();
        for (Size2D s : sizes) {
            if (s != null && s.width > 0 && s.height > 0) out.add(s);
        }
        Collections.sort(out, new Comparator<Size2D>() {
            @Override
            public int compare(Size2D a, Size2D b) {
                int cmp = Long.compare(b.area(), a.area());
                if (cmp != 0) return cmp;
                return Integer.compare(b.width, a.width);
            }
        });
        return out;
    }

    /**
     * Picks the default camera ID when caller omits {@code camera_id}:
     * prefers {@code "0"} if it is back-facing, otherwise first back-facing camera,
     * otherwise {@code "0"} if present, otherwise first camera ID.
     */
    public static String selectDefaultCameraId(List<String> cameraIds, Map<String, Integer> facingById) {
        if (cameraIds == null || cameraIds.isEmpty()) return null;
        String firstBack = null;
        boolean hasZero = false;
        for (String id : cameraIds) {
            if (id == null) continue;
            if ("0".equals(id)) hasZero = true;
            Integer facing = facingById != null ? facingById.get(id) : null;
            if (facing != null && facing.intValue() == LENS_FACING_BACK) {
                if ("0".equals(id)) return "0";
                if (firstBack == null) firstBack = id;
            }
        }
        if (firstBack != null) return firstBack;
        if (hasZero) return "0";
        return cameraIds.get(0);
    }

    public static String cameraFacingName(Integer lensFacing) {
        if (lensFacing == null) return "unknown";
        switch (lensFacing.intValue()) {
            case LENS_FACING_FRONT: return "front";
            case LENS_FACING_BACK: return "back";
            case LENS_FACING_EXTERNAL: return "external";
            default: return "unknown";
        }
    }

    public static String aeModeName(int mode) {
        switch (mode) {
            case 0: return "CONTROL_AE_MODE_OFF";
            case 1: return "CONTROL_AE_MODE_ON";
            case 2: return "CONTROL_AE_MODE_ON_AUTO_FLASH";
            case 3: return "CONTROL_AE_MODE_ON_ALWAYS_FLASH";
            case 4: return "CONTROL_AE_MODE_ON_AUTO_FLASH_REDEYE";
            case 5: return "CONTROL_AE_MODE_ON_EXTERNAL_FLASH";
            case 6: return "CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY";
            default: return "CONTROL_AE_MODE_" + mode;
        }
    }

    public static String cameraCapabilityName(int cap) {
        switch (cap) {
            case 0: return "backward_compatible";
            case 1: return "manual_sensor";
            case 2: return "manual_post_processing";
            case 3: return "raw";
            case 4: return "private_reprocessing";
            case 5: return "read_sensor_settings";
            case 6: return "burst_capture";
            case 7: return "yuv_reprocessing";
            case 8: return "depth_output";
            case 9: return "constrained_high_speed_video";
            case 10: return "motion_tracking";
            case 11: return "logical_multi_camera";
            case 12: return "monochrome";
            case 13: return "secure_image_data";
            case 14: return "system_camera";
            case 15: return "offline_processing";
            case 16: return "ultra_high_resolution_sensor";
            case 17: return "remosaic_reprocessing";
            case 18: return "dynamic_range_ten_bit";
            case 19: return "stream_use_case";
            case 20: return "color_space_profiles";
            default: return "capability_" + cap;
        }
    }

    public static Map<String, Object> buildCameraPhotoResultMap(
            String cameraId, int width, int height, long bytes) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("camera_id", cameraId != null ? cameraId : "");
        m.put("width", Integer.valueOf(width));
        m.put("height", Integer.valueOf(height));
        m.put("bytes", Long.valueOf(Math.max(0L, bytes)));
        m.put("mime", "image/jpeg");
        return m;
    }

    /* ======================== NEARBY (BT / NFC / IR) HELPERS ======================== */

    public static String bluetoothAdapterStateName(int state) {
        switch (state) {
            case BT_STATE_OFF: return "off";
            case BT_STATE_TURNING_ON: return "turning_on";
            case BT_STATE_ON: return "on";
            case BT_STATE_TURNING_OFF: return "turning_off";
            default: return "unknown";
        }
    }

    public static int parseBtScanDurationMs(Map<String, Object> args) {
        int raw = BT_SCAN_DURATION_DEFAULT_MS;
        if (args != null && args.containsKey("duration_ms") && args.get("duration_ms") != null) {
            raw = getOptionalInt(args, "duration_ms", BT_SCAN_DURATION_DEFAULT_MS);
        } else if (args != null && args.containsKey("timeout_ms") && args.get("timeout_ms") != null) {
            raw = getOptionalInt(args, "timeout_ms", BT_SCAN_DURATION_DEFAULT_MS);
        }
        return clampInt(raw, BT_SCAN_DURATION_MIN_MS, BT_SCAN_DURATION_MAX_MS);
    }

    public static Map<String, Object> buildBtScanDeviceMap(
            String address, String name, int rssi, boolean connectable, Integer txPower) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("address", address != null ? address : "");
        m.put("name", name != null ? name : "");
        m.put("rssi", Integer.valueOf(rssi));
        m.put("connectable", Boolean.valueOf(connectable));
        m.put("tx_power", txPower);
        return m;
    }

    public static Map<String, Object> buildNfcStatusMap(
            boolean supported, boolean enabled, boolean secureNfcSupported, boolean secureNfcEnabled) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("supported", Boolean.valueOf(supported));
        m.put("enabled", Boolean.valueOf(enabled));
        m.put("secure_nfc_supported", Boolean.valueOf(secureNfcSupported));
        m.put("secure_nfc_enabled", Boolean.valueOf(secureNfcEnabled));
        return m;
    }

    public static final class IrFrequencyRange {
        public final int min;
        public final int max;

        public IrFrequencyRange(int min, int max) {
            this.min = min;
            this.max = max;
        }

        public boolean contains(int frequencyHz) {
            return frequencyHz >= min && frequencyHz <= max;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("min", Integer.valueOf(min));
            m.put("max", Integer.valueOf(max));
            return m;
        }
    }

    public static final class IrTransmitParams {
        public final int frequency;
        public final int[] pattern;
        public final long totalDurationUs;

        public IrTransmitParams(int frequency, int[] pattern, long totalDurationUs) {
            this.frequency = frequency;
            this.pattern = pattern;
            this.totalDurationUs = totalDurationUs;
        }
    }

    public static boolean isFrequencyInRanges(int frequencyHz, List<IrFrequencyRange> ranges) {
        if (ranges == null || ranges.isEmpty()) return false;
        for (IrFrequencyRange r : ranges) {
            if (r != null && r.contains(frequencyHz)) return true;
        }
        return false;
    }

    /**
     * Parses an IR alternating on/off microsecond pattern from either a JSON list of positive
     * integers or a comma-separated string (e.g. {@code "9000,4500,560,560"}).
     */
    public static int[] parseIrPattern(Object rawPattern) {
        if (rawPattern == null) {
            throw new IllegalArgumentException("IR pattern is required");
        }
        List<Object> items;
        if (rawPattern instanceof List<?>) {
            List<?> rawList = (List<?>) rawPattern;
            items = new ArrayList<>(rawList.size());
            items.addAll(rawList);
        } else if (rawPattern instanceof String) {
            String s = ((String) rawPattern).trim();
            if (s.isEmpty()) {
                throw new IllegalArgumentException("IR pattern must not be empty");
            }
            String[] parts = s.split(",", -1);
            items = new ArrayList<>(parts.length);
            items.addAll(Arrays.asList(parts));
        } else {
            throw new IllegalArgumentException("IR pattern must be a list of integers or comma-separated string");
        }

        if (items.isEmpty()) {
            throw new IllegalArgumentException("IR pattern must not be empty");
        }
        if (items.size() > IR_MAX_PATTERN_LEN) {
            throw new IllegalArgumentException("IR pattern exceeds max length (" + IR_MAX_PATTERN_LEN + ")");
        }

        int[] out = new int[items.size()];
        long totalUs = 0L;
        for (int i = 0; i < items.size(); i++) {
            Integer val = parseStrictInt(items.get(i));
            if (val == null || val.intValue() <= 0) {
                throw new IllegalArgumentException("IR pattern element at index " + i + " must be a positive integer");
            }
            int pulse = val.intValue();
            if (pulse > IR_MAX_PULSE_US) {
                throw new IllegalArgumentException("IR pulse duration at index " + i + " exceeds max (" + IR_MAX_PULSE_US + " us)");
            }
            totalUs += pulse;
            if (totalUs > IR_MAX_TOTAL_DURATION_US) {
                throw new IllegalArgumentException("IR pattern total duration exceeds max (" + IR_MAX_TOTAL_DURATION_US + " us)");
            }
            out[i] = pulse;
        }
        return out;
    }

    public static IrTransmitParams validateIrTransmitArgs(
            Map<String, Object> args, List<IrFrequencyRange> supportedRanges) {
        if (args == null || !args.containsKey("frequency") || args.get("frequency") == null) {
            throw new IllegalArgumentException("IR frequency is required");
        }
        Integer freqObj = parseStrictInt(args.get("frequency"));
        if (freqObj == null) {
            throw new IllegalArgumentException("IR frequency must be an integer (Hz)");
        }
        int freq = freqObj.intValue();
        if (freq < IR_MIN_FREQ_HZ || freq > IR_MAX_FREQ_HZ) {
            throw new IllegalArgumentException("IR frequency out of valid range: " + freq);
        }
        if (supportedRanges != null && !supportedRanges.isEmpty() && !isFrequencyInRanges(freq, supportedRanges)) {
            throw new IllegalArgumentException("IR frequency " + freq + " Hz is outside emitter carrier ranges");
        }
        int[] pattern = parseIrPattern(args.get("pattern"));
        long totalUs = 0L;
        for (int p : pattern) totalUs += p;
        return new IrTransmitParams(freq, pattern, totalUs);
    }

    public static Map<String, Object> buildIrTransmitResultMap(int frequency, int[] pattern) {
        long totalUs = 0L;
        if (pattern != null) {
            for (int p : pattern) totalUs += p;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("transmitted", Boolean.TRUE);
        m.put("frequency", Integer.valueOf(frequency));
        m.put("pulses", Integer.valueOf(pattern != null ? pattern.length : 0));
        m.put("duration_us", Long.valueOf(totalUs));
        return m;
    }
}
