package com.manticore.graphviz;

import org.junit.jupiter.api.Test;

import java.awt.Font;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests for {@link TextMetrics}: the Java2D measuring (no native library needed)
 * and the wiring of the bundled native {@code java} textlayout plugin.
 */
class TextMetricsTest {

    private static final String FAMILY = Font.SANS_SERIF; // logical font: always available

    @Test
    void emptyTextHasZeroWidth() {
        assertEquals(0d, TextMetrics.width(FAMILY, 14, 0, ""), 1e-9);
    }

    @Test
    void widthScalesLinearlyWithSize() {
        double w10 = TextMetrics.width(FAMILY, 10, 0, "Load transform report");
        double w20 = TextMetrics.width(FAMILY, 20, 0, "Load transform report");
        assertTrue(w10 > 0, "zero width");
        assertEquals(2 * w10, w20, w10 * 0.02, "fractional metrics should scale ~linearly");
    }

    @Test
    void boldIsNotNarrowerThanPlain() {
        double plain = TextMetrics.width(FAMILY, 14, 0, "Load transform report");
        double bold = TextMetrics.width(FAMILY, 14, 1, "Load transform report"); // HTML_BF
        assertTrue(bold >= plain, "bold " + bold + " < plain " + plain);
    }

    @Test
    void registeredAliasResolves() {
        Font font = new Font(FAMILY, Font.PLAIN, 1);
        TextMetrics.registerFont("graphviz-ffm-test-alias", font);
        assertEquals(TextMetrics.width(FAMILY, 14, 0, "abc"),
                     TextMetrics.width("graphviz-ffm-test-alias", 14, 0, "abc"), 1e-6);
    }

    @Test
    void postscriptStandardNamesMapToLogicalFonts() {
        assertEquals(Font.ITALIC | Font.BOLD, TextMetrics.postscriptStandard("Times-BoldItalic").getStyle());
        assertEquals(Font.PLAIN, TextMetrics.postscriptStandard("Times-Roman").getStyle());
        assertEquals(Font.ITALIC, TextMetrics.postscriptStandard("Helvetica-Oblique").getStyle());
        assertTrue(TextMetrics.postscriptStandard("Courier") != null);
        assertEquals(null, TextMetrics.postscriptStandard("Roboto"));
        // Graphviz's default font: bold must be wider than plain (style from the name is applied)
        assertTrue(TextMetrics.width("Times-Bold", 14, 0, "Load transform report")
                           >= TextMetrics.width("Times-Roman", 14, 0, "Load transform report"));
    }

    @Test
    void nativePluginIsWiredWhenBundledLibraryHasIt() {
        boolean hook;
        try {
            hook = Native.LOOKUP.find("gvffm_set_text_measure").isPresent();
        } catch (Throwable t) {
            hook = false;
        }
        assumeTrue(hook, "native library without java textlayout plugin");
        try (Graphviz gv = new Graphviz()) {
            gv.renderSvg("digraph { a [fontname=\"" + FAMILY + "\"] }");
        }
        assertTrue(TextMetrics.isInstalled(), "textlayout upcall not installed");
    }
}