package dev.holodori.trackpad;

interface TouchTransport {
    interface Listener {
        void onConnectionChanged(boolean connected, String message);
        void onHostLaneCountChanged(int laneCount);
    }

    boolean open();
    boolean isRunning();
    default boolean shouldReconnect() {
        return true;
    }
    void offerFrame(
            int action,
            int actionPointerId,
            boolean locked,
            long eventNanos,
            long callbackNanos,
            boolean historical,
            int contactCount,
            int[] pointerIds,
            float[] x,
            float[] y,
            float[] pressure,
            float[] touchMajor,
            boolean[] touching,
            // True when the caller will offer another sample of the same
            // MotionEvent immediately; the last sample is always false.
            boolean moreFollow
    );
    /**
     * Enqueues all already-delivered chronological samples of one locked
     * {@code ACTION_MOVE} event (historical followed by current). Contact arrays
     * are flat-packed as {@code sampleIndex * contactCount + contactIndex}, and
     * every listed contact is touching.
     */
    void offerMoveBatch(
            int sampleCount,
            long[] eventNanos,
            long callbackNanos,
            int contactCount,
            int[] pointerIds,
            float[] x,
            float[] y,
            float[] pressure,
            float[] touchMajor
    );
    void close();
}
