package com.manticore.graphviz;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Smoke tests for {@link Graphviz}. Tests that touch the native library are
 * skipped (not failed) when {@code libgvc} is unavailable, so the suite stays
 * green on machines without Graphviz installed.
 *
 * <p>The JVM must allow native access for FFM, e.g. run with
 * {@code --enable-native-access=ALL-UNNAMED}.
 */
class GraphvizTest {

    private static final String DIGRAPH = "digraph { a -> b -> c; a -> c; }";

    // PNG signature: 89 50 4E 47 0D 0A 1A 0A
    private static final byte[] PNG_MAGIC = {
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A
    };

    private static boolean nativeAvailable;

    @BeforeAll
    static void probe() {
        try (Graphviz gv = new Graphviz()) {
            gv.renderSvg("digraph { x }");
            nativeAvailable = true;
        } catch (Throwable t) {
            nativeAvailable = false;
        }
    }

    @Test
    void rendersSvg() {
        assumeTrue(nativeAvailable, "libgvc not available");
        try (Graphviz gv = new Graphviz()) {
            String svg = gv.renderSvg(DIGRAPH);
            assertTrue(svg.contains("<svg"), "expected SVG root element");
            assertTrue(svg.contains("</svg>"), "expected closing SVG tag");
        }
    }

    @Test
    void rendersPngWithMagicBytes() {
        assumeTrue(nativeAvailable, "libgvc not available");
        try (Graphviz gv = new Graphviz()) {
            byte[] png = gv.renderPng(DIGRAPH);
            assertTrue(png.length > PNG_MAGIC.length, "PNG too small");
            assertArrayEquals(PNG_MAGIC, Arrays.copyOf(png, PNG_MAGIC.length),
                    "missing PNG signature (is the Cairo/Pango plugin present?)");
        }
    }

    @Test
    void rendersPdfWithHeader() {
        assumeTrue(nativeAvailable, "libgvc not available");
        try (Graphviz gv = new Graphviz()) {
            byte[] pdf = gv.renderPdf(DIGRAPH);
            assertTrue(pdf.length > 5, "PDF too small");
            String head = new String(pdf, 0, 5, StandardCharsets.US_ASCII);
            assertEquals("%PDF-", head, "missing PDF header");
        }
    }

    @Test
    void renderManyReusesLayout() {
        assumeTrue(nativeAvailable, "libgvc not available");
        try (Graphviz gv = new Graphviz()) {
            Map<String, byte[]> out = gv.renderMany(DIGRAPH, Graphviz.DOT, List.of("svg", "png"));
            assertEquals(2, out.size());
            assertTrue(out.get("svg").length > 0);
            assertTrue(out.get("png").length > 0);
        }
    }

    @Test
    void invalidDotThrows() {
        assumeTrue(nativeAvailable, "libgvc not available");
        try (Graphviz gv = new Graphviz()) {
            assertThrows(Graphviz.GraphvizException.class,
                    () -> gv.renderSvg("@@@ this is not a graph @@@"));
        }
    }

    @Test
    void renderingAfterCloseFails() {
        assumeTrue(nativeAvailable, "libgvc not available");
        Graphviz gv = new Graphviz();
        gv.close();
        assertThrows(IllegalStateException.class, () -> gv.renderSvg(DIGRAPH));
    }

    @Test
    void nativeGraphRenders() {
        assumeTrue(nativeAvailable, "libgvc not available");
        try (Graphviz gv = new Graphviz();
             NativeGraph g = NativeGraph.directed("G")) {
            g.graphAttr("rankdir", "LR");
            g.nodeDefault("shape", "box");
            NativeGraph.Node a = g.node("a").set("label", "Start");
            NativeGraph.Node b = g.node("b");
            g.edge(a, b).set("label", "next");
            g.edge("b", "c");

            String svg = gv.renderSvg(g);
            assertTrue(svg.contains("<svg"), "expected SVG markup");
            assertTrue(svg.contains("Start"), "node label should appear in output");

            // Re-render the same graph (layout is freed between renders).
            byte[] png = gv.renderPng(g);
            assertArrayEquals(PNG_MAGIC, Arrays.copyOf(png, PNG_MAGIC.length));
        }
    }

    @Test
    void clustersAndHtmlLabelsRender() {
        assumeTrue(nativeAvailable, "libgvc not available");
        try (Graphviz gv = new Graphviz();
             NativeGraph g = NativeGraph.directed("G")) {
            g.nodeDefault("shape", "box");
            NativeGraph.Subgraph c = g.cluster("UBA");
            c.attr("style", "rounded").attr("color", "#030146");
            c.node("load").htmlLabel("<b>LOAD</b>");
            c.edge("load", "transform");
            g.edge("transform", "report");

            String svg = gv.renderSvg(g);
            assertTrue(svg.contains("<svg"), "expected SVG markup");
            // cluster bounding box is emitted as a <polygon> inside a cluster group
            assertTrue(svg.contains("cluster"), "expected a cluster group in the SVG");
        }
    }

    @Test
    void dotBuilderEscapesAndRenders() {
        String dot = DotGraph.directed("G")
                .graphAttr("rankdir", "LR")
                .nodeDefault("shape", "box")
                .node("start", Map.of("label", "Start \"here\""))
                .edge("start", "next node", Map.of("label", "go"))
                .toDot();

        assertTrue(dot.startsWith("digraph G {"), "unexpected header: " + dot);
        assertTrue(dot.contains("\\\"here\\\""), "embedded quote not escaped");
        assertTrue(dot.contains("\"next node\""), "id with space not quoted");

        assumeTrue(nativeAvailable, "libgvc not available");
        try (Graphviz gv = new Graphviz()) {
            assertTrue(gv.renderSvg(dot).contains("<svg"));
        }
    }
}
