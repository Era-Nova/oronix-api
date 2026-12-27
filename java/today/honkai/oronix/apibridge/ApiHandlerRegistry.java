package today.honkai.oronix.apibridge;

import java.util.List;

/**
 * Modular registration sink populated by domain handler suites during {@link ApiBridgeHub}
 * initialization.
 */
public interface ApiHandlerRegistry {
    /**
     * Registers a handler for a canonical method name.
     *
     * @param method canonical method name (e.g., {@code "device.battery"})
     * @param domain domain ID ({@link today.honkai.oronix.api.ApiBridgeLogic#DOMAIN_DEVICE} etc.)
     * @param streaming whether this method may emit streaming {@code EVENT_DATA} packets
     * @param requiredPermissions Android runtime permissions required (empty list if none)
     * @param handler implementation
     */
    void register(
        String method,
        int domain,
        boolean streaming,
        List<String> requiredPermissions,
        ApiHandler handler);
}
