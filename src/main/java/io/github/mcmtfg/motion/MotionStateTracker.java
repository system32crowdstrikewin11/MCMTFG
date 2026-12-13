package io.github.mcmtfg.motion;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3d;

/**
 * Tracks per-frame camera matrices (for exact static-world depth reprojection)
 * and moving entity world-space velocity boxes (for low-overhead mob MVs).
 * Designed for zero per-frame heap allocations on the render thread.
 */
public final class MotionStateTracker {
    public static final int MAX_GPU_ENTITY_MVS = 64;
    public static final int FLOATS_PER_ENTITY_MV = 8; // cx, cy, cz, radius, vx, vy, vz, flags
    private static final double MAX_ENTITY_DIST_SQ = 48.0 * 48.0;
    private static final double MIN_MOVE_SQ = 1.0e-6;
    private static final double CAMERA_CUT_DIST_SQ = 16.0 * 16.0;

    public static final class EntityTrack {
        public double prevX, prevY, prevZ;
        public double currX, currY, currZ;
        public float vx, vy, vz;
        public float radius;
        public float distSq;
        public long lastFrame;
        public boolean moved;
    }

    private final Matrix4f prevViewProj = new Matrix4f();
    private final Matrix4f currViewProj = new Matrix4f();
    private final Matrix4f invCurrViewProj = new Matrix4f();
    private final Matrix4f reprojMatrix = new Matrix4f();
    private final Matrix4f tmpMat = new Matrix4f();

    private final Vector3d prevCamPos = new Vector3d();
    private final Vector3d currCamPos = new Vector3d();

    private final Int2ObjectOpenHashMap<EntityTrack> entityTracks = new Int2ObjectOpenHashMap<>(256);
    private final IntArrayList pruneIds = new IntArrayList(64);
    private final EntityTrack[] topMoving = new EntityTrack[MAX_GPU_ENTITY_MVS];
    private final float[] packedEntityBuffer = new float[MAX_GPU_ENTITY_MVS * FLOATS_PER_ENTITY_MV];

    private long frameIndex = 0L;
    private boolean hasHistory = false;
    private boolean cameraCutThisFrame = true;
    private int activeMovingCount = 0;

    private static final MotionStateTracker INSTANCE = new MotionStateTracker();

    private MotionStateTracker() {}

    public static MotionStateTracker get() {
        return INSTANCE;
    }

    public void resetHistory() {
        hasHistory = false;
        cameraCutThisFrame = true;
        activeMovingCount = 0;
        entityTracks.clear();
    }

    /**
     * Call once per rendered world frame with the current camera position and matrices.
     * Matrices should be camera-relative (standard Minecraft View * Projection).
     */
    public void beginFrame(double camX, double camY, double camZ, Matrix4fc viewMat, Matrix4fc projMat) {
        frameIndex++;
        if (hasHistory) {
            prevCamPos.set(currCamPos);
            prevViewProj.set(currViewProj);
        } else {
            prevCamPos.set(camX, camY, camZ);
        }

        currCamPos.set(camX, camY, camZ);
        projMat.mul(viewMat, currViewProj);
        currViewProj.invert(invCurrViewProj);

        double dx = currCamPos.x - prevCamPos.x;
        double dy = currCamPos.y - prevCamPos.y;
        double dz = currCamPos.z - prevCamPos.z;
        double camDeltaSq = dx * dx + dy * dy + dz * dz;

        cameraCutThisFrame = !hasHistory || camDeltaSq > CAMERA_CUT_DIST_SQ;

        if (!cameraCutThisFrame) {
            // Reproject current camera-relative clip space -> previous camera-relative clip space:
            // prevClip = prevViewProj * T(currCam - prevCam) * invCurrViewProj * currClip
            tmpMat.identity().translate((float) dx, (float) dy, (float) dz);
            prevViewProj.mul(tmpMat, reprojMatrix);
            reprojMatrix.mul(invCurrViewProj);
        } else {
            reprojMatrix.identity();
        }

        hasHistory = true;
        activeMovingCount = 0;
    }

    /**
     * Record a rendered entity/mob position (world coordinates) for this frame.
     */
    public void trackEntity(int entityId, double worldX, double worldY, double worldZ, float boundingRadius) {
        double dx = worldX - currCamPos.x;
        double dy = worldY - currCamPos.y;
        double dz = worldZ - currCamPos.z;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq > MAX_ENTITY_DIST_SQ) return;

