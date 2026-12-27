package today.honkai.oronix.apibridge;

/**
 * Handler for one or more canonical v1 API methods inside {@code today.honkai.oronix.api}.
 *
 * Implementations run on a bounded worker executor (never on the Binder thread and never
 * holding {@link ApiBridgeHub}'s leaf lock). Handlers must eventually complete {@code ctx}
 * via {@link ApiCallContext#succeedData}, {@link ApiCallContext#succeedJson}, or
 * {@link ApiCallContext#fail}, unless {@code ctx.isCancelled()} becomes true.
 */
public interface ApiHandler {
    void handle(ApiCallContext ctx);
}
