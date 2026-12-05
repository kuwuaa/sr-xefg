package local.srxefg.provider;

import io.homo.superresolution.api.registry.framegeneration.FrameGenerationDispatchCompletion;
import io.homo.superresolution.api.registry.framegeneration.FrameGenerationProviderOutput;
import io.homo.superresolution.core.graphics.vulkan.VulkanTexture;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lease returned by {@link XeFgFrameGenerationProvider#dispatchAsync}.
 * Guarantees idempotent release/abort back to {@link XeFgTexturePool}.
 */
public final class XeFgOutputLease implements FrameGenerationProviderOutput {
    private final List<VulkanTexture> generatedOutputs;
    private final VulkanTexture realOutput;
    private final OutputKey outputKey;
    private final Runnable onRelease;
    private final Runnable onAbort;
    private final AtomicBoolean released = new AtomicBoolean(false);

    public XeFgOutputLease(
            List<VulkanTexture> generatedOutputs,
            VulkanTexture realOutput,
            OutputKey outputKey,
            Runnable onRelease
    ) {
        this(generatedOutputs, realOutput, outputKey, onRelease, onRelease);
    }

    public XeFgOutputLease(
            List<VulkanTexture> generatedOutputs,
            VulkanTexture realOutput,
            OutputKey outputKey,
            Runnable onRelease,
            Runnable onAbort
    ) {
        this.generatedOutputs = Collections.unmodifiableList(generatedOutputs);
        this.realOutput = realOutput;
        this.outputKey = outputKey;
        this.onRelease = onRelease;
        this.onAbort = onAbort;
    }

    public static XeFgOutputLease empty(int width, int height, int vkFormat) {
        return empty(width, height, vkFormat, null);
    }

    public static XeFgOutputLease empty(int width, int height, int vkFormat, Runnable onAbort) {
        return new XeFgOutputLease(
                Collections.emptyList(),
                null,
                new OutputKey(width, height, vkFormat),
                null,
                onAbort
        );
    }

    @Override
    public List<VulkanTexture> generatedOutputs() {
        return generatedOutputs;
    }

    @Override
    public VulkanTexture realOutput() {
        return realOutput;
    }

    @Override
    public FrameGenerationDispatchCompletion completion() {
        return FrameGenerationDispatchCompletion.completed();
    }

    @Override
    public OutputKey outputKey() {
        return outputKey;
    }

    @Override
    public boolean isReleased() {
        return released.get();
    }

    @Override
    public void abort() {
        if (released.compareAndSet(false, true)) {
            if (onAbort != null) {
                onAbort.run();
            } else if (onRelease != null) {
                onRelease.run();
            }
        }
    }

    @Override
    public void release() {
        if (released.compareAndSet(false, true) && onRelease != null) {
            onRelease.run();
        }
    }
}
