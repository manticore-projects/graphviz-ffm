package com.manticore.graphviz;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import com.manticore.graphviz.Graphviz.GraphvizException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

/**
 * Builds a Graphviz graph directly in memory through cgraph
 * ({@code agopen}/{@code agnode}/{@code agedge}/{@code agattr}/{@code agsubg}),
 * avoiding a round-trip through DOT text and its parse step. Pass the result to
 * {@link Graphviz#render(NativeGraph, String)}.
 *
 * <p>Supports {@linkplain #cluster(String) clusters} (boxed, labelled
 * subgraphs) and HTML-like labels ({@link Node#htmlLabel(String)}), in addition
 * to plain attributes.
 *
 * <p>The graph owns its nodes, edges and subgraphs; they stay valid until
 * {@link #close()} ({@code agclose}). Rendering does not close the graph, so it
 * can be rendered to several formats or mutated and re-rendered.
 *
 * <p><b>Thread-safety:</b> not thread-safe. Do not mutate a graph while another
 * thread renders it, and build each graph on a single thread.
 *
 * <pre>{@code
 * try (Graphviz gv = new Graphviz();
 *      NativeGraph g = NativeGraph.directed("G")) {
 *     g.nodeDefault("shape", "box");
 *     NativeGraph.Subgraph uba = g.cluster("UBA Nigeria");
 *     uba.attr("style", "rounded").attr("color", "#030146");
 *     uba.node("load").htmlLabel("<b>LOAD</b><br/><font point-size='9'>cfe.stage</font>");
 *     uba.edge("load", "transform");
 *     byte[] svg = gv.render(g, "svg");
 * }
 * }</pre>
 */
public final class NativeGraph implements AutoCloseable {

  // Agdesc_t is a handful of 1-bit fields packed into a single unsigned int.
  private static final MemoryLayout AGDESC = MemoryLayout.structLayout(JAVA_INT);

  // cgraph object kinds (cgraph.h): AGRAPH, AGNODE, AGEDGE(==AGOUTEDGE).
  private static final int AGNODE = 1;
  private static final int AGEDGE = 2;

  // Predefined graph descriptors, read by value from the library globals.
  private static final MemorySegment DESC_DIRECTED = Native.global("Agdirected", AGDESC.byteSize());
  private static final MemorySegment DESC_STRICT_DIRECTED = Native.global("Agstrictdirected", AGDESC.byteSize());
  private static final MemorySegment DESC_UNDIRECTED = Native.global("Agundirected", AGDESC.byteSize());
  private static final MemorySegment DESC_STRICT_UNDIRECTED = Native.global("Agstrictundirected", AGDESC.byteSize());

