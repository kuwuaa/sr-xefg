package local.srxefg.compat;

import io.homo.superresolution.api.registry.framegeneration.FrameGenerationDispatchCompletion;
import io.homo.superresolution.api.registry.framegeneration.FrameGenerationProviderOutput;
import io.homo.superresolution.core.graphics.vulkan.VulkanDevice;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;

/**
 * Resolved {@link MethodHandle} bindings into SuperResolution's package-private
 * {@code FrameGenerationWorker} pipeline types, resolved using the target class's
 * own {@link MethodHandles.Lookup} so no reflection accessibility hacks are needed.
 */
public final class FrameGenerationWorkerHandles {
    private static final String PKG = "io.homo.superresolution.common.presentation.vulkan.";

    private final MethodHandle releaseBatch;
    private final MethodHandle retiredBatch;
    private final MethodHandle retiredCompletions;
    private final MethodHandle batchGpuReadyFences;
    private final MethodHandle batchProviderCompletion;
    private final MethodHandle batchOutput;
    private final MethodHandle gpuReadyIsComplete;
    private final MethodHandle workerPresenter;
    private final MethodHandle workerDevice;
    private final MethodHandle presenterFail;

    private FrameGenerationWorkerHandles(
            MethodHandle releaseBatch,
            MethodHandle retiredBatch,
            MethodHandle retiredCompletions,
            MethodHandle batchGpuReadyFences,
            MethodHandle batchProviderCompletion,
            MethodHandle batchOutput,
            MethodHandle gpuReadyIsComplete,
            MethodHandle workerPresenter,
            MethodHandle workerDevice,
            MethodHandle presenterFail
    ) {
        this.releaseBatch = releaseBatch;
        this.retiredBatch = retiredBatch;
        this.retiredCompletions = retiredCompletions;
        this.batchGpuReadyFences = batchGpuReadyFences;
        this.batchProviderCompletion = batchProviderCompletion;
        this.batchOutput = batchOutput;
        this.gpuReadyIsComplete = gpuReadyIsComplete;
        this.workerPresenter = workerPresenter;
        this.workerDevice = workerDevice;
        this.presenterFail = presenterFail;
    }

    public static FrameGenerationWorkerHandles resolve(MethodHandles.Lookup workerLookup) throws Throwable {
        Class<?> workerClass = workerLookup.lookupClass();
        ClassLoader cl = workerClass.getClassLoader();
        Class<?> presenterClass = Class.forName(PKG + "AsyncFramePresenter", false, cl);
        Class<?> retiredClass = Class.forName(PKG + "FrameGenerationWorker$RetiredBatch", false, cl);
        Class<?> batchClass = Class.forName(PKG + "PresentImageBatch", false, cl);
        Class<?> fencesClass = Class.forName(PKG + "GpuReadyFences", false, cl);

        MethodHandle releaseBatch = workerLookup.findVirtual(
                workerClass, "releaseBatch", MethodType.methodType(void.class, retiredClass)
        ).asType(MethodType.methodType(void.class, Object.class, Object.class));

        MethodHandle retiredBatch = workerLookup.findVirtual(
                retiredClass, "batch", MethodType.methodType(batchClass)
        ).asType(MethodType.methodType(Object.class, Object.class));

        MethodHandle retiredCompletions = workerLookup.findVirtual(
                retiredClass, "presentationCompletions", MethodType.methodType(List.class)
        ).asType(MethodType.methodType(List.class, Object.class));

        MethodHandle batchGpuReadyFences = workerLookup.findVirtual(
                batchClass, "gpuReadyFences", MethodType.methodType(fencesClass)
        ).asType(MethodType.methodType(Object.class, Object.class));

        MethodHandle batchProviderCompletion = workerLookup.findVirtual(
                batchClass, "providerCompletion", MethodType.methodType(FrameGenerationDispatchCompletion.class)
        ).asType(MethodType.methodType(FrameGenerationDispatchCompletion.class, Object.class));

        MethodHandle batchOutput = workerLookup.findVirtual(
                batchClass, "output", MethodType.methodType(FrameGenerationProviderOutput.class)
        ).asType(MethodType.methodType(FrameGenerationProviderOutput.class, Object.class));

        MethodHandle gpuReadyIsComplete = workerLookup.findVirtual(
                fencesClass, "isComplete", MethodType.methodType(boolean.class)
        ).asType(MethodType.methodType(boolean.class, Object.class));

        MethodHandle workerPresenter = workerLookup.findGetter(
                workerClass, "presenter", presenterClass
        ).asType(MethodType.methodType(Object.class, Object.class));

        MethodHandle workerDevice = workerLookup.findGetter(
                workerClass, "device", VulkanDevice.class
        ).asType(MethodType.methodType(VulkanDevice.class, Object.class));

        MethodHandle presenterFail = workerLookup.findVirtual(
                presenterClass, "fail", MethodType.methodType(void.class, Throwable.class)
        ).asType(MethodType.methodType(void.class, Object.class, Throwable.class));

        return new FrameGenerationWorkerHandles(
                releaseBatch,
                retiredBatch,
                retiredCompletions,
                batchGpuReadyFences,
                batchProviderCompletion,
                batchOutput,
                gpuReadyIsComplete,
                workerPresenter,
                workerDevice,
                presenterFail
        );
    }

