package io.github.mcmtfg.mixin;

import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import io.github.mcmtfg.config.McmtfgConfig;
import io.github.mcmtfg.motion.MotionStateTracker;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
    @Shadow
    @Final
    private LevelRenderState levelRenderState;

    @Inject(method = "render", at = @At("HEAD"))
    private void mcmtfg$captureMotionState(
        GraphicsResourceAllocator allocator,
        boolean renderBlockOutline,
        CameraRenderState cameraRenderState,
        GpuBufferSlice fogBuffer,
        boolean renderSectionBorders,
        CallbackInfo ci
    ) {
        if (cameraRenderState == null || !cameraRenderState.initialized
            || cameraRenderState.pos == null
            || cameraRenderState.viewRotationMatrix == null
            || cameraRenderState.projectionMatrix == null) {
            return;
        }

        MotionStateTracker tracker = MotionStateTracker.get();
        tracker.beginFrame(
            cameraRenderState.pos.x,
            cameraRenderState.pos.y,
            cameraRenderState.pos.z,
            cameraRenderState.viewRotationMatrix,
            cameraRenderState.projectionMatrix
        );

        if (McmtfgConfig.get().mobMotionVectors && this.levelRenderState != null) {
            List<EntityRenderState> entities = this.levelRenderState.entityRenderStates;
            if (entities != null) {
                int n = entities.size();
                for (int i = 0; i < n; i++) {
                    EntityRenderState ers = entities.get(i);
                    if (ers == null || ers.isInvisible || ers.distanceToCameraSq > 48.0 * 48.0) continue;
                    float radius = 0.5f * Math.max(ers.boundingBoxWidth, ers.boundingBoxHeight);
                    int typeHash = ers.entityType != null ? System.identityHashCode(ers.entityType) : 0;
                    tracker.trackEntitySpatial(
                        typeHash,
                        ers.x,
                        ers.y + ers.boundingBoxHeight * 0.5,
                        ers.z,
                        radius,
                        (float) ers.distanceToCameraSq
                    );
                }
            }
        }

        tracker.finishFrameAndPackEntities();
    }
}
