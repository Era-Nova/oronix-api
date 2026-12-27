package today.honkai.oronix.api;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone pure-JVM unit tests for {@link ApiHardwareLogic} (zero Android SDK, zero JUnit).
 */
public final class ApiHardwareLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        passed++;
    }

    private static void checkThrows(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    public static void main(String[] args) {
        /* 1. Clamping & strict number parsing */
        check(ApiHardwareLogic.clampInt(500, 1000, 60000) == 1000, "clampInt lower bound");
        check(ApiHardwareLogic.clampInt(99999, 1000, 60000) == 60000, "clampInt upper bound");
        check(ApiHardwareLogic.clampInt(5000, 1000, 60000) == 5000, "clampInt in range");
        check(ApiHardwareLogic.clampFloat(Float.NaN, 0.0f, 10.0f) == 0.0f, "clampFloat NaN -> min");
        check(ApiHardwareLogic.clampFloat(Float.POSITIVE_INFINITY, 0.0f, 10.0f) == 10.0f, "clampFloat +Inf -> max");
        check(Integer.valueOf(42).equals(ApiHardwareLogic.parseStrictInt(Long.valueOf(42L))), "parseStrictInt Long");
        check(Integer.valueOf(38000).equals(ApiHardwareLogic.parseStrictInt(" 38000 ")), "parseStrictInt String");
        check(ApiHardwareLogic.parseStrictInt(Double.valueOf(3.5)) == null, "parseStrictInt rejects fractional double");
        check(ApiHardwareLogic.parseStrictInt(Long.valueOf(3_000_000_000L)) == null, "parseStrictInt rejects int overflow");
        check(ApiHardwareLogic.parseStrictInt("abc") == null, "parseStrictInt rejects non-numeric string");

        /* 2. Location get/watch parameter parsing & provider resolution */
        ApiHardwareLogic.LocationGetParams defLoc = ApiHardwareLogic.parseLocationGetParams(Collections.emptyMap());
        check("auto".equals(defLoc.provider), "default location provider auto");
        check("once".equals(defLoc.request), "default location request once");
        check(defLoc.timeoutMs == 15000, "default location timeout 15000");

        ApiHardwareLogic.LocationGetParams customLoc = ApiHardwareLogic.parseLocationGetParams(
            mapOf("provider", " GPS ", "request", "LAST", "timeout_ms", Long.valueOf(50)));
        check("gps".equals(customLoc.provider), "normalized provider gps");
        check("last".equals(customLoc.request), "normalized request last");
        check(customLoc.timeoutMs == 1000, "timeout clamped to min 1000");

        ApiHardwareLogic.LocationGetParams hiLoc = ApiHardwareLogic.parseLocationGetParams(
            mapOf("provider", "network", "request", "updates", "timeout_ms", Long.valueOf(120000)));
        check("network".equals(hiLoc.provider), "provider network");
        check("updates".equals(hiLoc.request), "request updates");
        check(hiLoc.timeoutMs == 60000, "timeout clamped to max 60000");

        checkThrows(() -> ApiHardwareLogic.parseLocationGetParams(mapOf("provider", "fused")),
            "reject invalid location provider");
        checkThrows(() -> ApiHardwareLogic.parseLocationGetParams(mapOf("request", "stream")),
            "reject invalid location request");
        checkThrows(() -> ApiHardwareLogic.parseLocationGetParams(mapOf("timeout_ms", "notanumber")),
            "reject invalid timeout_ms");

        ApiHardwareLogic.LocationWatchParams defWatch = ApiHardwareLogic.parseLocationWatchParams(Collections.emptyMap());
        check("auto".equals(defWatch.provider), "default watch provider auto");
        check(defWatch.minTimeMs == 1000, "default watch min_time_ms 1000");
        check(defWatch.minDistanceM == 0.0f, "default watch min_distance_m 0");
        check(defWatch.count == 0, "default watch count unlimited (0)");

        ApiHardwareLogic.LocationWatchParams customWatch = ApiHardwareLogic.parseLocationWatchParams(
            mapOf("provider", "passive", "min_time_ms", Integer.valueOf(50), "min_distance_m", Double.valueOf(12.5), "count", Integer.valueOf(5)));
        check("passive".equals(customWatch.provider), "watch provider passive");
        check(customWatch.minTimeMs == 200, "watch min_time_ms clamped to 200");
        check(Math.abs(customWatch.minDistanceM - 12.5f) < 1e-4f, "watch min_distance_m 12.5");
        check(customWatch.count == 5, "watch count 5");

        ApiHardwareLogic.LocationWatchParams aliasWatch = ApiHardwareLogic.parseLocationWatchParams(
            mapOf("provider", "gps", "interval_ms", Integer.valueOf(2500), "limit", Integer.valueOf(3)));
        check(aliasWatch.minTimeMs == 2500, "watch interval_ms alias");
        check(aliasWatch.count == 3, "watch limit alias");

        checkThrows(() -> ApiHardwareLogic.parseLocationWatchParams(mapOf("min_distance_m", Double.valueOf(-1.0))),
            "reject negative min_distance_m");
        checkThrows(() -> ApiHardwareLogic.parseLocationWatchParams(mapOf("count", Integer.valueOf(-2))),
            "reject negative count");

        List<String> autoFine = ApiHardwareLogic.candidateLocationProviders("auto", true);
        check(autoFine.equals(Arrays.asList("gps", "network", "passive")), "auto fine includes gps");
        List<String> autoCoarse = ApiHardwareLogic.candidateLocationProviders("auto", false);
        check(autoCoarse.equals(Arrays.asList("network", "passive")), "auto coarse excludes gps");

        /* 3. Best location comparison & location JSON formatting */
        check(ApiHardwareLogic.isBetterLocation(300_000L, 50.0f, true, 100_000L, 5.0f, true),
            "significantly newer fix wins");
        check(!ApiHardwareLogic.isBetterLocation(100_000L, 5.0f, true, 300_000L, 50.0f, true),
            "significantly older fix loses");
        check(ApiHardwareLogic.isBetterLocation(100_000L, 5.0f, true, 110_000L, 25.0f, true),
            "more accurate recent fix wins");
        check(ApiHardwareLogic.computeElapsedMs(5_000_000_000L, 3_500_000_000L) == 1500L,
            "computeElapsedMs nanos to millis");
        check(ApiHardwareLogic.computeElapsedMs(1_000_000L, 2_000_000L) == 0L,
            "computeElapsedMs clamps negative to 0");

        Map<String, Object> locMap = ApiHardwareLogic.buildLocationMap(
            35.6895, 139.6917, 40.0, 8.5f, 3.2f, true, 180.0f, 1.5f, 250L, "gps");
        Map<String, Object> parsedLoc = ApiBridgeLogic.parseJsonObject(ApiBridgeLogic.toJson(locMap));
        check(Math.abs(ApiBridgeLogic.getJsonDouble(parsedLoc, "latitude", 0.0) - 35.6895) < 1e-6, "location latitude");
        check(Math.abs(ApiBridgeLogic.getJsonDouble(parsedLoc, "longitude", 0.0) - 139.6917) < 1e-6, "location longitude");
        check(Math.abs(ApiBridgeLogic.getJsonDouble(parsedLoc, "vertical_accuracy", 0.0) - 3.2) < 1e-3, "location vertical_accuracy");
        check(ApiBridgeLogic.getJsonLong(parsedLoc, "elapsedMs", -1L) == 250L, "location elapsedMs");
        check("gps".equals(ApiBridgeLogic.getJsonString(parsedLoc, "provider", "")), "location provider");

        /* 4. IPv4 formatting, SSID quote stripping, Wi-Fi channel width & JSON maps */
        check("192.168.1.42".equals(ApiHardwareLogic.formatIpv4LittleEndian((42 << 24) | (1 << 16) | (168 << 8) | 192)),
            "formatIpv4LittleEndian 192.168.1.42");
        check("0.0.0.0".equals(ApiHardwareLogic.formatIpv4LittleEndian(0)), "formatIpv4LittleEndian zero");
        check("255.255.255.255".equals(ApiHardwareLogic.formatIpv4LittleEndian(-1)), "formatIpv4LittleEndian all ones");

        check("HomeNet".equals(ApiHardwareLogic.stripSsidQuotes("\"HomeNet\"")), "strip surrounding quotes");
        check("<unknown ssid>".equals(ApiHardwareLogic.stripSsidQuotes("<unknown ssid>")), "preserve <unknown ssid>");
        check("".equals(ApiHardwareLogic.stripSsidQuotes(null)), "null SSID -> empty string");

        check(ApiHardwareLogic.wifiChannelBandwidthMhz(ApiHardwareLogic.WIFI_CHANNEL_WIDTH_20MHZ) == 20, "20MHz");
        check(ApiHardwareLogic.wifiChannelBandwidthMhz(ApiHardwareLogic.WIFI_CHANNEL_WIDTH_40MHZ) == 40, "40MHz");
        check(ApiHardwareLogic.wifiChannelBandwidthMhz(ApiHardwareLogic.WIFI_CHANNEL_WIDTH_80MHZ) == 80, "80MHz");
        check(ApiHardwareLogic.wifiChannelBandwidthMhz(ApiHardwareLogic.WIFI_CHANNEL_WIDTH_160MHZ) == 160, "160MHz");
        check(ApiHardwareLogic.wifiChannelBandwidthMhz(ApiHardwareLogic.WIFI_CHANNEL_WIDTH_80MHZ_PLUS_MHZ) == 160, "80+80MHz");
        check(ApiHardwareLogic.wifiChannelBandwidthMhz(ApiHardwareLogic.WIFI_CHANNEL_WIDTH_320MHZ) == 320, "320MHz");
        check(ApiHardwareLogic.wifiCenterFrequencyMhz(2412, ApiHardwareLogic.WIFI_CHANNEL_WIDTH_20MHZ, 0) == 2412,
            "20MHz center frequency uses primary");
        check(ApiHardwareLogic.wifiCenterFrequencyMhz(5180, ApiHardwareLogic.WIFI_CHANNEL_WIDTH_80MHZ, 5210) == 5210,
            "80MHz center frequency uses centerFreq0");

        Map<String, Object> wifiInfo = ApiHardwareLogic.buildWifiInfoMap(
            "aa:bb:cc:dd:ee:ff", 5180, "10.0.0.5", 866, "02:00:00:00:00:00",
            3, -55, "\"CorpWiFi\"", false, "COMPLETED", true);
        Map<String, Object> parsedWifi = ApiBridgeLogic.parseJsonObject(ApiBridgeLogic.toJson(wifiInfo));
        check("CorpWiFi".equals(ApiBridgeLogic.getJsonString(parsedWifi, "ssid", "")), "wifi.info ssid stripped");
        check("10.0.0.5".equals(ApiBridgeLogic.getJsonString(parsedWifi, "ip", "")), "wifi.info ip");
        check(ApiBridgeLogic.getJsonInt(parsedWifi, "frequency_mhz", 0) == 5180, "wifi.info frequency_mhz");
        check(ApiBridgeLogic.getJsonInt(parsedWifi, "link_speed_mbps", 0) == 866, "wifi.info link_speed_mbps");
        check(ApiBridgeLogic.getJsonBoolean(parsedWifi, "location_permission_granted", false), "wifi.info perm flag");

        Map<String, Object> scanItem = ApiHardwareLogic.buildWifiScanResultMap(
            "11:22:33:44:55:66", 5220, -61, "\"Cafe\"", 123456789L,
            ApiHardwareLogic.WIFI_CHANNEL_WIDTH_80MHZ, 5210);
        Map<String, Object> parsedScan = ApiBridgeLogic.parseJsonObject(ApiBridgeLogic.toJson(scanItem));
        check("Cafe".equals(ApiBridgeLogic.getJsonString(parsedScan, "ssid", "")), "wifi.scan ssid");
        check(ApiBridgeLogic.getJsonInt(parsedScan, "channel_bandwidth_mhz", 0) == 80, "wifi.scan bandwidth");
        check(ApiBridgeLogic.getJsonInt(parsedScan, "center_frequency_mhz", 0) == 5210, "wifi.scan center freq");

        /* JSON payload budget trimmer */
        List<Map<String, Object>> manyItems = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            manyItems.add(mapOf("bssid", "00:11:22:33:44:" + i, "ssid", "AP-" + i));
        }
        List<Map<String, Object>> trimmed = ApiHardwareLogic.trimEntriesToJsonBudget(manyItems, 50, 600);
        check(trimmed.size() > 0 && trimmed.size() < 50, "trimEntriesToJsonBudget enforces byte ceiling");

        /* 5. Camera params, default camera selection & JPEG size selection */
        ApiHardwareLogic.CameraPhotoParams defCam = ApiHardwareLogic.parseCameraPhotoParams(Collections.emptyMap());
        check(defCam.cameraId == null, "default camera_id null (resolved dynamically)");
        check(defCam.quality == 90, "default camera quality 90");
        check("off".equals(defCam.flash), "default camera flash off");
        check(defCam.timeoutMs == 15000, "default camera timeout 15000");

        ApiHardwareLogic.CameraPhotoParams customCam = ApiHardwareLogic.parseCameraPhotoParams(
            mapOf("camera_id", "1", "width", Integer.valueOf(1920), "height", Integer.valueOf(1080),
                "quality", Integer.valueOf(150), "flash", "AUTO", "timeout_ms", Integer.valueOf(500)));
        check("1".equals(customCam.cameraId), "camera_id 1");
        check(customCam.targetWidth == 1920 && customCam.targetHeight == 1080, "camera target 1920x1080");
        check(customCam.quality == 100, "quality clamped to 100");
        check("auto".equals(customCam.flash), "flash normalized to auto");
        check(customCam.timeoutMs == 2000, "camera timeout clamped to 2000");

        checkThrows(() -> ApiHardwareLogic.parseCameraPhotoParams(mapOf("flash", "torch")),
            "reject invalid flash mode");
        checkThrows(() -> ApiHardwareLogic.parseCameraPhotoParams(mapOf("width", Integer.valueOf(0))),
            "reject non-positive camera width");

        List<ApiHardwareLogic.Size2D> sizes = Arrays.asList(
            new ApiHardwareLogic.Size2D(640, 480),
            new ApiHardwareLogic.Size2D(1280, 720),
            new ApiHardwareLogic.Size2D(1920, 1080),
            new ApiHardwareLogic.Size2D(4000, 3000),
            new ApiHardwareLogic.Size2D(8000, 6000));
        check(new ApiHardwareLogic.Size2D(4000, 3000).equals(ApiHardwareLogic.selectJpegSize(sizes, 0, 0)),
            "auto size picks largest <= 12.6MP (skips 48MP)");
        check(new ApiHardwareLogic.Size2D(8000, 6000).equals(ApiHardwareLogic.selectJpegSize(sizes, 8000, 6000)),
            "explicit 48MP target selects exact 8000x6000");
        check(new ApiHardwareLogic.Size2D(1920, 1080).equals(ApiHardwareLogic.selectJpegSize(sizes, 1900, 1050)),
            "closest target selects 1920x1080");
        check(new ApiHardwareLogic.Size2D(1280, 720).equals(ApiHardwareLogic.selectJpegSize(sizes, 1280, 0)),
            "width-only target selects 1280x720");
        check(new ApiHardwareLogic.Size2D(640, 480).equals(ApiHardwareLogic.selectJpegSize(sizes, 0, 480)),
            "height-only target selects 640x480");
        check(new ApiHardwareLogic.Size2D(8000, 6000).equals(
            ApiHardwareLogic.selectJpegSize(Collections.singletonList(new ApiHardwareLogic.Size2D(8000, 6000)), 0, 0)),
            "fallback to smallest over-cap size when all exceed cap");
        check(ApiHardwareLogic.selectJpegSize(Collections.emptyList(), 0, 0) == null, "empty sizes -> null");

        Map<String, Integer> facingMap = new LinkedHashMap<>();
        facingMap.put("0", Integer.valueOf(ApiHardwareLogic.LENS_FACING_FRONT));
        facingMap.put("1", Integer.valueOf(ApiHardwareLogic.LENS_FACING_BACK));
        check("1".equals(ApiHardwareLogic.selectDefaultCameraId(Arrays.asList("0", "1"), facingMap)),
            "default camera prefers back camera over front camera 0");
        facingMap.put("0", Integer.valueOf(ApiHardwareLogic.LENS_FACING_BACK));
        check("0".equals(ApiHardwareLogic.selectDefaultCameraId(Arrays.asList("0", "1"), facingMap)),
            "default camera prefers back camera 0");
        check("front".equals(ApiHardwareLogic.cameraFacingName(Integer.valueOf(0))), "facing 0 -> front");
        check("back".equals(ApiHardwareLogic.cameraFacingName(Integer.valueOf(1))), "facing 1 -> back");
        check("external".equals(ApiHardwareLogic.cameraFacingName(Integer.valueOf(2))), "facing 2 -> external");
        check("CONTROL_AE_MODE_ON_AUTO_FLASH".equals(ApiHardwareLogic.aeModeName(2)), "aeModeName 2");
        check("backward_compatible".equals(ApiHardwareLogic.cameraCapabilityName(0)), "cameraCapabilityName 0");

        Map<String, Object> photoMeta = ApiHardwareLogic.buildCameraPhotoResultMap("0", 1920, 1080, 245760L);
        Map<String, Object> parsedPhoto = ApiBridgeLogic.parseJsonObject(ApiBridgeLogic.toJson(photoMeta));
        check("image/jpeg".equals(ApiBridgeLogic.getJsonString(parsedPhoto, "mime", "")), "camera.photo mime");
        check(ApiBridgeLogic.getJsonLong(parsedPhoto, "bytes", 0L) == 245760L, "camera.photo bytes");

        /* 6. Bluetooth & NFC helpers */
        check("on".equals(ApiHardwareLogic.bluetoothAdapterStateName(ApiHardwareLogic.BT_STATE_ON)), "bt state on");
        check("off".equals(ApiHardwareLogic.bluetoothAdapterStateName(ApiHardwareLogic.BT_STATE_OFF)), "bt state off");
        check(ApiHardwareLogic.parseBtScanDurationMs(Collections.emptyMap()) == 5000, "bt.scan default 5000ms");
        check(ApiHardwareLogic.parseBtScanDurationMs(mapOf("duration_ms", Integer.valueOf(100))) == 1000, "bt.scan min 1000ms");
        check(ApiHardwareLogic.parseBtScanDurationMs(mapOf("duration_ms", Integer.valueOf(99999))) == 30000, "bt.scan max 30000ms");
        check(ApiHardwareLogic.parseBtScanDurationMs(mapOf("timeout_ms", Integer.valueOf(7500))) == 7500, "bt.scan timeout_ms alias");

        Map<String, Object> btDev = ApiHardwareLogic.buildBtScanDeviceMap("AA:BB:CC:DD:EE:FF", "SensorTag", -67, true, Integer.valueOf(-4));
        Map<String, Object> parsedBt = ApiBridgeLogic.parseJsonObject(ApiBridgeLogic.toJson(btDev));
        check("AA:BB:CC:DD:EE:FF".equals(ApiBridgeLogic.getJsonString(parsedBt, "address", "")), "bt address");
        check("SensorTag".equals(ApiBridgeLogic.getJsonString(parsedBt, "name", "")), "bt name");
        check(ApiBridgeLogic.getJsonInt(parsedBt, "rssi", 0) == -67, "bt rssi");
        check(ApiBridgeLogic.getJsonBoolean(parsedBt, "connectable", false), "bt connectable");
        check(ApiBridgeLogic.getJsonInt(parsedBt, "tx_power", 0) == -4, "bt tx_power");

        Map<String, Object> nfc = ApiHardwareLogic.buildNfcStatusMap(true, true, true, false);
        Map<String, Object> parsedNfc = ApiBridgeLogic.parseJsonObject(ApiBridgeLogic.toJson(nfc));
        check(ApiBridgeLogic.getJsonBoolean(parsedNfc, "supported", false), "nfc supported");
        check(ApiBridgeLogic.getJsonBoolean(parsedNfc, "enabled", false), "nfc enabled");
        check(ApiBridgeLogic.getJsonBoolean(parsedNfc, "secure_nfc_supported", false), "nfc secure supported");
        check(!ApiBridgeLogic.getJsonBoolean(parsedNfc, "secure_nfc_enabled", true), "nfc secure disabled");

        /* 7. IR pattern parsing & carrier frequency validation */
        int[] fromCsv = ApiHardwareLogic.parseIrPattern("9000, 4500, 560, 560");
        check(Arrays.equals(fromCsv, new int[] {9000, 4500, 560, 560}), "parseIrPattern CSV");
        int[] fromList = ApiHardwareLogic.parseIrPattern(Arrays.asList(Long.valueOf(3000L), Integer.valueOf(1500)));
        check(Arrays.equals(fromList, new int[] {3000, 1500}), "parseIrPattern List");

        checkThrows(() -> ApiHardwareLogic.parseIrPattern(""), "reject empty IR CSV");
        checkThrows(() -> ApiHardwareLogic.parseIrPattern(Collections.emptyList()), "reject empty IR list");
        checkThrows(() -> ApiHardwareLogic.parseIrPattern("9000,0,560"), "reject zero IR pulse");
        checkThrows(() -> ApiHardwareLogic.parseIrPattern("9000,-100"), "reject negative IR pulse");
        checkThrows(() -> ApiHardwareLogic.parseIrPattern("1500000,1500000"), "reject total > 2s IR burst");

        List<ApiHardwareLogic.IrFrequencyRange> ranges = Arrays.asList(
            new ApiHardwareLogic.IrFrequencyRange(30000, 60000));
        check(ApiHardwareLogic.isFrequencyInRanges(38000, ranges), "38kHz inside 30-60kHz");
        check(!ApiHardwareLogic.isFrequencyInRanges(20000, ranges), "20kHz outside 30-60kHz");

        ApiHardwareLogic.IrTransmitParams irParams = ApiHardwareLogic.validateIrTransmitArgs(
            mapOf("frequency", Integer.valueOf(38000), "pattern", "9000,4500,560,1690"), ranges);
        check(irParams.frequency == 38000, "validated IR frequency");
        check(irParams.pattern.length == 4 && irParams.totalDurationUs == 15750L, "validated IR duration");

        checkThrows(() -> ApiHardwareLogic.validateIrTransmitArgs(
            mapOf("frequency", Integer.valueOf(20000), "pattern", "9000,4500"), ranges),
            "reject out-of-range IR carrier frequency");
        checkThrows(() -> ApiHardwareLogic.validateIrTransmitArgs(
            mapOf("pattern", "9000,4500"), ranges),
            "reject missing IR frequency");

        System.out.println("ApiHardwareLogicTest PASSED (" + passed + " assertions)");
    }
}
