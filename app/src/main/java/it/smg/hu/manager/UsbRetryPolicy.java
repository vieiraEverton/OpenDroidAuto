package it.smg.hu.manager;

/** Bounded timings for legacy USB negotiation and AOAP re-enumeration. */
final class UsbRetryPolicy {
    static final int NEGOTIATION_ATTEMPTS = 3;
    static final int REENUMERATION_ATTEMPTS = 9;

    /**
     * Delays (from finishSession(), not cumulative) for post-session rescans
     * after reset-driven USB teardown. Stretches recovery to 15s for slower
     * wireless dongles / head-unit re-enumeration while remaining bounded;
     * pending callbacks are cancelled as soon as a device reattaches.
     */
    static final long[] FINISH_SESSION_RESCAN_DELAYS_MS = {750L, 1600L, 3200L, 6000L, 10000L, 15000L};

    private UsbRetryPolicy() {}

    static long negotiationDelayMs(int failedAttempt) {
        return failedAttempt <= 0 ? 250L : 600L;
    }

    static long reenumerationDelayMs(int scanAttempt) {
        return 350L + Math.min(Math.max(scanAttempt, 0) * 250L, 1000L);
    }
}
