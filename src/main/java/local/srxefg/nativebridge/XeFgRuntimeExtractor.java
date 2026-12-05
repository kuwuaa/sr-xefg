package local.srxefg.nativebridge;

import local.srxefg.compat.AsciiNativePath;
import net.minecraftforge.fml.loading.FMLPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Stages external vendor binaries and the bundled JNI bridge in an ASCII-safe,
 * content-addressed directory with SHA-256 verification and loads
 * {@code sr_xefg_native.dll} once per JVM.
 */
public final class XeFgRuntimeExtractor {
    private static final Logger LOGGER = LoggerFactory.getLogger("SR-XeFG");

    public static final String RESOURCE_PREFIX = "META-INF/natives/win64/";
    public static final String NATIVE_DLL_NAME = "sr_xefg_native.dll";
    public static final String F5LOW_DLL_NAME = "f5low.dll";
    public static final String XEFG_DLL_NAME = "libxess_fg.dll";
    public static final String MANIFEST_NAME = "natives.sha256";

    private static final Object LOCK = new Object();
    private static volatile boolean attempted;
    private static volatile boolean ready;
    private static volatile Path runtimeDir;
    private static volatile String failureReason;

    private XeFgRuntimeExtractor() {
    }

    public static boolean isWindowsX64() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return os.contains("win") && (arch.contains("64") || arch.equals("amd64") || arch.equals("x86_64"));
    }

    public static boolean ensureLoaded() {
        if (attempted) {
            return ready;
        }
        synchronized (LOCK) {
            if (attempted) {
                return ready;
            }
            attempted = true;
            if (!isWindowsX64()) {
                failureReason = "SR-XeFG requires Windows x64";
                LOGGER.info("{}", failureReason);
                ready = false;
                return false;
            }

            try {
                Path configDir = resolveConfigDir();
                Path targetDir = resolveExtractionDir(configDir);
                Path resolvedDir = extractAllTo(targetDir, configDir, XeFgRuntimeExtractor.class.getClassLoader());
                Path nativeDll = resolvedDir.resolve(NATIVE_DLL_NAME);
                Path f5lowDll = resolvedDir.resolve(F5LOW_DLL_NAME);
                Path xefgDll = resolvedDir.resolve(XEFG_DLL_NAME);

                if (!Files.isRegularFile(nativeDll) || !Files.isRegularFile(f5lowDll) || !Files.isRegularFile(xefgDll)) {
                    failureReason = "Missing extracted native runtime DLL(s) in " + resolvedDir;
                    LOGGER.error("{}", failureReason);
                    ready = false;
                    return false;
                }

                System.load(nativeDll.toAbsolutePath().toString());
                runtimeDir = resolvedDir.toAbsolutePath();
                ready = true;
                LOGGER.info("SR-XeFG native runtime ready at {}", runtimeDir);
                return true;
            } catch (IOException e) {
                failureReason = e.getMessage();
                LOGGER.warn("SR-XeFG frame generation unavailable: {}", failureReason);
                return false;
            } catch (Throwable t) {
                failureReason = t.getClass().getSimpleName() + ": " + t.getMessage();
                LOGGER.error("Failed to extract or load SR-XeFG native runtime", t);
                ready = false;
                return false;
            }
        }
    }

    public static Path getRuntimeDir() {
        return runtimeDir;
    }

    public static String getFailureReason() {
        return failureReason;
    }

    public static Path resolveExtractionDir() {
        return resolveExtractionDir(resolveConfigDir());
    }

    private static Path resolveConfigDir() {
        try {
            Path configDir = FMLPaths.CONFIGDIR.get();
            if (configDir != null) {
                return configDir;
            }
        } catch (Throwable ignored) {
            // Outside Forge runtime (e.g., standalone unit tests)
        }
        return Path.of(System.getProperty("user.dir", ".")).resolve("config");
    }

    private static Path resolveExtractionDir(Path configDir) {
        Path raw = configDir.resolve("sr_xefg").resolve("natives").resolve("win64");
        return AsciiNativePath.ensureAsciiDirectory(raw, "sr-xefg-natives", false);
    }

    public static Path resolveOverrideDir(Path targetDir) {
        Path parent = targetDir.getParent();
        if (parent != null && parent.getParent() != null) {
            return parent.getParent().resolve("override");
        }
        return targetDir.resolve("override");
    }

    public static Path extractAllTo(Path targetDir, ClassLoader classLoader) throws IOException {
        return extractAllTo(targetDir, null, classLoader);
    }

    /** originalConfigDir is the actual Forge config directory, before ASCII redirection. */
    public static Path extractAllTo(Path targetDir, Path originalConfigDir, ClassLoader classLoader) throws IOException {
        Path cacheOverride = resolveOverrideDir(targetDir);
        Path configBase = originalConfigDir != null ? originalConfigDir.resolve("sr_xefg")
                : cacheOverride.toAbsolutePath().getParent();
        Path externalRuntime = configBase.resolve("runtime");
        Path originalOverride = configBase.resolve("override");
        Map<String, String> manifestHashes = readExpectedHashes(classLoader);
        String[] files = new String[] { NATIVE_DLL_NAME, F5LOW_DLL_NAME, XEFG_DLL_NAME };

        // Resolve expected hash for each binary upfront so we never silently load stale or mixed DLLs.
        Map<String, String> desiredHashes = new HashMap<>();
        Map<String, Path> localSources = new HashMap<>();
        List<String> missing = new ArrayList<>();
        for (String name : files) {
            Path source = externalRuntime.resolve(name);
            if (NATIVE_DLL_NAME.equals(name) || !Files.isRegularFile(source)) {
                source = originalOverride.resolve(name);
                if (!Files.isRegularFile(source)) {
                    source = cacheOverride.resolve(name);
                }
            }
            if (Files.isRegularFile(source)) {
                localSources.put(name, source);
                desiredHashes.put(name, sha256(source));
                continue;
            }
            try (InputStream in = classLoader.getResourceAsStream(RESOURCE_PREFIX + name)) {
                if (in == null) {
                    if (NATIVE_DLL_NAME.equals(name)) {
                        throw new IOException("SR-XeFG JAR is missing " + RESOURCE_PREFIX + name
                                + ". Reinstall the mod JAR.");
                    }
                    missing.add(name);
                    continue;
                }
                String expected = manifestHashes.get(name);
                desiredHashes.put(name, expected != null ? expected : sha256Stream(in));
            }
        }
        if (!missing.isEmpty()) {
            throw new IOException("Missing SR-XeFG runtime DLL(s): " + String.join(", ", missing)
                    + ". Place the missing DLL(s) in " + externalRuntime.toAbsolutePath().normalize()
                    + " and restart Minecraft.");
        }

        // Always extract into an immutable content-addressed directory keyed by the exact
        // SHA-256 triplet of all three binaries so concurrent instances with different
        // overrides or mod versions can never overwrite each other between verify and load.
        String bundleTag = computeBundleTag(files, desiredHashes);
        Path versionedDir = targetDir.resolve("v-" + bundleTag);
        Files.createDirectories(versionedDir);
        extractTripletStrict(versionedDir, files, desiredHashes, localSources, classLoader);
        return versionedDir;
    }

    private static void extractTripletStrict(
            Path dir,
            String[] files,
            Map<String, String> desiredHashes,
            Map<String, Path> localSources,
            ClassLoader classLoader
    ) throws IOException {
        for (String name : files) {
            Path dst = dir.resolve(name);
            String expectedHash = desiredHashes.get(name);
            Path source = localSources.get(name);

            if (Files.isRegularFile(dst) && expectedHash.equalsIgnoreCase(sha256(dst))) {
                continue;
            }

            if (source != null) {
                publishImmutableFile(source, dst, expectedHash);
                LOGGER.info("SR-XeFG using local binary {} from {}", name, source);
                continue;
            }

            String resourcePath = RESOURCE_PREFIX + name;
            try (InputStream in = classLoader.getResourceAsStream(resourcePath)) {
                if (in == null) {
                    throw new IOException("Embedded native resource missing from JAR: " + resourcePath);
                }
                publishImmutableStream(in, dst, expectedHash);
            }
        }

        // Final integrity gate: every binary in dir must match its expected SHA-256.
        for (String name : files) {
            Path dst = dir.resolve(name);
            String expectedHash = desiredHashes.get(name);
            if (!Files.isRegularFile(dst) || !expectedHash.equalsIgnoreCase(sha256(dst))) {
                throw new IOException("SHA-256 verification failed for " + dst + " (expected " + expectedHash + ")");
            }
        }
    }

    private static String computeBundleTag(String[] files, Map<String, String> desiredHashes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String name : files) {
                md.update(name.getBytes(StandardCharsets.UTF_8));
                md.update((byte) '=');
                md.update(desiredHashes.get(name).getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            return toHex(md.digest()).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static Map<String, String> readExpectedHashes(ClassLoader classLoader) throws IOException {
        Map<String, String> map = new HashMap<>();
        try (InputStream in = classLoader.getResourceAsStream(RESOURCE_PREFIX + MANIFEST_NAME)) {
            if (in == null) {
                return map;
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                        continue;
                    }
                    String[] parts = trimmed.split("\\s+");
                    if (parts.length >= 2) {
                        map.put(parts[1].trim(), parts[0].trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return map;
    }

    static void publishImmutableFile(Path src, Path dst, String expectedHash) throws IOException {
        Path tmp = uniqueTempSibling(dst);
        try {
            Files.copy(src, tmp, StandardCopyOption.REPLACE_EXISTING);
            verifyAndPublishNoOverwrite(tmp, dst, expectedHash);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void publishImmutableStream(InputStream in, Path dst, String expectedHash) throws IOException {
        Path tmp = uniqueTempSibling(dst);
        try {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            verifyAndPublishNoOverwrite(tmp, dst, expectedHash);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static Path uniqueTempSibling(Path dst) {
        return dst.resolveSibling(dst.getFileName().toString()
                + "." + ProcessHandle.current().pid()
                + "." + System.nanoTime() + ".tmp");
    }

    private static void verifyAndPublishNoOverwrite(Path tmp, Path dst, String expectedHash) throws IOException {
        if (expectedHash == null || expectedHash.isEmpty()) {
            throw new IOException("Missing expected SHA-256 for " + dst);
        }
        // Strictly verify staged bytes BEFORE publishing so a source file modified mid-flight
        // can never pollute an immutable content-addressed v-<hash> directory.
        String stagedHash = sha256(tmp);
        if (!expectedHash.equalsIgnoreCase(stagedHash)) {
            throw new IOException("Staged binary SHA-256 mismatch for " + dst
                    + " (expected " + expectedHash + ", got " + stagedHash + ")");
        }
        // Publish without REPLACE_EXISTING: never overwrite an already-published versioned file.
        try {
            Files.move(tmp, dst);
        } catch (IOException existsOrConcurrent) {
            if (Files.isRegularFile(dst) && expectedHash.equalsIgnoreCase(sha256(dst))) {
                return;
            }
            throw new IOException("Refusing to overwrite existing/corrupt binary " + dst
                    + " (expected " + expectedHash + ")", existsOrConcurrent);
        }
    }

    static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return sha256Stream(in);
        }
    }

    private static String sha256Stream(InputStream in) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return toHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String toHex(byte[] digest) {
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
