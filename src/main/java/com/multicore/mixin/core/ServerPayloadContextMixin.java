package com.multicore.mixin.core;

import com.multicore.MultiCore;
import com.multicore.core.PlayerThreads;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.network.protocol.common.ServerCommonPacketListener;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.network.handling.ServerPayloadContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * A mod payload's main-thread work must not overtake world packets the same player sent before it (see
 * {@link PlayerThreads#queueAfterWorldPackets}).
 */
@Mixin(value = ServerPayloadContext.class, remap = false)
public abstract class ServerPayloadContextMixin {
    @Shadow
    @Final
    private ServerCommonPacketListener listener;

    @Shadow
    @Final
    private ResourceLocation payloadId;

    @Inject(method = "enqueueWork(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;", at = @At("HEAD"), cancellable = true)
    private void multicore$keepOrderRunnable(Runnable task, CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        if (this.listener.getMainThreadEventLoop().isSameThread()) return;
        CompletableFuture<Void> future = new CompletableFuture<>();
        ResourceLocation id = this.payloadId;
        if (PlayerThreads.queueAfterWorldPackets(this.listener, () -> {
            try {
                task.run();
                future.complete(null);
            } catch (Throwable t) {
                MultiCore.LOGGER.error("[MultiCore] Failed to process a payload {}", id, t);
                future.completeExceptionally(t);
            }
        })) {
            cir.setReturnValue(future);
        }
    }

    @Inject(method = "enqueueWork(Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;", at = @At("HEAD"), cancellable = true)
    private <T> void multicore$keepOrderSupplier(Supplier<T> task, CallbackInfoReturnable<CompletableFuture<T>> cir) {
        if (this.listener.getMainThreadEventLoop().isSameThread()) return;
        CompletableFuture<T> future = new CompletableFuture<>();
        ResourceLocation id = this.payloadId;
        if (PlayerThreads.queueAfterWorldPackets(this.listener, () -> {
            try {
                future.complete(task.get());
            } catch (Throwable t) {
                MultiCore.LOGGER.error("[MultiCore] Failed to process a payload {}", id, t);
                future.completeExceptionally(t);
            }
        })) {
            cir.setReturnValue(future);
        }
    }
}
