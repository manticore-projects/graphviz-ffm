package com.manticore.graphviz;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Resolves the Graphviz native library and returns a {@link SymbolLookup} over
 * it. Resolution order:
 *
 * <ol>
 *   <li>{@code -Dgraphviz.library=/abs/path} — explicit override.</li>
 *   <li>A self-contained library bundled in the JAR at
 *       {@code /native/<os>-<arch>/libgraphvizjni.<ext>}, extracted to a temp
 *       (or {@code -Dgraphviz.native.dir}) directory and loaded. This is the
 *       statically-linked artifact produced by {@code native/build-libgraphvizjni.sh}.</li>
 *   <li>System Graphviz: {@code libgvc} chained with {@code libcgraph}
 *       (overridable via {@code -Dgraphviz.libgvc} / {@code -Dgraphviz.libcgraph}).
 *       Convenient for development without the bundled artifact.</li>
 * </ol>
 *
 * <p>The bundled artifact is expected to export the full {@code gvc} + {@code cgraph}
 * symbol surface (one static library), so a single lookup suffices. The system
 * fallback needs both libraries because libgvc's own lookup does not resolve
 * cgraph symbols such as {@code agmemread}.
 */
final class NativeLibraryLoader {

    private NativeLibraryLoader() {
    }

    static SymbolLookup load() {
        Arena arena = Arena.global(); // process lifetime; never unloaded

        String explicit = System.getProperty("graphviz.library");
        if (explicit != null && !explicit.isBlank()) {
            return SymbolLookup.libraryLookup(explicit, arena);
        }

        SymbolLookup bundled = tryBundled(arena);
        if (bundled != null) {
            return bundled;
        }

        return systemLibgvc(arena);
    }

    private static SymbolLookup tryBundled(Arena arena) {
        String resource = "/native/" + platform() + "/" + bundledLibName();
        InputStream in = NativeLibraryLoader.class.getResourceAsStream(resource);
        if (in == null) {
            return null; // nothing bundled for this platform
        }
        try (in) {
            Path target = extractionDir().resolve(bundledLibName());
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            target.toFile().deleteOnExit();
            return SymbolLookup.libraryLookup(target.toString(), arena);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Failed to extract bundled native library " + resource, e);
        }
    }

    private static SymbolLookup systemLibgvc(Arena arena) {
        SymbolLookup cgraph = open(arena, System.getProperty("graphviz.libcgraph"),
                "libcgraph.so.6", "libcgraph.so", "cgraph");
        SymbolLookup gvc = open(arena, System.getProperty("graphviz.libgvc"),
                "libgvc.so.6", "libgvc.so", "gvc");
        if (gvc == null) {
            throw new IllegalStateException(
                    "No bundled native library for platform '" + platform()
                    + "' and no system libgvc found. Install Graphviz, or set "
                    + "-Dgraphviz.library=/path/to/libgraphvizjni" + ext());
        }
        return cgraph == null ? gvc : gvc.or(cgraph);
    }

    private static SymbolLookup open(Arena arena, String override, String... names) {
        List<String> candidates = new ArrayList<>();
        if (override != null && !override.isBlank()) {
            candidates.add(override);
        }
        candidates.addAll(List.of(names));
        for (String name : candidates) {
            try {
                return SymbolLookup.libraryLookup(name, arena);
            } catch (IllegalArgumentException ignored) {
                // try the next candidate
            }
        }
        return null;
    }

    private static Path extractionDir() throws IOException {
        String dir = System.getProperty("graphviz.native.dir");
        if (dir != null && !dir.isBlank()) {
            Path p = Path.of(dir);
            Files.createDirectories(p);
            return p;
        }
        Path tmp = Files.createTempDirectory("graphviz-ffm-");
        tmp.toFile().deleteOnExit();
        return tmp;
    }

    static String platform() {
        return osName() + "-" + arch();
    }

    private static String bundledLibName() {
        return "libgraphvizjni" + ext();
    }

    private static String ext() {
        return switch (osName()) {
            case "darwin" -> ".dylib";
            case "windows" -> ".dll";
            default -> ".so";
        };
    }

    private static String osName() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("linux")) {
            return "linux";
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return "darwin";
        }
        if (os.contains("windows")) {
            return "windows";
        }
        return os.replaceAll("\\s+", "");
    }

    private static String arch() {
        String a = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return switch (a) {
            case "amd64", "x86_64" -> "x86-64";
            case "aarch64", "arm64" -> "arm64";
            default -> a;
        };
    }
}