        EntityTrack tr = entityTracks.get(entityId);
        if (tr == null) {
            tr = new EntityTrack();
            tr.prevX = tr.currX = worldX;
            tr.prevY = tr.currY = worldY;
            tr.prevZ = tr.currZ = worldZ;
            tr.radius = Math.max(0.35f, boundingRadius);
            tr.distSq = (float) distSq;
            tr.lastFrame = frameIndex;
            tr.moved = false;
            entityTracks.put(entityId, tr);
            return;
        }

        if (tr.lastFrame == frameIndex) return;

        if (tr.lastFrame == frameIndex - 1L && !cameraCutThisFrame) {
            tr.prevX = tr.currX;
            tr.prevY = tr.currY;
            tr.prevZ = tr.currZ;
            tr.currX = worldX;
            tr.currY = worldY;
            tr.currZ = worldZ;

            double mvX = tr.currX - tr.prevX;
            double mvY = tr.currY - tr.prevY;
            double mvZ = tr.currZ - tr.prevZ;
            double mvSq = mvX * mvX + mvY * mvY + mvZ * mvZ;
            tr.moved = mvSq > MIN_MOVE_SQ && mvSq < 64.0;
            tr.vx = tr.moved ? (float) mvX : 0.0f;
            tr.vy = tr.moved ? (float) mvY : 0.0f;
            tr.vz = tr.moved ? (float) mvZ : 0.0f;
        } else {
            tr.prevX = tr.currX = worldX;
            tr.prevY = tr.currY = worldY;
            tr.prevZ = tr.currZ = worldZ;
            tr.vx = tr.vy = tr.vz = 0.0f;
            tr.moved = false;
        }
        tr.radius = Math.max(0.35f, boundingRadius);
        tr.distSq = (float) distSq;
        tr.lastFrame = frameIndex;
    }

    /**
     * Packs up to MAX_GPU_ENTITY_MVS closest moving entities into camera-relative float buffer
     * and prunes stale entries. Returns the packed entity count.
     */
    public int finishFrameAndPackEntities() {
        activeMovingCount = 0;
        pruneIds.clear();

        for (var entry : entityTracks.int2ObjectEntrySet()) {
            EntityTrack tr = entry.getValue();
            if (frameIndex - tr.lastFrame > 4L) {
                pruneIds.add(entry.getIntKey());
                continue;
            }
            if (tr.lastFrame != frameIndex || !tr.moved) continue;

            if (activeMovingCount < MAX_GPU_ENTITY_MVS) {
                topMoving[activeMovingCount++] = tr;
            } else {
                int farthestIdx = 0;
                float farthestDist = topMoving[0].distSq;
                for (int i = 1; i < MAX_GPU_ENTITY_MVS; i++) {
                    if (topMoving[i].distSq > farthestDist) {
                        farthestDist = topMoving[i].distSq;
                        farthestIdx = i;
                    }
                }
                if (tr.distSq < farthestDist) {
                    topMoving[farthestIdx] = tr;
                }
            }
        }

        for (int i = 0; i < pruneIds.size(); i++) {
            entityTracks.remove(pruneIds.getInt(i));
        }

        for (int i = 0; i < activeMovingCount; i++) {
            EntityTrack tr = topMoving[i];
            int base = i * FLOATS_PER_ENTITY_MV;
            packedEntityBuffer[base + 0] = (float) (tr.currX - currCamPos.x);
            packedEntityBuffer[base + 1] = (float) (tr.currY - currCamPos.y);
            packedEntityBuffer[base + 2] = (float) (tr.currZ - currCamPos.z);
            packedEntityBuffer[base + 3] = tr.radius;
            packedEntityBuffer[base + 4] = tr.vx;
            packedEntityBuffer[base + 5] = tr.vy;
            packedEntityBuffer[base + 6] = tr.vz;
            packedEntityBuffer[base + 7] = 1.0f;
        }
        return activeMovingCount;
    }

    public Matrix4fc getReprojMatrix() { return reprojMatrix; }
    public Matrix4fc getCurrViewProj() { return currViewProj; }
    public Matrix4fc getInvCurrViewProj() { return invCurrViewProj; }
    public Vector3d getCurrCamPos() { return currCamPos; }
    public boolean isCameraCut() { return cameraCutThisFrame; }
    public int getActiveMovingCount() { return activeMovingCount; }
    public float[] getPackedEntityBuffer() { return packedEntityBuffer; }
}
