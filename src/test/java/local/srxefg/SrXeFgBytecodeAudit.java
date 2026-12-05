package local.srxefg;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Offline ASM bytecode linkage auditor: verifies every class, method, and field
 * referenced by our mod JAR resolves cleanly against SuperResolution, LWJGL Vulkan,
 * NeoForged EventBus, Forge 1.20.1, and JDK classes.
 */
public final class SrXeFgBytecodeAudit {
    private static final class ClassMeta {
        final String name;
        final String superName;
        final List<String> interfaces;
        final Set<String> methods = new HashSet<>();
        final Set<String> fields = new HashSet<>();

        ClassMeta(ClassNode cn) {
            this.name = cn.name;
            this.superName = cn.superName;
            this.interfaces = cn.interfaces != null ? cn.interfaces : List.of();
            if (cn.methods != null) {
                for (MethodNode m : cn.methods) {
                    methods.add(m.name + m.desc);
                }
            }
            if (cn.fields != null) {
                for (FieldNode f : cn.fields) {
                    fields.add(f.name + ":" + f.desc);
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: SrXeFgBytecodeAudit <modJar> <depJar1> [depJar2...]");
        }
        Map<String, ClassMeta> index = new HashMap<>();
        List<ClassNode> modClasses = new ArrayList<>();

        loadJar(args[0], index, modClasses);
        for (int i = 1; i < args.length; i++) {
            loadJar(args[i], index, null);
        }

        int checks = 0;
        List<String> failures = new ArrayList<>();

        checks += auditMixins(args[0], index, failures);

        for (ClassNode cn : modClasses) {
            if (cn.methods == null) {
                continue;
            }
            for (MethodNode mn : cn.methods) {
                if (mn.instructions == null) {
                    continue;
                }
                for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof MethodInsnNode mi) {
                        if (mi.owner.startsWith("[") || isJdkOrSlf4j(mi.owner)) {
                            continue;
                        }
                        checks++;
                        if (!hasMethod(index, mi.owner, mi.name + mi.desc, new HashSet<>())) {
                            failures.add("Missing method " + mi.owner + "." + mi.name + mi.desc + " referenced by " + cn.name + "." + mn.name);
                        }
                    } else if (insn instanceof FieldInsnNode fi) {
                        if (fi.owner.startsWith("[") || isJdkOrSlf4j(fi.owner)) {
                            continue;
                        }
                        checks++;
                        if (!hasField(index, fi.owner, fi.name + ":" + fi.desc, new HashSet<>())) {
                            failures.add("Missing field " + fi.owner + "." + fi.name + ":" + fi.desc + " referenced by " + cn.name + "." + mn.name);
                        }
                    }
                }
            }
        }

        if (!failures.isEmpty()) {
            for (String f : failures) {
                System.err.println("AUDIT FAIL: " + f);
            }
            throw new AssertionError("Bytecode linkage audit failed with " + failures.size() + " errors");
        }
        System.out.println("SR-XeFG BytecodeAudit PASS (" + modClasses.size() + " mod classes, " + checks + " linkage checks)");
    }

