package local.srxefg.provider;

import io.homo.superresolution.api.registry.framegeneration.FrameGenerationProviderOutput;
import io.homo.superresolution.core.graphics.impl.texture.TextureDescription;
import io.homo.superresolution.core.graphics.impl.texture.TextureFilterMode;
import io.homo.superresolution.core.graphics.impl.texture.TextureFormat;
import io.homo.superresolution.core.graphics.impl.texture.TextureType;
import io.homo.superresolution.core.graphics.impl.texture.TextureUsages;
import io.homo.superresolution.core.graphics.impl.texture.TextureWrapMode;
import io.homo.superresolution.core.graphics.vulkan.VulkanDevice;
import io.homo.superresolution.core.graphics.vulkan.VulkanTexture;
import local.srxefg.nativebridge.XeFgNativeBridge;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Thread-safe pool of {@link VulkanTexture} output bundles leased to
 * SuperResolution's {@code AsyncFramePresenter} / {@code PresentWorker}.
 * Resizing invalidates the current generation so retired old-extent slots are
 * destroyed safely when {@code PresentWorker} releases them.
 */
final class XeFgTexturePool {
    static final TextureFormat OUTPUT_TEXTURE_FORMAT = TextureFormat.RGBA8;

    private final Object lock = new Object();
    private final Deque<Slot> freeSlots = new ArrayDeque<>();
    private final List<Slot> allLiveSlots = new ArrayList<>();

    private VulkanDevice device;
    private int width;
    private int height;
    private long generation;
    private boolean destroyed;

    static final class Slot {
        final int width;
        final int height;
        final long generation;
        final FrameGenerationProviderOutput.OutputKey outputKey;
        final VulkanTexture[] generated;
        final VulkanTexture real;
        final long[] genHandles;
        final int[] genLayouts;
        int preRealLayout;
        boolean retiredDestroyed;

        Slot(VulkanDevice device, int width, int height, long generation, int slotId) {
            this.width = width;
            this.height = height;
            this.generation = generation;
            this.outputKey = new FrameGenerationProviderOutput.OutputKey(width, height, OUTPUT_TEXTURE_FORMAT.vk());
            this.generated = new VulkanTexture[XeFgNativeBridge.MAX_GENERATED];
            this.genHandles = new long[XeFgNativeBridge.MAX_GENERATED];
            this.genLayouts = new int[XeFgNativeBridge.MAX_GENERATED];

            VulkanTexture createdReal = null;
            try {
                for (int i = 0; i < XeFgNativeBridge.MAX_GENERATED; i++) {
                    this.generated[i] = createOutputTexture(device, width, height, "SR-XeFG GenOut[" + slotId + "." + i + "]");
                    this.genHandles[i] = this.generated[i].handle();
                }
                createdReal = createOutputTexture(device, width, height, "SR-XeFG RealOut[" + slotId + "]");
            } catch (Throwable t) {
                for (VulkanTexture tex : this.generated) {
                    if (tex != null) {
                        try {
                            tex.destroy();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                if (createdReal != null) {
                    try {
                        createdReal.destroy();
                    } catch (Throwable ignored) {
                    }
                }
                throw t;
            }
            this.real = createdReal;
        }

        private static VulkanTexture createOutputTexture(VulkanDevice device, int w, int h, String label) {
            TextureDescription desc = TextureDescription.create()
                    .size(w, h)
                    .format(OUTPUT_TEXTURE_FORMAT)
                    .type(TextureType.Texture2D)
                    .usages(TextureUsages.create().transferSource().transferDestination().sampler())
                    .filterMode(TextureFilterMode.Linear)
                    .wrapMode(TextureWrapMode.ClampToEdge)
                    .mipmapsDisabled()
                    .label(label)
                    .build();
            return (VulkanTexture) device.createTexture(desc);
        }

        void snapshotLayouts() {
            for (int i = 0; i < generated.length; i++) {
                genLayouts[i] = generated[i].getCurrentLayout();
            }
            preRealLayout = real.getCurrentLayout();
        }

        void restorePreDispatchLayouts() {
            for (int i = 0; i < generated.length; i++) {
                generated[i].setCurrentLayout(genLayouts[i]);
            }
            real.setCurrentLayout(preRealLayout);
        }

        void markWrittenLayouts(int actualGenerated, boolean usedReal, int layout) {
            for (int i = 0; i < actualGenerated && i < generated.length; i++) {
                generated[i].setCurrentLayout(layout);
            }
            if (usedReal) {
                real.setCurrentLayout(layout);
            }
        }

        List<VulkanTexture> generatedSlice(int count) {
            List<VulkanTexture> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                list.add(generated[i]);
            }
            return list;
        }

        void destroyTextures() {
            if (retiredDestroyed) {
                return;
            }
            retiredDestroyed = true;
            for (VulkanTexture tex : generated) {
                if (tex != null) {
                    tex.destroy();
                }
            }
            if (real != null) {
                real.destroy();
            }
        }
    }

    private int nextSlotId;

    Slot acquire(VulkanDevice vkDevice, int targetWidth, int targetHeight) {
        synchronized (lock) {
            if (destroyed) {
                throw new IllegalStateException("XeFgTexturePool has been destroyed");
            }
            if (this.device != vkDevice || this.width != targetWidth || this.height != targetHeight) {
                // Retire all currently free old slots immediately; leased old slots destroy on release().
                while (!freeSlots.isEmpty()) {
                    Slot old = freeSlots.pollFirst();
                    allLiveSlots.remove(old);
                    old.destroyTextures();
                }
                this.device = vkDevice;
                this.width = targetWidth;
                this.height = targetHeight;
                this.generation++;
            }

            Slot reused = freeSlots.pollFirst();
            if (reused != null) {
                return reused;
            }

            Slot created = new Slot(vkDevice, targetWidth, targetHeight, generation, nextSlotId++);
            allLiveSlots.add(created);
            return created;
        }
    }

    void release(Slot slot) {
        if (slot == null) {
            return;
        }
        boolean destroyNow = false;
        synchronized (lock) {
            if (destroyed || slot.generation != this.generation) {
                allLiveSlots.remove(slot);
                destroyNow = true;
            } else {
                freeSlots.addLast(slot);
            }
        }
        if (destroyNow) {
            slot.destroyTextures();
        }
    }

    void destroyAll() {
        List<Slot> toDestroy;
        synchronized (lock) {
            destroyed = true;
            toDestroy = new ArrayList<>(freeSlots);
            freeSlots.clear();
            allLiveSlots.removeAll(toDestroy);
        }
        for (Slot slot : toDestroy) {
            slot.destroyTextures();
        }
    }

    void resetForReinit() {
        destroyAll();
        synchronized (lock) {
            destroyed = false;
            device = null;
            width = 0;
            height = 0;
            generation++;
        }
    }
}
