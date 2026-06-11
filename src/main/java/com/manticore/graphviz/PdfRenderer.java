package com.manticore.graphviz;

import com.github.weisj.jsvg.SVGDocument;
import com.github.weisj.jsvg.parser.LoaderContext;
import com.github.weisj.jsvg.parser.SVGLoader;

import de.rototor.pdfbox.graphics2d.PdfBoxGraphics2D;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;

import java.awt.RenderingHints;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Renders Graphviz SVG output to a single-page <b>vector</b> PDF in the JVM,
 * using <a href="https://github.com/weisJ/jsvg">jSVG</a> to draw onto a
 * <a href="https://github.com/rototor/pdfbox-graphics2d">PdfBoxGraphics2D</a>
 * backed by Apache PDFBox. This is the dependency-free alternative to a
 * Cairo/Pango native build for {@code pdf}.
 *
 * <p><b>Optional dependencies.</b> Both are declared {@code compileOnly} and are
 * <i>not</i> pulled in transitively. To use PDF without a Pango native build,
 * add them yourself:
 * <pre>{@code
 *   implementation 'com.github.weisj:jsvg:2.0.1'
 *   implementation 'de.rototor.pdfbox:graphics2d:3.0.5'   // brings Apache PDFBox 3.0.x
 * }</pre>
 * If they are absent at runtime, the first use throws {@link NoClassDefFoundError}.
 * {@link Graphviz} only references this class on the PDF fallback path, so it is
 * class-loaded lazily and stays optional.
 *
 * <p><b>Text.</b> jSVG draws glyphs as vector shapes, so PDF text is drawn (crisp,
 * scalable) but not selectable/searchable. For selectable text and embedded
 * fonts, build the native library with the Cairo/Pango plugin; {@link Graphviz}
 * prefers that path automatically when it is present.
 */
public final class PdfRenderer {

    private PdfRenderer() {}

    /** Renders SVG bytes to a one-page vector PDF sized to the SVG. */
    public static byte[] toPdf(byte[] svg) {
        SVGDocument doc = load(svg);
        var size = doc.size(); // jSVG FloatSize: public float width/height (points)
        float w = Math.max(1f, size.width);
        float h = Math.max(1f, size.height);

        try (PDDocument pdf = new PDDocument()) {
            PDPage page = new PDPage(new PDRectangle(w, h));
            pdf.addPage(page);

            PdfBoxGraphics2D g2d = new PdfBoxGraphics2D(pdf, w, h);
            try {
                g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2d.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
                doc.render(null, g2d); // jSVG paints onto the PDF-backed Graphics2D
            } finally {
                g2d.dispose();
            }

            PDFormXObject form = g2d.getXFormObject();
            try (PDPageContentStream cs = new PDPageContentStream(pdf, page)) {
                cs.drawForm(form); // PdfBoxGraphics2D maps top-left Java2D -> upright PDF
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            pdf.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new Graphviz.GraphvizException("failed to write PDF", e);
        }
    }

    /** Renders a UTF-8 SVG string to a one-page vector PDF. */
    public static byte[] toPdf(String svg) {
        return toPdf(svg.getBytes(StandardCharsets.UTF_8));
    }

    private static SVGDocument load(byte[] svg) {
        SVGLoader loader = new SVGLoader();
        SVGDocument doc;
        try (InputStream in = new ByteArrayInputStream(svg)) {
            doc = loader.load(in, null, LoaderContext.createDefault());
        } catch (IOException e) {
            throw new Graphviz.GraphvizException("failed to read SVG for PDF rendering", e);
        }
        if (doc == null) {
            throw new Graphviz.GraphvizException("jSVG could not parse the SVG document");
        }
        return doc;
    }
}