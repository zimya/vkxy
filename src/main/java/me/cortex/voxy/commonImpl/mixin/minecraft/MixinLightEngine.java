package me.cortex.voxy.commonImpl.mixin.minecraft;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(LightEngine.class)
public abstract class MixinLightEngine {
    private static final int MIN_PACKED_Y = -(1 << (BlockPos.PACKED_Y_LENGTH - 1));
    private static final int MAX_PACKED_Y = (1 << (BlockPos.PACKED_Y_LENGTH - 1)) - 1;

    // BlockPos.asLong() encodes Y in 12 signed bits [-2048, 2047].
    // Queries outside that range wrap around into underground sections and return 0 sky light.
    @Redirect(
        method = "getLightValue",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/core/BlockPos;asLong()J")
    )
    private long voxy$clampPackedLightQueryY(BlockPos pos) {
        int y = pos.getY();
        if (y < MIN_PACKED_Y || y > MAX_PACKED_Y) {
            return BlockPos.asLong(pos.getX(), Math.clamp(y, MIN_PACKED_Y, MAX_PACKED_Y), pos.getZ());
        }
        return pos.asLong();
    }
}
