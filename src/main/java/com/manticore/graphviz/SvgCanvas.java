package com.manticore.graphviz;

import com.github.weisj.jsvg.SVGDocument;
import com.github.weisj.jsvg.parser.LoaderContext;
import com.github.weisj.jsvg.parser.SVGLoader;

import javax.swing.JComponent;
import javax.swing.JViewport;
import javax.swing.Scrollable;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * A Swing component that renders Graphviz SVG as <b>vector</b> via
 * <a href="https://github.com/weisJ/jsvg">jSVG</a> — crisp at any zoom, with no
 * rasterization and no large {@code BufferedImage}. Use this instead of
 * displaying a PNG when you want a zoomable/pannable viewer: a scaled bitmap is
 * always soft, a re-rendered vector never is.
 *
 * <p>Supports zoom (buttons or Ctrl+wheel), pan (drag), fit-to-window and
 * 100%/center. Drop it into a {@code JScrollPane}:
 * <pre>{@code
 * SvgCanvas canvas = new SvgCanvas();
 * canvas.setSvg(gv.render(graph, "svg"));   // raw SVG bytes — do NOT rasterize
 * JScrollPane scroll = new JScrollPane(canvas);
 * // toolbar: zoomIn()/zoomOut()/fitToWindow()/zoomTo100()/center()
 * }</pre>
 *
 * <p>Requires the optional {@code com.github.weisj:jsvg} dependency at runtime.
 */
public class SvgCanvas extends JComponent implements Scrollable {

    private SVGDocument document;
    private double intrinsicW = 1d;
    private double intrinsicH = 1d;
    private double zoom = 1d;
    private Point dragAnchor;

    public SvgCanvas() {
        setOpaque(true);
        setBackground(Color.WHITE);

        MouseAdapter mouse = new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) {
                dragAnchor = e.getPoint();
            }
            @Override public void mouseDragged(MouseEvent e) {
                JViewport vp = viewport();
                if (vp == null || dragAnchor == null) {
                    return;
                }
                Rectangle view = vp.getViewRect();
                view.x += dragAnchor.x - e.getX();
                view.y += dragAnchor.y - e.getY();
                scrollRectToVisible(view);
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
        addMouseWheelListener(e -> {
            if (e.isControlDown()) {
                zoomBy(e.getWheelRotation() < 0 ? 1.1d : 1d / 1.1d);
            } else if (getParent() != null) {
                getParent().dispatchEvent(e); // let the scroll pane scroll
            }
        });
    }

    /** Sets the SVG to display from raw bytes (as returned by {@code Graphviz.render(g, "svg")}). */
    public void setSvg(byte[] svg) {
        SVGLoader loader = new SVGLoader();
        try (InputStream in = new ByteArrayInputStream(RasterRenderer.relaxTextLayout(svg))) {
            this.document = loader.load(in, null, LoaderContext.createDefault());
        } catch (IOException e) {
            throw new IllegalStateException("failed to read SVG", e);
        }
        if (document == null) {
            // jSVG swallows the parser exception and just logs "Could not load SVG";
            // re-parse strictly so the real cause (line/column) reaches the caller.
            throw new IllegalStateException("jSVG could not parse the SVG: " + diagnose(svg));
        }
        var size = document.size();
        intrinsicW = Math.max(1d, size.width);
        intrinsicH = Math.max(1d, size.height);
        revalidate();
        repaint();
    }

    private static String diagnose(byte[] svg) {
        try {
            javax.xml.parsers.DocumentBuilderFactory f = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            f.newDocumentBuilder().parse(new ByteArrayInputStream(svg));
            return "XML is well-formed; jSVG rejected it for another reason (check jSVG version / log formatter)";
        } catch (org.xml.sax.SAXParseException e) {
            String[] lines = new String(svg, StandardCharsets.UTF_8).split("\\R", -1);
            int ln = e.getLineNumber();
            String ctx = ln > 0 && ln <= lines.length ? lines[ln - 1].strip() : "?";
            return e.getMessage() + " at line " + ln + ", column " + e.getColumnNumber() + ": " + ctx;
        } catch (Exception e) {
            return e.toString();
        }
    }

    /** Sets the SVG to display from a UTF-8 string. */
    public void setSvg(String svg) {
        setSvg(svg.getBytes(StandardCharsets.UTF_8));
    }

    public double getZoom() {
        return zoom;
    }

    public void setZoom(double z) {
        zoom = Math.max(0.05d, Math.min(40d, z));
        revalidate();
        repaint();
    }

    public void zoomBy(double factor) {
        setZoom(zoom * factor);
    }

    public void zoomIn() {
        zoomBy(1.25d);
    }

    public void zoomOut() {
        zoomBy(1d / 1.25d);
    }

    public void zoomTo100() {
        setZoom(1d);
    }

    /** Scales so the whole graph fits the current viewport. */
    public void fitToWindow() {
        Dimension extent = viewportExtent();
        if (extent.width <= 0 || extent.height <= 0) {
            return;
        }
        double s = Math.min(extent.width / intrinsicW, extent.height / intrinsicH);
        if (s > 0) {
            setZoom(s);
        }
    }

    /** Centers the (scrolled) content in the viewport. */
    public void center() {
        JViewport vp = viewport();
        if (vp == null) {
            return;
        }
        Dimension view = getPreferredSize();
        Dimension extent = vp.getExtentSize();
        int x = Math.max(0, (view.width - extent.width) / 2);
        int y = Math.max(0, (view.height - extent.height) / 2);
        vp.setViewPosition(new Point(x, y));
    }

    @Override
    public Dimension getPreferredSize() {
        return new Dimension((int) Math.ceil(intrinsicW * zoom), (int) Math.ceil(intrinsicH * zoom));
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setColor(getBackground());
            g2.fillRect(0, 0, getWidth(), getHeight());
            if (document == null) {
                return;
            }
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
            g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            g2.scale(zoom, zoom);
            document.render(this, g2); // vector — sharp at any zoom
        } finally {
            g2.dispose();
        }
    }

    private JViewport viewport() {
        Component c = SwingUtilities.getAncestorOfClass(JViewport.class, this);
        return (c instanceof JViewport) ? (JViewport) c : null;
    }

    private Dimension viewportExtent() {
        JViewport vp = viewport();
        return vp != null ? vp.getExtentSize() : getSize();
    }

    // ---- Scrollable -----------------------------------------------------

    @Override public Dimension getPreferredScrollableViewportSize() {
        return getPreferredSize();
    }

    @Override public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) {
        return 16;
    }

    @Override public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) {
        return orientation == SwingConstants.HORIZONTAL ? visible.width : visible.height;
    }

    @Override public boolean getScrollableTracksViewportWidth() {
        return false;
    }

    @Override public boolean getScrollableTracksViewportHeight() {
        return false;
    }
}
