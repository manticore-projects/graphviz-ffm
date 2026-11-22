package com.manticore.graphviz;

import com.github.weisj.jsvg.SVGDocument;
import com.github.weisj.jsvg.parser.LoaderContext;
import com.github.weisj.jsvg.parser.SVGLoader;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import javax.imageio.ImageIO;

/**
 * Rasterizes Graphviz SVG output to a {@link BufferedImage} or PNG entirely in
 * the JVM, using <a href="https://github.com/weisJ/jsvg">jSVG</a>.
 *
 * <p>This is the lightweight alternative to a Cairo/Pango native build: render
 * {@code svg} from a {@link Graphviz} context (which needs no external native
 * libraries) and turn it into pixels here. It keeps the bundled
 * {@code libgraphvizjni} free of the GLib/Cairo/Pango/HarfBuzz/fontconfig chain.
 *
 * <p><b>Optional dependency.</b> jSVG is declared {@code compileOnly}, so it is
 * <i>not</i> pulled in transitively. To use this class, add it yourself:
 * <pre>{@code  implementation 'com.github.weisj:jsvg:2.0.1' }</pre>
 * If jSVG is absent at runtime, the first use of this class throws
 * {@link NoClassDefFoundError}. The rest of the library does not reference it.
 *
 * <p><b>Fonts.</b> Without the Pango plugin Graphviz lays out text using
 * built-in metric estimates (Times/Helvetica/Courier families) and jSVG renders
 * with AWT fonts, so exotic fonts may shift glyph positions slightly. For
 * typical diagrams this is not noticeable; install the diagram's font for best
 * fidelity.
 *
 * <p>Instances are not created; all methods are static. A new jSVG
 * {@link SVGLoader} is used per call (it is not thread-safe and cheap to make).
 */
public final class RasterRenderer {

    private RasterRenderer() {}

    /**
     * Rasterizes SVG bytes to an ARGB image, scaled uniformly by {@code scale}
     * relative to the SVG's intrinsic size (1.0 = native size, 2.0 = 2x, ...).
     */
    public static BufferedImage toImage(byte[] svg, double scale) {
        return rasterize(svg, scale, false);
    }

    /** Rasterizes a UTF-8 SVG string. See {@link #toImage(byte[], double)}. */
    public static BufferedImage toImage(String svg, double scale) {
        return toImage(svg.getBytes(StandardCharsets.UTF_8), scale);
    }

    /**
     * Rasterizes SVG bytes and encodes the result with the {@link ImageIO}
     * writer for {@code format} (e.g. {@code "png"}, {@code "jpg"}, {@code "gif"},
     * {@code "bmp"}). Opaque formats (jpg/jpeg/bmp) are flattened onto a white
     * background since they cannot store transparency.
     */
    public static byte[] toRaster(byte[] svg, String format, double scale) {
        String fmt = format.toLowerCase(java.util.Locale.ROOT);
        boolean opaque = fmt.equals("jpg") || fmt.equals("jpeg") || fmt.equals("bmp");
        BufferedImage img = rasterize(svg, scale, opaque);
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        try {
            if (!ImageIO.write(img, fmt, out)) {
                throw new Graphviz.GraphvizException("no ImageIO writer registered for format: " + fmt);
            }
        } catch (IOException e) {
            throw new Graphviz.GraphvizException("failed to encode " + fmt, e);
        }
        return out.toByteArray();
    }

    /** Rasterizes SVG bytes and encodes the result as a PNG. */
    public static byte[] toPng(byte[] svg, double scale) {
        return toRaster(svg, "png", scale);
    }

    private static BufferedImage rasterize(byte[] svg, double scale, boolean opaque) {
        if (scale <= 0) {
            throw new IllegalArgumentException("scale must be > 0, was " + scale);
        }
        SVGDocument doc = parse(svg);
        var size = doc.size(); // jSVG FloatSize: public float width/height
        int w = Math.max(1, (int) Math.ceil(size.width * scale));
        int h = Math.max(1, (int) Math.ceil(size.height * scale));

        int type = opaque ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB;
        BufferedImage img = new BufferedImage(w, h, type);
        Graphics2D g = img.createGraphics();
        try {
            if (opaque) {
                g.setColor(java.awt.Color.WHITE);
                g.fillRect(0, 0, w, h);
            }
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            g.scale(scale, scale);
            doc.render(null, g); // draws at intrinsic size; the transform applies the scale
        } finally {
            g.dispose();
        }
        return img;
    }

    private static SVGDocument parse(byte[] svg) {
        SVGLoader loader = new SVGLoader();
        SVGDocument doc;
        try (InputStream in = new ByteArrayInputStream(relaxTextLayout(svg))) {
            doc = loader.load(in, null, LoaderContext.createDefault());
        } catch (IOException e) {
            throw new Graphviz.GraphvizException("failed to read SVG for rasterization", e);
        }
        if (doc == null) {
            throw new Graphviz.GraphvizException("jSVG could not parse the SVG document");
        }
        return doc;
    }

    /**
     * Strips {@code textLength}/{@code lengthAdjust} attributes from Graphviz SVG
     * {@code <text>} elements. Without the Pango plugin, Graphviz sizes text from
     * built-in metric estimates and writes those widths as {@code textLength};
     * a renderer using real font metrics (jSVG, Batik) then stretches the glyphs
     * to that width, so labels look too wide. Removing the attributes lets the
     * text render at its natural width. Safe (no-op) if the attributes are absent.
     * Useful for the FOP/Batik export path too.
     */
    public static byte[] relaxTextLayout(byte[] svg) {
        String s = new String(svg, StandardCharsets.UTF_8);
        String out = s.replaceAll("\\s+textLength=\"[^\"]*\"", "")
                      .replaceAll("\\s+lengthAdjust=\"[^\"]*\"", "");
        out = stripZeroFractions(out);
        return out.equals(s) ? svg : out.getBytes(StandardCharsets.UTF_8);
    }

    // attribute="value" pairs; text content and free-text attributes are left untouched
    // ("version" also guards the <?xml version="1.0"?> declaration, which must stay "1.0")
    private static final java.util.regex.Pattern ATTRIBUTE =
            java.util.regex.Pattern.compile("(\\s)([\\w:-]+)=\"([^\"]*)\"");
    private static final java.util.regex.Pattern ZERO_FRACTION =
            java.util.regex.Pattern.compile("(\\d)\\.0+(?![0-9])");
    private static final java.util.Set<String> FREE_TEXT_ATTRIBUTES =
            java.util.Set.of("version", "id", "class", "title", "xlink:title", "href", "xlink:href");

    /**
     * Rewrites numbers with an all-zero fraction ({@code 14.00 -> 14}) inside attribute
     * values. Works around a jSVG CSS-lexer bug: {@code convertStringToNumber()} strips
     * leading zeros from the fraction and then calls {@code Long.parseUnsignedLong("")},
     * so every Graphviz {@code font-size="14.00"} fails the whole document with a
     * {@code NumberFormatException}.
     */
    static String stripZeroFractions(String svg) {
        java.util.regex.Matcher m = ATTRIBUTE.matcher(svg);
        StringBuilder sb = new StringBuilder(svg.length());
        while (m.find()) {
            String value = m.group(3);
            if (!FREE_TEXT_ATTRIBUTES.contains(m.group(2))) {
                value = ZERO_FRACTION.matcher(value).replaceAll("$1");
            }
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(
                    m.group(1) + m.group(2) + "=\"" + value + "\""));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}