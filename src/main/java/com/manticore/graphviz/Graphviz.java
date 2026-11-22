package com.manticore.graphviz;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Minimal Java FFM (Panama) wrapper over Graphviz' {@code libgvc}.
 *
 * <p>Renders a graph to bytes entirely in memory (no temp files). The graph can
 * come from DOT text ({@link #render(String, String)}) or be built natively via
 * {@link NativeGraph} ({@link #render(NativeGraph, String)}), which skips the
 * parse step. Vector/text formats (svg, ps, dot, json, xdot, ...) come from the
 * plugins in the resolved native library ({@code core} alone covers svg/ps/
 * json/...). Raster formats (png, jpg, gif, bmp) are produced by rendering SVG
 * and rasterizing it in-JVM via the optional jSVG dependency, so they need no
 * Cairo/Pango native build; set {@code -Dgraphviz.raster.native=true} to use a
 * native png/pango plugin instead when one is compiled in. {@code pdf} is
 * likewise produced via jSVG + Apache PDFBox (vector PDF) by default;
 * {@code -Dgraphviz.pdf.native=true} uses a native Cairo/Pango pdf device instead.
 *
 * <p><b>Thread-safety:</b> a {@code GVC_t} context is <em>not</em> thread-safe.
 * Use one {@code Graphviz} per thread, or pool them; never share an instance
 * across concurrent {@link #render} calls.
 *
 * <pre>{@code
 * try (Graphviz gv = new Graphviz()) {
 *     String svg = gv.renderSvg("digraph { a -> b -> c; a -> c; }");
 *     byte[] png = gv.renderPng("digraph { a -> b }");
 * }
 * }</pre>
 */
public final class Graphviz implements AutoCloseable {

    /** Default layout engine. */
    public static final String DOT = "dot";

    // Raster formats produced by rendering SVG (the dependency-free `core`
    // plugin) and rasterizing it in-JVM via jSVG, so PNG/JPG/... work without a
    // Cairo/Pango native build. Vector/text formats (svg, ps, pdf, dot, json,
    // xdot, plain, ...) always go straight to the native renderer.
    private static final Set<String> RASTER_VIA_JSVG =
            Set.of("png", "jpg", "jpeg", "gif", "bmp", "tiff");

    // Escape hatch: -Dgraphviz.raster.native=true forces PNG/JPG/... through the
    // native renderer instead (for a library built WITH the Cairo/Pango plugin).
    private static final boolean NATIVE_RASTER =
            Boolean.getBoolean("graphviz.raster.native");

    // PDF prefers the native renderer when available (true vector text + fonts),
    // and otherwise falls back to jSVG + PDFBox. -Dgraphviz.pdf.native=true skips
    // the fallback entirely (native only).
    private static final boolean NATIVE_PDF =
            Boolean.getBoolean("graphviz.pdf.native");

    /** Oversampling factor for the jSVG raster path (1.0 = SVG's intrinsic px size ≈ 72 dpi). */
    private volatile double rasterScale = 3.0d;

    // gvContextPlugins(builtins, 0) is used when the bundled static library is
    // present — lt_preloaded_symbols is its statically-linked plugin table, and
    // demand_loading=0 means "use only these builtins, no config file / disk scan".
    // Against a system libgvc (no lt_preloaded_symbols) we fall back to gvContext(),
    // which demand-loads the system's installed plugins as usual.
    private static final MethodHandle GV_CONTEXT = Native.LOOKUP.find("gvContext")
                                                                .map(s -> Native.LINKER.downcallHandle(s, FunctionDescriptor.of(ADDRESS)))
                                                                .orElse(null);
    private static final MethodHandle GV_CONTEXT_PLUGINS = Native.LOOKUP.find("gvContextPlugins")
                                                                        .map(s -> Native.LINKER.downcallHandle(s, FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT)))
                                                                        .orElse(null);
    private static final MemorySegment BUILTINS =
            Native.LOOKUP.find("lt_preloaded_symbols").orElse(null);
    // Wire the bundled "java" textlayout plugin to Java2D font metrics (no-op
    // against a system libgvc). Must happen before the first gvLayout().
    private static final boolean JAVA_TEXT_METRICS = TextMetrics.install();
    private static final MethodHandle GV_FREE_CONTEXT =
            Native.downcall("gvFreeContext", FunctionDescriptor.of(JAVA_INT, ADDRESS));
    private static final MethodHandle GV_LAYOUT =
            Native.downcall("gvLayout", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
    private static final MethodHandle GV_FREE_LAYOUT =
            Native.downcall("gvFreeLayout", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
    private static final MethodHandle GV_RENDER_DATA =
            Native.downcall("gvRenderData",
                            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
    private static final MethodHandle GV_FREE_RENDER_DATA =
            Native.downcall("gvFreeRenderData", FunctionDescriptor.ofVoid(ADDRESS));
    private static final MethodHandle AG_MEMREAD =
            Native.downcall("agmemread", FunctionDescriptor.of(ADDRESS, ADDRESS));
    private static final MethodHandle AG_CLOSE =
            Native.downcall("agclose", FunctionDescriptor.of(JAVA_INT, ADDRESS));

    private final MemorySegment gvc;
    private boolean closed;

    public Graphviz() {
        MemorySegment ctx;
        try {
            if (BUILTINS != null && GV_CONTEXT_PLUGINS != null) {
                // bundled static library: use only the compiled-in plugins
                ctx = (MemorySegment) GV_CONTEXT_PLUGINS.invokeExact(BUILTINS, 0);
            } else if (GV_CONTEXT != null) {
                // system libgvc: demand-load its installed plugins
                ctx = (MemorySegment) GV_CONTEXT.invokeExact();
            } else {
                throw new GraphvizException("Neither gvContextPlugins nor gvContext is available");
            }
        } catch (GraphvizException e) {
            throw e;
        } catch (Throwable t) {
            throw new GraphvizException("Failed to create Graphviz context", t);
        }
        if (ctx.address() == 0) {
            throw new GraphvizException("Graphviz context is NULL");
        }
        this.gvc = ctx;
    }

    // ---- DOT-string rendering -------------------------------------------

    /**
     * Sets the oversampling factor used when a raster format (png/jpg/...) is
     * produced via the jSVG path: the SVG's intrinsic pixel size is multiplied
     * by {@code scale} (default 3.0). Graphviz SVG is authored at 72 dpi, so the
     * effective output resolution is {@code 72 * scale} dpi. No effect when
     * {@code -Dgraphviz.raster.native=true} or for vector formats. See also
     * {@link #setRasterDpi(double)}.
     *
     * <p>Note the image is {@code scale}² in pixels/memory; very large graphs at
     * a high scale produce large {@link java.awt.image.BufferedImage}s.
     */
    public void setRasterScale(double scale) {
        if (scale <= 0) {
            throw new IllegalArgumentException("scale must be > 0, was " + scale);
        }
        this.rasterScale = scale;
    }

    /**
     * Convenience for {@link #setRasterScale(double)} expressed as a target
     * resolution: sets {@code scale = dpi / 72}. e.g. {@code setRasterDpi(300)}
     * for print-quality PNG, {@code 150}–{@code 200} for crisp on-screen output.
     */
    public void setRasterDpi(double dpi) {
        setRasterScale(dpi / 72.0d);
    }

    /** Render DOT text to the given format using the default {@code dot} engine. */
    public byte[] render(String dot, String format) {
        return render(dot, DOT, format);
    }

    /** Render DOT text to a single format using the given layout engine. */
    public byte[] render(String dot, String engine, String format) {
        return renderMany(dot, engine, List.of(format)).get(format);
    }

    /**
     * Parse DOT text, lay it out once, and render to several formats.
     *
     * @return formats mapped to their rendered bytes, in request order
     */
    public Map<String, byte[]> renderMany(String dot, String engine, List<String> formats) {
        requireOpen();
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment g = parse(arena, dot);
            try {
                return renderGraph(arena, g, engine, formats);
            } finally {
                agcloseQuietly(g); // we own the parsed graph
            }
        }
    }

    public String renderSvg(String dot) {
        return new String(render(dot, "svg"), StandardCharsets.UTF_8);
    }

    public byte[] renderPng(String dot) {
        return render(dot, "png");
    }

    public byte[] renderPdf(String dot) {
        return render(dot, "pdf");
    }

    public void renderToFile(String dot, String format, Path out) throws IOException {
        Files.write(out, render(dot, format));
    }

    // ---- NativeGraph rendering ------------------------------------------

    /** Render a natively-built graph to a single format (default {@code dot} engine). */
    public byte[] render(NativeGraph graph, String format) {
        return renderMany(graph, DOT, List.of(format)).get(format);
    }

    /**
     * Lay out a natively-built graph once and render to several formats. The
     * graph is left open and reusable; the caller owns it (close the
     * {@link NativeGraph}).
     */
    public Map<String, byte[]> renderMany(NativeGraph graph, String engine, List<String> formats) {
        requireOpen();
        try (Arena arena = Arena.ofConfined()) {
            return renderGraph(arena, graph.handle(), engine, formats);
        }
    }

    public String renderSvg(NativeGraph graph) {
        return new String(render(graph, "svg"), StandardCharsets.UTF_8);
    }

    public byte[] renderPng(NativeGraph graph) {
        return render(graph, "png");
    }

    public byte[] renderPdf(NativeGraph graph) {
        return render(graph, "pdf");
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            int rc = (int) GV_FREE_CONTEXT.invokeExact(gvc);
        } catch (Throwable t) {
            throw new GraphvizException("gvFreeContext() failed", t);
        }
    }

    // ---- internals -------------------------------------------------------

    /** Lay out, render each format, then free the layout. Does NOT close the graph. */
    private Map<String, byte[]> renderGraph(Arena arena, MemorySegment g, String engine, List<String> formats) {
        layout(g, engine, arena);
        try {
            Map<String, byte[]> out = new LinkedHashMap<>();
            byte[] svgForRaster = null; // produced once if several raster formats are requested
            for (String fmt : formats) {
                String f = fmt.toLowerCase(Locale.ROOT);
                if (!NATIVE_RASTER && RASTER_VIA_JSVG.contains(f)) {
                    // Render dependency-free SVG natively, rasterize in-JVM via jSVG.
                    // RasterRenderer (and therefore jSVG) is only referenced here,
                    // so it stays optional and is class-loaded lazily on first raster use.
                    if (svgForRaster == null) {
                        svgForRaster = renderOne(arena, g, "svg");
                    }
                    out.put(fmt, RasterRenderer.toRaster(svgForRaster, f, rasterScale));
                } else if (!NATIVE_PDF && f.equals("pdf")) {
                    // Produce a vector PDF via jSVG + PDFBox from natively-rendered
                    // SVG. We deliberately do NOT attempt a native `pdf` device
                    // first: on a library without it, that failed render leaves the
                    // GVC context dirty and breaks the SVG render that follows.
                    // Set -Dgraphviz.pdf.native=true to use a native pdf device.
                    if (svgForRaster == null) {
                        svgForRaster = renderOne(arena, g, "svg");
                    }
                    out.put(fmt, PdfRenderer.toPdf(svgForRaster));
                } else {
                    out.put(fmt, renderOne(arena, g, fmt));
                }
            }
            return out;
        } finally {
            freeLayout(g);
        }
    }

    private MemorySegment parse(Arena arena, String dot) {
        MemorySegment g;
        try {
            g = (MemorySegment) AG_MEMREAD.invokeExact(arena.allocateFrom(dot));
        } catch (Throwable t) {
            throw new GraphvizException("agmemread() failed", t);
        }
        if (g.address() == 0) {
            throw new GraphvizException("Failed to parse DOT source");
        }
        return g;
    }

    private void layout(MemorySegment g, String engine, Arena arena) {
        int rc;
        try {
            rc = (int) GV_LAYOUT.invokeExact(gvc, g, arena.allocateFrom(engine));
        } catch (Throwable t) {
            throw new GraphvizException("gvLayout() failed: engine=" + engine, t);
        }
        if (rc != 0) {
            throw new GraphvizException("Layout failed: engine=" + engine + ", rc=" + rc);
        }
    }

    private byte[] renderOne(Arena arena, MemorySegment g, String format) {
        try {
            MemorySegment outPtr = arena.allocate(ADDRESS);
            MemorySegment outLen = arena.allocate(JAVA_INT);
            int rc = (int) GV_RENDER_DATA.invokeExact(
                    gvc, g, arena.allocateFrom(format), outPtr, outLen);
            if (rc != 0) {
                throw new GraphvizException("Render failed: format=" + format + ", rc=" + rc);
            }
            MemorySegment data = outPtr.get(ADDRESS, 0);
            int len = outLen.get(JAVA_INT, 0);
            if (data.address() == 0 || len < 0) {
                throw new GraphvizException("Render produced no data: format=" + format);
            }
            try {
                // gvRenderData returns a native buffer; reinterpret to its real
                // length, copy out, then hand it back to Graphviz to free.
                return data.reinterpret(len).toArray(JAVA_BYTE);
            } finally {
                GV_FREE_RENDER_DATA.invokeExact(data);
            }
        } catch (GraphvizException e) {
            throw e;
        } catch (Throwable t) {
            throw new GraphvizException("Render failed: format=" + format, t);
        }
    }

    private void freeLayout(MemorySegment g) {
        try {
            int rc = (int) GV_FREE_LAYOUT.invokeExact(gvc, g);
        } catch (Throwable ignored) {
            // best effort; never masks an in-flight failure
        }
    }

    private static void agcloseQuietly(MemorySegment g) {
        try {
            int rc = (int) AG_CLOSE.invokeExact(g);
        } catch (Throwable ignored) {
            // best effort
        }
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Graphviz context is closed");
        }
    }

    /** Unchecked error for any Graphviz/native failure. */
    public static final class GraphvizException extends RuntimeException {
        public GraphvizException(String message) {
            super(message);
        }

        public GraphvizException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}