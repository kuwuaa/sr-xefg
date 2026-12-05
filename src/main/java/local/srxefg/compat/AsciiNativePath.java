package local.srxefg.compat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.stream.Stream;

/**
 * Works around Windows JDK 17.0.2 System.load() / native LoadLibrary failures (JDK-8284199)
 * when a Minecraft instance directory contains non-ASCII characters (e.g. Chinese instance names).
 * Pure-ASCII instance directories are returned untouched with zero overhead.
 */
public final class AsciiNativePath {
    private static final Logger LOGGER = LoggerFactory.getLogger("SR-XeFG");

    private AsciiNativePath() {
    }

    public static boolean isPureAscii(Path path) {
        if (path == null) {
            return true;
        }
        String text = path.toAbsolutePath().normalize().toString();
        return isPureAscii(text);
    }

    public static boolean isPureAscii(String text) {
        if (text == null || text.isEmpty()) {
            return true;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c >= 0x7F) {
                return false;
            }
        }
        return true;
    }

    public static Path resolveAsciiCacheRoot() {
        String[] envCandidates = {
                System.getenv("LOCALAPPDATA"),
                System.getenv("ProgramData")
        };
        for (String candidate : envCandidates) {
            if (candidate != null && !candidate.isBlank() && isPureAscii(candidate)) {
                return Path.of(candidate).resolve("SR-XeFG").resolve("ascii-cache");
            }
        }
        String tmp = System.getProperty("java.io.tmpdir");
        if (tmp != null && !tmp.isBlank() && isPureAscii(tmp)) {
            return Path.of(tmp).resolve("SR-XeFG").resolve("ascii-cache");
        }
        return Path.of("C:\\SR-XeFG-Cache");
    }

    /**
     * Returns {@code originalDir} unchanged if its absolute path is pure ASCII; otherwise maps it
     * deterministically to a pure-ASCII cache directory and mirrors any pre-existing regular files
     * (such as pre-downloaded DLSS/SuperResolution DLLs) when missing.
     */
    public static Path ensureAsciiDirectory(Path originalDir, String category, boolean mirrorFiles) {
        if (originalDir == null || isPureAscii(originalDir)) {
            return originalDir;
        }
        Path normalized = originalDir.toAbsolutePath().normalize();
        String tag = shortHash(normalized.toString());
        String safeCategory = (category == null || category.isBlank() || !isPureAscii(category))
                ? "native" : category;
        Path redirected = resolveAsciiCacheRoot().resolve(tag).resolve(safeCategory).toAbsolutePath().normalize();
        try {
            Files.createDirectories(redirected);
            if (mirrorFiles && Files.isDirectory(normalized)) {
                mirrorRegularFiles(normalized, redirected);
            }
        } catch (IOException ex) {
            LOGGER.warn("SR-XeFG failed preparing ASCII native directory {} for {}", redirected, normalized, ex);
        }
        return redirected;
    }

    private static void mirrorRegularFiles(Path srcDir, Path dstDir) throws IOException {
        try (Stream<Path> entries = Files.list(srcDir)) {
            for (Path src : entries.toList()) {
                if (!Files.isRegularFile(src)) {
                    continue;
                }
                String fileName = src.getFileName().toString();
                if (!isPureAscii(fileName)) {
                    continue;
                }
                Path dst = dstDir.resolve(fileName);
                try {
                    if (Files.isRegularFile(dst) && Files.size(dst) == Files.size(src)) {
                        continue;
                    }
                    Path tmp = dstDir.resolve(fileName + "." + ProcessHandle.current().pid() + ".tmp");
                    try {
                        Files.copy(src, tmp, StandardCopyOption.REPLACE_EXISTING);
                        Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(tmp);
                    }
                } catch (IOException copyEx) {
                    LOGGER.debug("SR-XeFG skipped mirroring {} into {}: {}", fileName, dstDir, copyEx.getMessage());
                }
            }
        }
    }

    private static String shortHash(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(12);
            for (int i = 0; i < 6; i++) {
                sb.append(Character.forDigit((digest[i] >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
