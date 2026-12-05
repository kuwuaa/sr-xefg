package local.srxefg.mixin;

import io.homo.superresolution.core.graphics.vulkan.VulkanLowLatency;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.IntSupplier;

/**
 * Removes unnecessary global {@code VulkanLowLatency.LOCK} serialization around
 * {@code vkAcquireNextImageKHR} and {@code vkQueuePresentKHR}.
 *
 * <p>Per the Vulkan {@code VK_NV_low_latency2} specification, {@code vkSetLatencyMarkerNV},
 * {@code vkSetLatencySleepModeNV}, and {@code vkLatencySleepNV} may run concurrently with
 * swapchain acquire/present operations (only {@code vkDestroySwapchainKHR} requires exclusion,
 * which {@code VulkanSwapchain.recreate()} and {@code destroy()} already guarantee by pausing
 * or joining {@code PresentWorker} first). Holding {@code VulkanLowLatency.LOCK} across
 * blocking {@code vkAcquireNextImageKHR} calls otherwise stalls both the Minecraft render
 * thread and {@code SR-FrameGeneration-FG} even when Reflex is disabled.
 */
@Mixin(value = VulkanLowLatency.class, remap = false)
public abstract class VulkanLowLatencyMixin {
    @Unique
    private static volatile boolean srXefg$loggedPatch;

    @Inject(method = "synchronizedSwapchainOperation", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private static void srXefg$bypassGlobalLockForSwapchainOp(IntSupplier operation, CallbackInfoReturnable<Integer> cir) {
        if (operation == null) {
            throw new IllegalArgumentException("swapchain operation cannot be null");
        }
        if (!srXefg$loggedPatch) {
            srXefg$loggedPatch = true;
            LoggerFactory.getLogger("SR-XeFG").info("SR-XeFG VulkanLowLatency swapchain lock bypass active");
        }
        cir.setReturnValue(operation.getAsInt());
    }
}
