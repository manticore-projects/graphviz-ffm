package com.manticore.graphviz;

import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.GraphicsEnvironment;
import java.awt.font.FontRenderContext;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Font metrics for Graphviz layout, measured with Java2D.
 *
 * <p>The bundled native library contains a {@code textlayout} plugin that calls
 * back into this class (via an FFM upcall) whenever Graphviz needs the width of
 * a label. Measuring with Java2D — the same font engine jSVG uses to draw the
 * SVG — means node sizes match the rendered text, for any font the JVM knows,
 * without Pango/fontconfig/freetype in the native library.
 *
 * <p>Fonts not installed on the host (e.g. Roboto on a minimal server) must be
 * registered before rendering, otherwise Java2D falls back to its logical
 * {@code Dialog} font for both measuring and drawing:
 * <pre>{@code
 * try (InputStream in = MyApp.class.getResourceAsStream("/fonts/Roboto-Regular.ttf")) {
 *     TextMetrics.registerFont(in);
 * }
 * }</pre>
 * Registration goes through {@link GraphicsEnvironment#registerFont(Font)}, so
 * jSVG (and anything else in the JVM) then draws with the same face.
 *
 * <p>Against a system {@code libgvc} (no {@code gvffm_set_text_measure} symbol)
 * this class is inert and Graphviz uses its own text layout.
 */
public final class TextMetrics {

    private static final Logger LOGGER = Logger.getLogger(TextMetrics.class.getName());

    // Graphviz HTML-label font flags (lib/common/textspan.h)
    private static final int HTML_BF = 1;
    private static final int HTML_IF = 1 << 1;

    // unhinted, fractional metrics: layout-independent advances in points
    private static final FontRenderContext FRC = new FontRenderContext(null, true, true);

    /** Explicit name → font registrations (lower-cased keys), size 1. */
    private static final Map<String, Font> REGISTERED = new ConcurrentHashMap<>();
    /** Resolved (name, flags) → font, size 1. */
    private static final Map<String, Font> RESOLVED = new ConcurrentHashMap<>();
    /** Families already reported as unresolved (log once each). */
    private static final Set<String> UNRESOLVED = ConcurrentHashMap.newKeySet();

    private static volatile boolean installed;

    private TextMetrics() {
    }

    // ---- public API -----------------------------------------------------

    /**
     * Registers a font under its family, face and PostScript names (e.g.
     * "Roboto", "Roboto Medium", "Roboto-Medium") and with the JVM's
     * {@link GraphicsEnvironment}, so jSVG renders with it as well.
     */
    public static void registerFont(Font font) {
        GraphicsEnvironment.getLocalGraphicsEnvironment().registerFont(font);
        Font base = font.deriveFont(1f);
        put(base.getFamily(Locale.ROOT), base, false);
        put(base.getFontName(Locale.ROOT), base, true);
        put(base.getPSName(), base, true);
        RESOLVED.clear();
    }

    /** Loads a TrueType/OpenType font from a stream (e.g. a classpath resource) and registers it. */
    public static Font registerFont(InputStream ttf) throws IOException, FontFormatException {
        Font font = Font.createFont(Font.TRUETYPE_FONT, ttf);
        registerFont(font);
        return font;
    }

    /** Registers {@code font} under an additional name, e.g. a Graphviz {@code fontname} alias. */
    public static void registerFont(String name, Font font) {
        registerFont(font);
        put(name, font.deriveFont(1f), true);
    }

    /**
     * Width in points of {@code text} set in the Graphviz font {@code fontname}
     * at {@code size} points; exactly what the textlayout plugin reports to
     * Graphviz. {@code flags} are Graphviz HTML font flags (1 = bold, 2 = italic).
     */
    public static double width(String fontname, double size, int flags, String text) {
        Font font = resolve(fontname, flags).deriveFont((float) size);
        return font.getStringBounds(text, FRC).getWidth();
    }

    /** True once the native textlayout plugin has been wired to this class. */
    public static boolean isInstalled() {
        return installed;
    }

    // ---- native hook ----------------------------------------------------

    /**
     * Installs the FFM upcall into the native library. Idempotent; returns
     * false (and changes nothing) if the library has no textlayout hook.
     */
    static synchronized boolean install() {
        if (installed) {
            return true;
        }
        var setter = Native.LOOKUP.find("gvffm_set_text_measure");
        if (setter.isEmpty()) {
            LOGGER.fine("native library has no java textlayout plugin; using Graphviz's own text layout");
            return false;
        }
        try {
            MethodHandle target = MethodHandles.lookup().findStatic(TextMetrics.class, "measure",
                                                                    MethodType.methodType(int.class, MemorySegment.class, double.class, int.class,
                                                                                          MemorySegment.class, MemorySegment.class));
            FunctionDescriptor fd = FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_DOUBLE, JAVA_INT, ADDRESS, ADDRESS);
            // Arena.global(): the stub must outlive every Graphviz context
            MemorySegment stub = Native.LINKER.upcallStub(target, fd, Arena.global());
            MethodHandle set = Native.LINKER.downcallHandle(setter.get(), FunctionDescriptor.ofVoid(ADDRESS));
            set.invokeExact(stub);
            installed = true;
            return true;
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "could not install Java2D text metrics; using Graphviz's own text layout", t);
            return false;
        }
    }

    /**
     * Upcall target: {@code int measure(const char*, double, int, const char*, double*)}.
     * Must never throw — an exception escaping an upcall terminates the JVM.
     */
    @SuppressWarnings("unused")
    private static int measure(MemorySegment fontname, double size, int flags,
                               MemorySegment text, MemorySegment outWidth) {
        try {
            String name = fontname.reinterpret(Long.MAX_VALUE).getString(0);
            String str = text.reinterpret(Long.MAX_VALUE).getString(0);
            double w = width(name, size, flags, str);
            outWidth.reinterpret(JAVA_DOUBLE.byteSize()).set(JAVA_DOUBLE, 0, w);
            return 1;
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "text measurement failed; Graphviz falls back to its estimate", t);
            return 0;
        }
    }

    // ---- font resolution ------------------------------------------------

    private static void put(String name, Font font, boolean overwrite) {
        if (name == null || name.isBlank()) {
            return;
        }
        String key = name.toLowerCase(Locale.ROOT);
        if (overwrite) {
            REGISTERED.put(key, font);
        } else {
            REGISTERED.putIfAbsent(key, font);
        }
    }

    /**
     * The PostScript standard families Graphviz uses by default ("Times-Roman" is
     * its default fontname) mapped to Java2D logical fonts. Graphviz's SVG renderer
     * writes these as generic families ({@code font-family="Times,serif"}), which
     * jSVG resolves to the same logical fonts, so measuring and drawing agree.
     * Returns null for anything else.
     */
    static Font postscriptStandard(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        String logical;
        if (n.startsWith("times") || n.startsWith("newcenturyschlbk") || n.startsWith("palatino")
                    || n.startsWith("bookman") || n.equals("serif")) {
            logical = Font.SERIF;
        } else if (n.startsWith("helvetica") || n.startsWith("arial") || n.startsWith("avantgarde")
                           || n.equals("sans") || n.equals("sans-serif")) {
            logical = Font.SANS_SERIF;
        } else if (n.startsWith("courier") || n.equals("monospace")) {
            logical = Font.MONOSPACED;
        } else {
            return null;
        }
        // a real installed family wins over the logical stand-in (e.g. Arial on a desktop)
        String family = name.split("-", 2)[0];
        Font installed = new Font(family, Font.PLAIN, 1);
        boolean real = !Font.DIALOG.equals(installed.getFamily(Locale.ROOT));
        int style = (n.contains("bold") || n.contains("demi") ? Font.BOLD : 0)
                            | (n.contains("italic") || n.contains("oblique") ? Font.ITALIC : 0);
        return new Font(real ? installed.getFamily(Locale.ROOT) : logical, style, 1);
    }

    static Font resolve(String fontname, int flags) {
        String name = fontname == null ? "" : fontname.trim();
        return RESOLVED.computeIfAbsent(name + '\u0000' + flags, k -> lookup(name, flags));
    }

    private static Font lookup(String name, int flags) {
        int style = ((flags & HTML_BF) != 0 ? Font.BOLD : 0) | ((flags & HTML_IF) != 0 ? Font.ITALIC : 0);
        Font font = REGISTERED.get(name.toLowerCase(Locale.ROOT));
        if (font == null) {
            font = postscriptStandard(name);
            if (font != null) {
                // the style is part of the PostScript name; HTML flags may add to it
                style |= font.getStyle();
                font = font.deriveFont(Font.PLAIN);
            }
        }
        if (font == null) {
            // installed family or face name; Java2D yields its logical Dialog font when unknown
            font = new Font(name, Font.PLAIN, 1);
            if (Font.DIALOG.equals(font.getFamily(Locale.ROOT)) && !Font.DIALOG.equalsIgnoreCase(name)
                        && UNRESOLVED.add(name)) {
                LOGGER.warning("font '" + name + "' is not available to Java2D; measuring (and jSVG drawing) "
                                       + "falls back to Dialog. Install it or register it via TextMetrics.registerFont().");
            }
        }
        if (style != Font.PLAIN) {
            // prefer a real bold/italic face of the family, else let Java2D synthesize it
            Font styled = new Font(font.getFamily(Locale.ROOT), style, 1);
            font = styled.getFamily(Locale.ROOT).equals(font.getFamily(Locale.ROOT)) ? styled : font.deriveFont(style);
        }
        return font;
    }
}