    @SuppressWarnings("unchecked")
    public boolean isRetiredBatchComplete(Object retired) {
        try {
            List<FrameGenerationDispatchCompletion> presentationCompletions =
                    (List<FrameGenerationDispatchCompletion>) retiredCompletions.invokeExact(retired);
            for (int i = 0, n = presentationCompletions.size(); i < n; i++) {
                FrameGenerationDispatchCompletion completion = presentationCompletions.get(i);
                if (completion != null && !completion.isComplete()) {
                    return false;
                }
            }
            Object batch = retiredBatch.invokeExact(retired);
            Object fences = batchGpuReadyFences.invokeExact(batch);
            if (fences != null && !(boolean) gpuReadyIsComplete.invokeExact(fences)) {
                return false;
            }
            FrameGenerationDispatchCompletion providerCompletion =
                    (FrameGenerationDispatchCompletion) batchProviderCompletion.invokeExact(batch);
            return providerCompletion == null || providerCompletion.isComplete();
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to poll SuperResolution retired batch completion", t);
        }
    }

    public boolean holdsProviderOutput(Object retired) {
        try {
            Object batch = retiredBatch.invokeExact(retired);
            return (FrameGenerationProviderOutput) batchOutput.invokeExact(batch) != null;
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to inspect SuperResolution retired batch output", t);
        }
    }

    public void releaseBatch(Object worker, Object retired) {
        try {
            releaseBatch.invokeExact(worker, retired);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to invoke SuperResolution releaseBatch", t);
        }
    }

    public void failPresenter(Object worker, Throwable failure) {
        try {
            Object presenter = workerPresenter.invokeExact(worker);
            if (presenter != null) {
                presenterFail.invokeExact(presenter, failure);
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to record failure on AsyncFramePresenter", t);
        }
    }

    public VulkanDevice getDevice(Object worker) {
        try {
            return (VulkanDevice) workerDevice.invokeExact(worker);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to read FrameGenerationWorker.device", t);
        }
    }

    public NonBlockingBatchReclaimer<Object> createReclaimer(Object worker) {
        return new NonBlockingBatchReclaimer<>(
                this::isRetiredBatchComplete,
                this::holdsProviderOutput,
                retired -> this.releaseBatch(worker, retired)
        );
    }

    public static void rethrow(Throwable t) {
        if (t instanceof RuntimeException re) {
            throw re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        throw new IllegalStateException("Retired batch release failed", t);
    }
}
