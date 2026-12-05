package local.srxefg.compat;

import io.homo.superresolution.core.graphics.vulkan.VulkanCommandBuffer;
import io.homo.superresolution.core.graphics.vulkan.VulkanCommandBufferRing;
import io.homo.superresolution.core.graphics.vulkan.VulkanDevice;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.function.Consumer;

/**
 * Cleans up remaining command buffers in a {@link VulkanCommandBufferRing} when
 * {@link VulkanCommandBufferRing#destroy()} throws on a confirmed
 * {@link VK10#VK_ERROR_DEVICE_LOST}, preventing orphaned in-flight buffers from
 * breaking subsequent {@code VulkanCommandPool.destroy()} and {@code VulkanDevice.destroy()}.
 */
public final class CommandBufferRingCleanup {
    private static final Logger LOGGER = LoggerFactory.getLogger("SR-XeFG");

    private static volatile Field ringBuffersField;
    private static volatile Field ringCursorField;
    private static volatile Field ringAcquiredIndexField;
    private static volatile Field ringInitializedField;
    private static volatile Field cbFenceField;
    private static volatile boolean fieldsResolved;

    private CommandBufferRingCleanup() {
    }

    public static boolean cleanupIfDeviceLost(VulkanDevice device, VulkanCommandBufferRing ring) {
        if (device == null || ring == null) {
            return false;
        }
        VkDevice vkDevice = device.getVkDevice();
        if (vkDevice == null) {
            return false;
        }
        try {
            ensureFieldsResolved();
            VulkanCommandBuffer[] slots = (VulkanCommandBuffer[]) ringBuffersField.get(ring);
            if (slots == null) {
                return false;
            }
            if (!isDeviceLostConfirmedNonBlocking(vkDevice, slots)) {
                return false;
            }
            CleanupResult result = forceDestroySlots(slots, cb -> {
                cb.markExternalComplete();
                cb.destroy();
            });
            if (result.failed() == 0) {
                ringCursorField.setInt(ring, 0);
                ringAcquiredIndexField.setInt(ring, -1);
                ringInitializedField.setBoolean(ring, false);
                LOGGER.warn("SR-XeFG cleaned up {} orphaned command buffer(s) after confirmed VK_ERROR_DEVICE_LOST",
                        result.cleaned());
                return true;
            }
            LOGGER.warn(
                    "SR-XeFG partially cleaned orphaned command buffers after VK_ERROR_DEVICE_LOST (cleaned={}, failed={}); retaining failed slots",
                    result.cleaned(),
                    result.failed()
            );
            return false;
        } catch (Throwable t) {
            LOGGER.warn("SR-XeFG failed to perform DEVICE_LOST command buffer ring cleanup", t);
            return false;
        }
    }

    static boolean isDeviceLostConfirmedNonBlocking(VkDevice vkDevice, VulkanCommandBuffer[] slots) throws IllegalAccessException {
        for (VulkanCommandBuffer cb : slots) {
            if (cb == null) {
                continue;
            }
            long fence = cbFenceField.getLong(cb);
            if (fence != 0L && VK10.vkGetFenceStatus(vkDevice, fence) == VK10.VK_ERROR_DEVICE_LOST) {
                return true;
            }
        }
        return false;
    }

    record CleanupResult(int cleaned, int failed) {
    }

    static <T> CleanupResult forceDestroySlots(T[] slots, Consumer<T> destroyOne) {
        int cleaned = 0;
        int failed = 0;
        for (int i = 0; i < slots.length; i++) {
            T slot = slots[i];
            if (slot == null) {
                continue;
            }
            try {
                destroyOne.accept(slot);
                slots[i] = null;
                cleaned++;
            } catch (Throwable t) {
                failed++;
                LOGGER.warn("SR-XeFG suppressed error while destroying orphaned command buffer slot {}", i, t);
            }
        }
        return new CleanupResult(cleaned, failed);
    }

    public static void verifyFieldBindings() throws NoSuchFieldException {
        ensureFieldsResolved();
    }

    private static void ensureFieldsResolved() throws NoSuchFieldException {
        if (fieldsResolved) {
            return;
        }
        synchronized (CommandBufferRingCleanup.class) {
            if (fieldsResolved) {
                return;
            }
            Field buffers = VulkanCommandBufferRing.class.getDeclaredField("commandBuffers");
            buffers.setAccessible(true);
            Field cursor = VulkanCommandBufferRing.class.getDeclaredField("cursor");
            cursor.setAccessible(true);
            Field acquired = VulkanCommandBufferRing.class.getDeclaredField("acquiredIndex");
            acquired.setAccessible(true);
            Field initialized = VulkanCommandBufferRing.class.getDeclaredField("initialized");
            initialized.setAccessible(true);
            Field fence = VulkanCommandBuffer.class.getDeclaredField("reusableFence");
            fence.setAccessible(true);

            ringBuffersField = buffers;
            ringCursorField = cursor;
            ringAcquiredIndexField = acquired;
            ringInitializedField = initialized;
            cbFenceField = fence;
            fieldsResolved = true;
        }
    }
}
