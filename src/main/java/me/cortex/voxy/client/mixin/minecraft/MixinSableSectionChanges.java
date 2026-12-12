package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.compat.sable.SableSectionChanges;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelChunkSection.class)
public abstract class MixinSableSectionChanges implements SableSectionChanges {
    // Only sections sampled by the client baker ever get a token. No global map or world references.
    @Unique private Object voxy$sableRevision;

    @Override
    public Object voxy$sableRevision() {
        if (this.voxy$sableRevision == null) this.voxy$sableRevision = new Object();
        return this.voxy$sableRevision;
    }

    @Inject(method = "setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;", at = @At("RETURN"))
    private void voxy$changed(int x, int y, int z, BlockState state, boolean locked, CallbackInfoReturnable<BlockState> cir) {
        if (this.voxy$sableRevision != null && cir.getReturnValue() != state) this.voxy$sableRevision = null;
    }

    @Inject(method = "read", at = @At("RETURN"))
    private void voxy$replaced(FriendlyByteBuf buffer, CallbackInfo ci) {
        this.voxy$sableRevision = null;
    }
}
