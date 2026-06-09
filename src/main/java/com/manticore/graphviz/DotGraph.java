package com.manticore.graphviz;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Small fluent builder for Graphviz DOT source. Handles identifier quoting and
 * value escaping so node names, labels, etc. can contain quotes, spaces and
 * newlines without producing invalid DOT.
 *
 * <p>Statement order is preserved (it is significant in DOT — {@code node[...]}
 * defaults apply only to nodes declared afterwards). Attribute keys within a
 * single statement are emitted in sorted order for deterministic output.
 *
 * <pre>{@code
 * String dot = DotGraph.directed("G")
 *         .graphAttr("rankdir", "LR")
 *         .nodeDefault("shape", "box")
 *         .node("a", Map.of("label", "Start"))
 *         .edge("a", "b")
 *         .edge("b", "c", Map.of("label", "next"))
 *         .toDot();
 *
 * try (Graphviz gv = new Graphviz()) {
 *     String svg = gv.renderSvg(dot);
 * }
 * }</pre>
 */
public final class DotGraph {

    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern NUMERAL = Pattern.compile("-?(\\.[0-9]+|[0-9]+(\\.[0-9]*)?)");

    private final boolean directed;
    private final String name;
    private final List<Stmt> statements = new ArrayList<>();

    private DotGraph(boolean directed, String name) {
        this.directed = directed;
        this.name = Objects.requireNonNull(name, "name");
    }

    public static DotGraph directed(String name) {
        return new DotGraph(true, name);
    }

    public static DotGraph undirected(String name) {
        return new DotGraph(false, name);
    }

    /** Top-level graph attribute, e.g. {@code rankdir=LR}. */
    public DotGraph graphAttr(String key, String value) {
        statements.add(new GraphAttr(key, value));
        return this;
    }

    public DotGraph nodeDefault(String key, String value) {
        return nodeDefaults(Map.of(key, value));
    }

    public DotGraph nodeDefaults(Map<String, String> attrs) {
        statements.add(new Defaults("node", new LinkedHashMap<>(attrs)));
        return this;
    }

    public DotGraph edgeDefault(String key, String value) {
        return edgeDefaults(Map.of(key, value));
    }

    public DotGraph edgeDefaults(Map<String, String> attrs) {
        statements.add(new Defaults("edge", new LinkedHashMap<>(attrs)));
        return this;
    }

    public DotGraph node(String id) {
        return node(id, Map.of());
    }

    public DotGraph node(String id, Map<String, String> attrs) {
        statements.add(new Node(Objects.requireNonNull(id, "id"), new LinkedHashMap<>(attrs)));
        return this;
    }

    public DotGraph edge(String from, String to) {
        return edge(from, to, Map.of());
    }

    public DotGraph edge(String from, String to, Map<String, String> attrs) {
        statements.add(new Edge(
                Objects.requireNonNull(from, "from"),
                Objects.requireNonNull(to, "to"),
                new LinkedHashMap<>(attrs)));
        return this;
    }

    public String toDot() {
        StringBuilder sb = new StringBuilder(128);
        sb.append(directed ? "digraph " : "graph ").append(id(name)).append(" {\n");
        for (Stmt s : statements) {
            sb.append("  ");
            switch (s) {
                case GraphAttr g -> sb.append(id(g.key())).append('=').append(quote(g.value())).append(';');
                case Defaults d -> sb.append(d.kind()).append(attrs(d.attrs())).append(';');
                case Node n -> sb.append(id(n.id())).append(attrs(n.attrs())).append(';');
                case Edge e -> sb.append(id(e.from()))
                        .append(directed ? " -> " : " -- ")
                        .append(id(e.to())).append(attrs(e.attrs())).append(';');
            }
            sb.append('\n');
        }
        sb.append("}\n");
        return sb.toString();
    }

    @Override
    public String toString() {
        return toDot();
    }

    // ---- rendering helpers ----------------------------------------------

    private static String attrs(Map<String, String> attrs) {
        if (attrs == null || attrs.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(" [");
        boolean first = true;
        for (String key : new TreeSet<>(attrs.keySet())) { // sorted = deterministic
            if (!first) {
                sb.append(", ");
            }
            sb.append(id(key)).append('=').append(quote(attrs.get(key)));
            first = false;
        }
        return sb.append(']').toString();
    }

    /** Emit a bare identifier when safe, otherwise a quoted string. */
    private static String id(String s) {
        if (SAFE_ID.matcher(s).matches() || NUMERAL.matcher(s).matches()) {
            return s;
        }
        return quote(s);
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n"); // DOT line break
                case '\r' -> { /* drop; \n carries the break */ }
                default -> sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    // ---- statement model -------------------------------------------------

    private sealed interface Stmt permits GraphAttr, Defaults, Node, Edge {}

    private record GraphAttr(String key, String value) implements Stmt {}

    private record Defaults(String kind, Map<String, String> attrs) implements Stmt {}

    private record Node(String id, Map<String, String> attrs) implements Stmt {}

    private record Edge(String from, String to, Map<String, String> attrs) implements Stmt {}
}
