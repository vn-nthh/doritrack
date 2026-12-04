package dev.holodori.trackpad;

/** Stateless physical-to-logical X transform shared by pairing and gameplay. */
final class ThumbTransform {
    static final float DEFAULT_GAP = 0.14f;
    static final float MIN_GAP = 0.04f;
    static final float MAX_GAP = 0.30f;

    private ThumbTransform() {
    }

    static float clampGap(float gap) {
        return Math.max(MIN_GAP, Math.min(MAX_GAP, gap));
    }

    static float leftEnd(float gap) {
        return 0.5f - clampGap(gap) / 2f;
    }

    static float rightStart(float gap) {
        return 0.5f + clampGap(gap) / 2f;
    }

    static boolean isInGap(float physicalX, float gap) {
        return physicalX > leftEnd(gap) && physicalX < rightStart(gap);
    }

    /** Half-width of the logical span the physical gap is compressed into. */
    static final float BRIDGE_HALF_SPAN = 0.001f;

    /**
     * Maps a pointer that already owns a cluster. Each piece is linear and the
     * whole map is continuous and strictly increasing, so a lane-3 to lane-4
     * crossing cannot disappear even when Android reports only the far side
     * of the gap. The gap is compressed into a narrow logical span centered
     * on 0.5, so the 3/4 boundary sits at the physical gap midpoint and both
     * slide directions switch lanes at the same place.
     */
    static float mapCapturedX(float physicalX, float gap) {
        float left = leftEnd(gap);
        float right = rightStart(gap);
        float bridgeLeft = 0.5f - BRIDGE_HALF_SPAN;
        float bridgeRight = 0.5f + BRIDGE_HALF_SPAN;
        if (physicalX <= left) return physicalX * bridgeLeft / left;
        if (physicalX >= right) {
            return bridgeRight + (physicalX - right) * (1f - bridgeRight) / (1f - right);
        }
        return bridgeLeft + (physicalX - left) * (bridgeRight - bridgeLeft) / (right - left);
    }

    static int laneAtPhysicalX(float physicalX, float gap) {
        if (isInGap(physicalX, gap)) return 0;
        float left = leftEnd(gap);
        float right = rightStart(gap);
        if (physicalX <= left) {
            float fraction = Math.max(0f, Math.min(0.999999f, physicalX / left));
            return (int) (fraction * 3f) + 1;
        }
        float fraction = Math.max(
                0f,
                Math.min(0.999999f, (physicalX - right) / (1f - right))
        );
        return (int) (fraction * 3f) + 4;
    }
}
