package io.github.mcmtfg.motion;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3d;

/**
 * Tracks per-frame camera reprojection matrices and moving entity/mob velocities.
 * Uses fixed-size ping-pong buffers (zero per-frame heap allocations on the render thread).
 */
public final class MotionStateTracker {
    public static final int MAX_GPU_ENTITY_MVS = 64;
    public static final int FLOATS_PER_ENTITY_MV = 8; // cx, cy, cz, radius, vx, vy, vz, flags
    private static final double MAX_ENTITY_DIST_SQ = 48.0 * 48.0;
    private static final double MAX_MATCH_STEP_SQ = 4.0;   // <= 2.0 blocks/frame
    private static final double MIN_MOVE_SQ = 1.0e-6;
    private static final double CAMERA_CUT_DIST_SQ = 16.0 * 16.0;

    private static final class SpatialSlot {
        int typeHash;
        double x, y, z;
        float radius;
        float distSq;
        boolean matched;
    }

    private final Matrix4f prevViewProj = new Matrix4f();
    private final Matrix4f currViewProj = new Matrix4f();
    private final Matrix4f invCurrViewProj = new Matrix4f();
    private final Matrix4f reprojMatrix = new Matrix4f();
    private final Matrix4f tmpMat = new Matrix4f();

    private final Vector3d prevCamPos = new Vector3d();
    private final Vector3d currCamPos = new Vector3d();

    private SpatialSlot[] prevSlots = new SpatialSlot[MAX_GPU_ENTITY_MVS];
    private SpatialSlot[] currSlots = new SpatialSlot[MAX_GPU_ENTITY_MVS];
    private int prevCount = 0;
    private int currCount = 0;

    private final float[] packedEntityBuffer = new float[MAX_GPU_ENTITY_MVS * FLOATS_PER_ENTITY_MV];

    private long frameIndex = 0L;
    private boolean hasHistory = false;
    private boolean cameraCutThisFrame = true;
    private volatile int activeMovingCount = 0;
    private volatile int trackedVisibleCount = 0;

    private static final MotionStateTracker INSTANCE = new MotionStateTracker();

    private MotionStateTracker() {
        for (int i = 0; i < MAX_GPU_ENTITY_MVS; i++) {
            prevSlots[i] = new SpatialSlot();
            currSlots[i] = new SpatialSlot();
        }
    }

    public static MotionStateTracker get() {
        return INSTANCE;
    }

    public void resetHistory() {
        hasHistory = false;
        cameraCutThisFrame = true;
        prevCount = 0;
        currCount = 0;
        activeMovingCount = 0;
        trackedVisibleCount = 0;
    }

    public void beginFrame(double camX, double camY, double camZ, Matrix4fc viewRotMat, Matrix4fc projMat) {
        frameIndex++;
        if (hasHistory) {
            prevCamPos.set(currCamPos);
            prevViewProj.set(currViewProj);
        } else {
            prevCamPos.set(camX, camY, camZ);
        }

        currCamPos.set(camX, camY, camZ);
        projMat.mul(viewRotMat, currViewProj);
        currViewProj.invert(invCurrViewProj);

        double dx = currCamPos.x - prevCamPos.x;
        double dy = currCamPos.y - prevCamPos.y;
        double dz = currCamPos.z - prevCamPos.z;
        double camDeltaSq = dx * dx + dy * dy + dz * dz;

        cameraCutThisFrame = !hasHistory || camDeltaSq > CAMERA_CUT_DIST_SQ;

        if (!cameraCutThisFrame) {
            tmpMat.identity().translate((float) dx, (float) dy, (float) dz);
            prevViewProj.mul(tmpMat, reprojMatrix);
            reprojMatrix.mul(invCurrViewProj);
        } else {
            reprojMatrix.identity();
            prevCount = 0;
        }

        hasHistory = true;
        currCount = 0;
    }

    public void trackEntitySpatial(int typeHash, double worldX, double worldY, double worldZ, float radius, float distSq) {
        if (distSq > MAX_ENTITY_DIST_SQ) return;

        SpatialSlot target;
        if (currCount < MAX_GPU_ENTITY_MVS) {
            target = currSlots[currCount++];
        } else {
            int farthestIdx = 0;
            float farthestDist = currSlots[0].distSq;
            for (int i = 1; i < MAX_GPU_ENTITY_MVS; i++) {
                if (currSlots[i].distSq > farthestDist) {
                    farthestDist = currSlots[i].distSq;
                    farthestIdx = i;
                }
            }
            if (distSq >= farthestDist) return;
            target = currSlots[farthestIdx];
        }

        target.typeHash = typeHash;
        target.x = worldX;
        target.y = worldY;
        target.z = worldZ;
        target.radius = Math.max(0.35f, radius);
        target.distSq = distSq;
        target.matched = false;
    }

    public int finishFrameAndPackEntities() {
        int moving = 0;
        if (!cameraCutThisFrame && prevCount > 0 && currCount > 0) {
            for (int p = 0; p < prevCount; p++) {
                prevSlots[p].matched = false;
            }
            for (int c = 0; c < currCount; c++) {
                SpatialSlot cs = currSlots[c];
                int bestPrev = -1;
                double bestSq = MAX_MATCH_STEP_SQ;

                for (int p = 0; p < prevCount; p++) {
                    SpatialSlot ps = prevSlots[p];
                    if (ps.matched || ps.typeHash != cs.typeHash) continue;
                    double dx = cs.x - ps.x;
                    double dy = cs.y - ps.y;
                    double dz = cs.z - ps.z;
                    double d2 = dx * dx + dy * dy + dz * dz;
                    if (d2 < bestSq) {
                        bestSq = d2;
                        bestPrev = p;
                    }
                }

                if (bestPrev >= 0) {
                    SpatialSlot ps = prevSlots[bestPrev];
                    ps.matched = true;
                    if (bestSq > MIN_MOVE_SQ) {
                        int base = moving * FLOATS_PER_ENTITY_MV;
                        packedEntityBuffer[base + 0] = (float) (cs.x - currCamPos.x);
                        packedEntityBuffer[base + 1] = (float) (cs.y - currCamPos.y);
                        packedEntityBuffer[base + 2] = (float) (cs.z - currCamPos.z);
                        packedEntityBuffer[base + 3] = cs.radius;
                        packedEntityBuffer[base + 4] = (float) (cs.x - ps.x);
                        packedEntityBuffer[base + 5] = (float) (cs.y - ps.y);
                        packedEntityBuffer[base + 6] = (float) (cs.z - ps.z);
                        packedEntityBuffer[base + 7] = 1.0f;
                        moving++;
                    }
                }
            }
        }

        trackedVisibleCount = currCount;
        activeMovingCount = moving;

        SpatialSlot[] tmp = prevSlots;
        prevSlots = currSlots;
        currSlots = tmp;
        prevCount = currCount;
        currCount = 0;
        return moving;
    }

    public Matrix4fc getReprojMatrix()       { return reprojMatrix; }
    public Matrix4fc getCurrViewProj()       { return currViewProj; }
    public Matrix4fc getInvCurrViewProj()    { return invCurrViewProj; }
    public Vector3d getCurrCamPos()          { return currCamPos; }
    public boolean isCameraCut()             { return cameraCutThisFrame; }
    public long getFrameIndex()              { return frameIndex; }
    public int getActiveMovingCount()        { return activeMovingCount; }
    public int getTrackedVisibleCount()      { return trackedVisibleCount; }
    public float[] getPackedEntityBuffer()   { return packedEntityBuffer; }
}