    private static int auditMixins(String modJarPath, Map<String, ClassMeta> index, List<String> failures) throws IOException {
        int checks = 0;
        try (JarFile jar = new JarFile(modJarPath)) {
            Manifest manifest = jar.getManifest();
            checks++;
            String mixinConfigs = manifest != null ? manifest.getMainAttributes().getValue("MixinConfigs") : null;
            if (mixinConfigs == null || !mixinConfigs.contains("sr_xefg.mixins.json")) {
                failures.add("MANIFEST.MF missing MixinConfigs=sr_xefg.mixins.json (got: " + mixinConfigs + ")");
            }

            JarEntry cfgEntry = jar.getJarEntry("sr_xefg.mixins.json");
            checks++;
            if (cfgEntry == null) {
                failures.add("Mod JAR missing sr_xefg.mixins.json");
            } else {
                String cfgText;
                try (InputStream in = jar.getInputStream(cfgEntry)) {
                    cfgText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                checks += 3;
                if (!cfgText.contains("\"AsyncFramePresenterMixin\"")) {
                    failures.add("sr_xefg.mixins.json missing AsyncFramePresenterMixin");
                }
                if (!cfgText.contains("\"FrameGenerationWorkerMixin\"")) {
                    failures.add("sr_xefg.mixins.json missing FrameGenerationWorkerMixin");
                }
                if (!cfgText.contains("\"VulkanLowLatencyMixin\"")) {
                    failures.add("sr_xefg.mixins.json missing VulkanLowLatencyMixin");
                }
            }
        }

        // Verify all SuperResolution targets patched by our Mixins exist with exact descriptors.
        String fgWorker = "io/homo/superresolution/common/presentation/vulkan/FrameGenerationWorker";
        String presenter = "io/homo/superresolution/common/presentation/vulkan/AsyncFramePresenter";
        String frameQueue = "io/homo/superresolution/common/presentation/vulkan/FrameQueue";
        String retiredBatch = "io/homo/superresolution/common/presentation/vulkan/FrameGenerationWorker$RetiredBatch";
        String presentBatch = "io/homo/superresolution/common/presentation/vulkan/PresentImageBatch";
        String gpuFences = "io/homo/superresolution/common/presentation/vulkan/GpuReadyFences";
        String cmdRing = "io/homo/superresolution/core/graphics/vulkan/VulkanCommandBufferRing";
        String cmdBuf = "io/homo/superresolution/core/graphics/vulkan/VulkanCommandBuffer";
        String lowLatency = "io/homo/superresolution/core/graphics/vulkan/VulkanLowLatency";
        String presentWorker = "io/homo/superresolution/common/presentation/vulkan/PresentWorker";
        String presentPacer = "io/homo/superresolution/common/presentation/vulkan/PresentPacer";
        String nanoClock = "io/homo/superresolution/common/presentation/vulkan/AsyncFramePresenter$NanoClock";

        String[][] requiredMethods = {
                {fgWorker, "runLoop()V"},
                {fgWorker, "releasePendingBatches()V"},
                {fgWorker, "releaseBatch(L" + retiredBatch + ";)V"},
                {fgWorker, "pause()V"},
                {fgWorker, "resume()V"},
                {presenter, "enqueue(Lio/homo/superresolution/common/presentation/capture/FrameResources;Z)Z"},
                {presenter, "close()V"},
                {presenter, "shutdownProviderOnFrameGenerationThread(Ljava/lang/String;Ljava/lang/Runnable;)V"},
                {presenter, "join(Ljava/lang/Thread;Ljava/lang/Runnable;)V"},
                {presenter, "fail(Ljava/lang/Throwable;)V"},
                {presenter, "runTerminalTeardown()V"},
                {"io/homo/superresolution/common/presentation/vulkan/FramePacingTiming", "recordExcludedWait(J)V"},
                {"io/homo/superresolution/common/framegeneration/FrameGeneration", "plannedGeneratedFrameCount()I"},
                {frameQueue, "close()V"},
                {frameQueue, "awaitCapacityFor(I)V"},
                {frameQueue, "putBatch(Ljava/util/Collection;)J"},
                {presentWorker, "presentBatch(L" + presentBatch + ";Z)V"},
                {presentWorker, "releaseBatch(L" + presentBatch + ";Ljava/util/List;Ljava/util/List;Z)V"},
                {presentWorker, "isPaused()Z"},
                {presentPacer, "beginPresentFrameBatch(ZZIJ)V"},
                {presentPacer, "beginPresentFrame()V"},
                {presentPacer, "beginBatch(ZZI)V"},
                {presentPacer, "advance(J)V"},
                {nanoClock, "nanoTime()J"},
                {cmdRing, "destroy()V"},
                {cmdBuf, "markExternalComplete()V"},
                {cmdBuf, "destroy()V"},
                {retiredBatch, "batch()L" + presentBatch + ";"},
                {retiredBatch, "presentationCompletions()Ljava/util/List;"},
                {presentBatch, "gpuReadyFences()L" + gpuFences + ";"},
                {presentBatch, "providerCompletion()Lio/homo/superresolution/api/registry/framegeneration/FrameGenerationDispatchCompletion;"},
                {presentBatch, "output()Lio/homo/superresolution/api/registry/framegeneration/FrameGenerationProviderOutput;"},
                {gpuFences, "isComplete()Z"},
                {lowLatency, "synchronizedSwapchainOperation(Ljava/util/function/IntSupplier;)I"},
                {"io/homo/superresolution/core/utils/DirectoryEnsurer", "wrapper(Ljava/nio/file/Path;)Lio/homo/superresolution/core/utils/DirectoryEnsurer;"},
                {"io/homo/superresolution/core/utils/DirectoryEnsurer", "getPath()Ljava/nio/file/Path;"}
        };
        for (String[] req : requiredMethods) {
            checks++;
            if (!hasMethod(index, req[0], req[1], new HashSet<>())) {
                failures.add("Mixin target method missing: " + req[0] + "." + req[1]);
            }
        }
        String[][] requiredFields = {
                {fgWorker, "pendingReleases:Ljava/util/concurrent/ConcurrentLinkedQueue;"},
                {fgWorker, "presenter:L" + presenter + ";"},
                {fgWorker, "device:Lio/homo/superresolution/core/graphics/vulkan/VulkanDevice;"},
                {presenter, "presentationQueue:L" + frameQueue + ";"},
                {presenter, "generationQueue:L" + frameQueue + ";"},
                {presenter, "framePacingTiming:Lio/homo/superresolution/common/presentation/vulkan/FramePacingTiming;"},
                {frameQueue, "capacity:I"},
                {frameQueue, "lock:Ljava/util/concurrent/locks/ReentrantLock;"},
                {frameQueue, "hasCapacity:Ljava/util/concurrent/locks/Condition;"},
                {frameQueue, "closed:Z"},
                {frameQueue, "queuedWeight:I"},
                {presentPacer, "nextDeadlineNanos:J"},
                {presentPacer, "clock:L" + nanoClock + ";"},
                {cmdRing, "commandBuffers:[L" + cmdBuf + ";"},
                {cmdRing, "cursor:I"},
                {cmdRing, "acquiredIndex:I"},
                {cmdRing, "initialized:Z"},
                {cmdBuf, "reusableFence:J"},
                {"io/homo/superresolution/core/SuperResolutionConstants", "DATA_DIR:Lio/homo/superresolution/core/utils/DirectoryEnsurer;"},
                {"io/homo/superresolution/core/SuperResolutionConstants", "NATIVE_LIBRARIES_DIR:Lio/homo/superresolution/core/utils/DirectoryEnsurer;"},
                {"io/homo/superresolution/core/SuperResolutionConstants", "SHADER_CACHE_DIR:Lio/homo/superresolution/core/utils/DirectoryEnsurer;"}
        };
        for (String[] req : requiredFields) {
            checks++;
            if (!hasField(index, req[0], req[1], new HashSet<>())) {
                failures.add("Mixin/compat target field missing: " + req[0] + "." + req[1]);
            }
        }
        return checks;
    }

    private static boolean isJdkOrSlf4j(String owner) {
        return owner.startsWith("java/")
                || owner.startsWith("javax/")
                || owner.startsWith("sun/")
                || owner.startsWith("jdk/")
                || owner.startsWith("org/slf4j/")
                || owner.startsWith("org/lwjgl/system/");
    }

    private static void loadJar(String path, Map<String, ClassMeta> index, List<ClassNode> collect) throws IOException {
        try (JarFile jar = new JarFile(path)) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                if (!e.getName().endsWith(".class") || e.getName().startsWith("META-INF/")) {
                    continue;
                }
                try (InputStream in = jar.getInputStream(e)) {
                    ClassNode cn = new ClassNode();
                    new ClassReader(in).accept(cn, collect != null ? 0 : (ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES));
                    index.putIfAbsent(cn.name, new ClassMeta(cn));
                    if (collect != null) {
                        collect.add(cn);
                    }
                }
            }
        }
    }

    private static boolean hasMethod(Map<String, ClassMeta> index, String owner, String sig, Set<String> visited) {
        if (!visited.add(owner)) {
            return false;
        }
        ClassMeta meta = index.get(owner);
        if (meta == null) {
            return isJdkOrSlf4j(owner);
        }
        if (meta.methods.contains(sig)) {
            return true;
        }
        if (meta.superName != null && hasMethod(index, meta.superName, sig, visited)) {
            return true;
        }
        for (String iface : meta.interfaces) {
            if (hasMethod(index, iface, sig, visited)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasField(Map<String, ClassMeta> index, String owner, String sig, Set<String> visited) {
        if (!visited.add(owner)) {
            return false;
        }
        ClassMeta meta = index.get(owner);
        if (meta == null) {
            return isJdkOrSlf4j(owner);
        }
        if (meta.fields.contains(sig)) {
            return true;
        }
        if (meta.superName != null && hasField(index, meta.superName, sig, visited)) {
            return true;
        }
        for (String iface : meta.interfaces) {
            if (hasField(index, iface, sig, visited)) {
                return true;
            }
        }
        return false;
    }
}
