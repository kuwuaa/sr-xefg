package local.srxefg.mixin;

import io.homo.superresolution.core.SuperResolutionConstants;
import io.homo.superresolution.core.utils.DirectoryEnsurer;
import local.srxefg.compat.AsciiNativePath;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.file.Path;

/**
 * Redirects SuperResolution's native DLL, NGX data, and SPIR-V shader cache directories to a
 * deterministic pure-ASCII cache path whenever the Minecraft instance folder contains non-ASCII
 * characters (fixing Windows JDK 17.0.2 System.load UnsatisfiedLinkError on Chinese instance paths),
 * while keeping CONFIG_FILE inside the instance's own config/super_resolution/config.toml.
 */
@Mixin(value = SuperResolutionConstants.class, remap = false)
public abstract class SuperResolutionConstantsMixin {
    private static final Logger SR_XEFG_ASCII_LOG = LoggerFactory.getLogger("SR-XeFG");

    @Inject(method = "<clinit>", at = @At("TAIL"), remap = false)
    private static void srXefg$redirectNonAsciiNativeDirs(CallbackInfo ci) {
        try {
            if (SuperResolutionConstants.NATIVE_LIBRARIES_DIR == null) {
                return;
            }
            Path origLibs = SuperResolutionConstants.NATIVE_LIBRARIES_DIR.getPath();
            if (AsciiNativePath.isPureAscii(origLibs)) {
                return;
            }
            Path asciiLibs = AsciiNativePath.ensureAsciiDirectory(origLibs, "sr-libraries", true);
            SuperResolutionConstants.NATIVE_LIBRARIES_DIR = DirectoryEnsurer.wrapper(asciiLibs);

            if (SuperResolutionConstants.DATA_DIR != null) {
                Path origData = SuperResolutionConstants.DATA_DIR.getPath();
                if (!AsciiNativePath.isPureAscii(origData)) {
                    Path asciiData = AsciiNativePath.ensureAsciiDirectory(origData, "sr-data", false);
                    SuperResolutionConstants.DATA_DIR = DirectoryEnsurer.wrapper(asciiData);
                }
            }
            if (SuperResolutionConstants.SHADER_CACHE_DIR != null) {
                Path origCache = SuperResolutionConstants.SHADER_CACHE_DIR.getPath();
                if (!AsciiNativePath.isPureAscii(origCache)) {
                    Path asciiCache = AsciiNativePath.ensureAsciiDirectory(origCache, "sr-shader-caches", false);
                    SuperResolutionConstants.SHADER_CACHE_DIR = DirectoryEnsurer.wrapper(asciiCache);
                }
            }
            SR_XEFG_ASCII_LOG.info(
                    "SR-XeFG redirected non-ASCII SuperResolution native directory {} -> {}",
                    origLibs, asciiLibs);
        } catch (Throwable t) {
            SR_XEFG_ASCII_LOG.warn("SR-XeFG failed redirecting non-ASCII SuperResolution directories", t);
        }
    }
}