  private static final FunctionDescriptor SET_FD = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS);

  private static final MethodHandle AG_OPEN = Native.downcall(
    "agopen",
    FunctionDescriptor.of(ADDRESS, ADDRESS, AGDESC, ADDRESS)
  );
  private static final MethodHandle AG_SUBG = Native.downcall(
    "agsubg",
    FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT)
  );
  private static final MethodHandle AG_NODE = Native.downcall(
    "agnode",
    FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT)
  );
  private static final MethodHandle AG_EDGE = Native.downcall(
    "agedge",
    FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT)
  );
  private static final MethodHandle AG_CLOSE = Native.downcall("agclose", FunctionDescriptor.of(JAVA_INT, ADDRESS));
  // 12.x prefers the *_text variants; fall back to legacy names on older libs.
  private static final MethodHandle AG_ATTR = Native.downcallEither(
    FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS),
    "agattr_text",
    "agattr"
  );
  private static final MethodHandle AG_SAFE_SET = Native.downcallEither(SET_FD, "agsafeset_text", "agsafeset");
  private static final MethodHandle AG_SET = Native.downcall(
    "agset",
    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
  );
  private static final MethodHandle AG_STRDUP_HTML = Native.downcall(
    "agstrdup_html",
    FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS)
  );
  // agsafeset_html exists only on newer Graphviz; resolved lazily — null means
  // fall back to the legacy agstrdup_html + agset path.
  private static MethodHandle agSafeSetHtml;
  private static boolean htmlResolved;

  private final MemorySegment graph;
  private boolean closed;

  private NativeGraph(MemorySegment desc, String name) {
    MemorySegment g;
    try (Arena a = Arena.ofConfined()) {
      g = (MemorySegment) AG_OPEN.invokeExact(a.allocateFrom(name), desc, MemorySegment.NULL);
    } catch (Throwable t) {
      throw new GraphvizException("agopen() failed", t);
    }
    if (g.address() == 0) {
      throw new GraphvizException("agopen() returned NULL");
    }
    this.graph = g;
  }

  public static NativeGraph directed(String name) {
    return new NativeGraph(DESC_DIRECTED, name);
  }

  public static NativeGraph strictDirected(String name) {
    return new NativeGraph(DESC_STRICT_DIRECTED, name);
  }

  public static NativeGraph undirected(String name) {
    return new NativeGraph(DESC_UNDIRECTED, name);
  }

  public static NativeGraph strictUndirected(String name) {
    return new NativeGraph(DESC_STRICT_UNDIRECTED, name);
  }

  /** Set a graph-level attribute, e.g. {@code rankdir=LR}. */
  public NativeGraph graphAttr(String name, String value) {
    setText(graph, name, value);
    return this;
  }

  /** Declare a default attribute applied to all nodes, e.g. {@code shape=box}. */
  public NativeGraph nodeDefault(String name, String value) {
    declareDefault(AGNODE, name, value);
    return this;
  }

  /** Declare a default attribute applied to all edges. */
  public NativeGraph edgeDefault(String name, String value) {
    declareDefault(AGEDGE, name, value);
    return this;
  }

  /** Create (or look up) a node by name in the root graph. */
  public Node node(String name) {
    return makeNode(graph, name);
  }

  /** Create an anonymous edge between two nodes in the root graph. */
  public Edge edge(Node tail, Node head) {
    return makeEdge(graph, tail, head);
  }

  /** Convenience: create/look up both endpoints by name and connect them. */
  public Edge edge(String tail, String head) {
    return edge(node(tail), node(head));
  }

  /** Create (or look up) a named subgraph in the root graph. */
  public Subgraph subgraph(String name) {
    return new Subgraph(this, makeSubg(name));
  }

  /**
   * Create (or look up) a cluster — a boxed, labelled subgraph. The Graphviz
   * name is forced to start with {@code cluster_} (required for cluster
   * rendering) and the human-readable {@code label} is set on it.
   */
  public Subgraph cluster(String label) {
    String safe = label.replaceAll("[^A-Za-z0-9_]", "_");
    Subgraph c = new Subgraph(this, makeSubg("cluster_" + safe));
    c.attr("label", label);
    return c;
  }

  /** Package-private: the underlying {@code Agraph_t*} for the renderer. */
  MemorySegment handle() {
    requireOpen();
    return graph;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      int rc = (int) AG_CLOSE.invokeExact(graph);
    } catch (Throwable t) {
      throw new GraphvizException("agclose() failed", t);
    }
  }

  // ---- internals (also used by Subgraph) ------------------------------

  private MemorySegment makeSubg(String name) {
    requireOpen();
    MemorySegment s;
    try (Arena a = Arena.ofConfined()) {
      s = (MemorySegment) AG_SUBG.invokeExact(graph, a.allocateFrom(name), 1);
    } catch (Throwable t) {
      throw new GraphvizException("agsubg() failed: " + name, t);
    }
    if (s.address() == 0) {
      throw new GraphvizException("agsubg() returned NULL: " + name);
    }
    return s;
  }

  private Node makeNode(MemorySegment scope, String name) {
    requireOpen();
    MemorySegment n;
    try (Arena a = Arena.ofConfined()) {
      n = (MemorySegment) AG_NODE.invokeExact(scope, a.allocateFrom(name), 1);
    } catch (Throwable t) {
      throw new GraphvizException("agnode() failed: " + name, t);
    }
    if (n.address() == 0) {
      throw new GraphvizException("agnode() returned NULL: " + name);
    }
    return new Node(this, n);
  }

  private Edge makeEdge(MemorySegment scope, Node tail, Node head) {
    requireOpen();
    MemorySegment e;
    try {
      e = (MemorySegment) AG_EDGE.invokeExact(scope, tail.ptr, head.ptr, MemorySegment.NULL, 1);
    } catch (Throwable t) {
      throw new GraphvizException("agedge() failed", t);
    }
    if (e.address() == 0) {
      throw new GraphvizException("agedge() returned NULL");
    }
    return new Edge(this, e);
  }

  private void declareDefault(int kind, String name, String value) {
    requireOpen();
    try (Arena a = Arena.ofConfined()) {
      MemorySegment sym = (MemorySegment) AG_ATTR.invokeExact(graph, kind, a.allocateFrom(name), a.allocateFrom(value));
    } catch (Throwable t) {
      throw new GraphvizException("agattr() failed: " + name, t);
    }
  }

  void setText(MemorySegment obj, String name, String value) {
    requireOpen();
    try (Arena a = Arena.ofConfined()) {
      int rc = (int) AG_SAFE_SET.invokeExact(obj, a.allocateFrom(name), a.allocateFrom(value), a.allocateFrom(""));
    } catch (Throwable t) {
      throw new GraphvizException("agsafeset() failed: " + name, t);
    }
  }

  void setHtml(MemorySegment obj, String name, String html) {
    requireOpen();
    try (Arena a = Arena.ofConfined()) {
      MethodHandle nativeSetter = htmlSetter();
      if (nativeSetter != null) {
        // Newer Graphviz: declare + set an HTML-flagged value in one call.
        int rc = (int) nativeSetter.invokeExact(obj, a.allocateFrom(name), a.allocateFrom(html), a.allocateFrom(""));
      } else {
        // Legacy path for libs without agsafeset_html: declare the attribute,
        // then overwrite it with an HTML-interned string. agstrdup_html marks
        // the string as HTML and agset preserves that on these older builds.
        int rc1 = (int) AG_SAFE_SET.invokeExact(obj, a.allocateFrom(name), a.allocateFrom(""), a.allocateFrom(""));
        MemorySegment htmlStr = (MemorySegment) AG_STRDUP_HTML.invokeExact(graph, a.allocateFrom(html));
        int rc2 = (int) AG_SET.invokeExact(obj, a.allocateFrom(name), htmlStr);
      }
    } catch (Throwable t) {
      throw new GraphvizException("setHtml() failed: " + name, t);
    }
  }

  private static MethodHandle htmlSetter() {
    if (!htmlResolved) {
      htmlResolved = true;
      agSafeSetHtml = Native.LOOKUP.find("agsafeset_html")
        .map(sym -> Native.LINKER.downcallHandle(sym, SET_FD))
        .orElse(null); // null => legacy agstrdup_html + agset path
    }
    return agSafeSetHtml;
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("NativeGraph is closed");
    }
  }

  /** A named subgraph; if its name starts with {@code cluster}, it renders boxed. */
  public static final class Subgraph {

    private final NativeGraph owner;
    private final MemorySegment seg;

    Subgraph(NativeGraph owner, MemorySegment seg) {
      this.owner = owner;
      this.seg = seg;
    }

    /** Set an attribute on the subgraph itself (label, style, color, bgcolor...). */
    public Subgraph attr(String name, String value) {
      owner.setText(seg, name, value);
      return this;
    }

    /** Set an HTML-like attribute on the subgraph (e.g. an HTML label). */
    public Subgraph htmlAttr(String name, String html) {
      owner.setHtml(seg, name, html);
      return this;
    }

    /** Create (or look up) a node as a member of this subgraph. */
    public Node node(String name) {
      return owner.makeNode(seg, name);
    }

    public Edge edge(Node tail, Node head) {
      return owner.makeEdge(seg, tail, head);
    }

    public Edge edge(String tail, String head) {
      return edge(node(tail), node(head));
    }
  }

  /** A node handle returned by {@link #node(String)}. */
  public static final class Node {

    final MemorySegment ptr;
    private final NativeGraph owner;

    Node(NativeGraph owner, MemorySegment ptr) {
      this.owner = owner;
      this.ptr = ptr;
    }

    public Node set(String name, String value) {
      owner.setText(ptr, name, value);
      return this;
    }

    /** Set an HTML-like attribute (markup, no surrounding angle brackets). */
    public Node setHtml(String name, String html) {
      owner.setHtml(ptr, name, html);
      return this;
    }

    /** Convenience for {@code setHtml("label", html)}. */
    public Node htmlLabel(String html) {
      return setHtml("label", html);
    }
  }

  /** An edge handle returned by {@link #edge}. */
  public static final class Edge {

    final MemorySegment ptr;
    private final NativeGraph owner;

    Edge(NativeGraph owner, MemorySegment ptr) {
      this.owner = owner;
      this.ptr = ptr;
    }

    public Edge set(String name, String value) {
      owner.setText(ptr, name, value);
      return this;
    }

    public Edge setHtml(String name, String html) {
      owner.setHtml(ptr, name, html);
      return this;
    }

    public Edge htmlLabel(String html) {
      return setHtml("label", html);
    }
  }
}
