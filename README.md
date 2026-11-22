# graphviz-ffm

**Render Graphviz charts to SVG, PNG and PDF straight from Java — in-process, no `dot` binary, no JavaScript engine.**

[![Maven Central](https://img.shields.io/maven-central/v/com.manticore-projects.tools/graphviz-ffm?style=flat-square&logo=apachemaven&color=blue)](https://central.sonatype.com/artifact/com.manticore-projects.tools/graphviz-ffm)
[![Publish](https://img.shields.io/github/actions/workflow/status/manticore-projects/graphviz-ffm/publish.yml?style=flat-square&logo=github&label=publish)](https://github.com/manticore-projects/graphviz-ffm/actions/workflows/publish.yml)
[![Java](https://img.shields.io/badge/Java-22%2B-orange?style=flat-square&logo=openjdk)](https://openjdk.org/projects/jdk/22/)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue?style=flat-square)](LICENSE)
[![Javadoc](https://img.shields.io/badge/javadoc-online-brightgreen?style=flat-square&logo=readthedocs)](https://javadoc.io/doc/com.manticore-projects.tools/graphviz-ffm)

`graphviz-ffm` is a thin [Java FFM (Project Panama)](https://openjdk.org/jeps/454)
binding over Graphviz' native `libgvc`. It lays out and renders graphs entirely
inside the JVM and hands you back `byte[]` / `String` — no subprocess, no
temporary files, no `viz.js`/GraalVM. A single self-contained native library can
be bundled in the JAR and is extracted and loaded on first use; if it isn't
present the binding falls back to a system Graphviz install.

---

## Features

- **In-process rendering** to `svg`, `png`, `pdf` (and any other format your `libgvc` build supports).
- **Two ways to build a graph** — a fluent DOT-text builder (`DotGraph`) or a native in-memory builder (`NativeGraph`, via cgraph) that skips parsing.
- **Styling friendly** — full attribute control, clusters, and HTML-like labels.
- **Self-contained** — bundle one static `.so` in the JAR, or fall back to system Graphviz.
- **Real font metrics without Pango** — the bundled library measures label text with Java2D (any font the JVM knows), so node sizes match the rendered text.
- **No *required* runtime dependencies** beyond the JDK — the optional `jsvg` (MIT, ~350 KB, no transitive deps) adds in-JVM PNG rasterization when you want it.

## Why graphviz-ffm? Comparison with other Java options

The common Java options either ship Graphviz compiled to JavaScript or shell out
to the `dot` binary. `graphviz-ffm` instead binds the real native `libgvc`
directly through the JDK's Foreign Function & Memory API.

| | **graphviz-ffm** | **graphviz-java** (nidi3, viz.js) | **`dot` CLI** (ProcessBuilder) |
|---|---|---|---|
| Layout engine | Real native Graphviz `libgvc` — whatever version you link (12.x) | viz.js: Graphviz transpiled to JS; the bundled 2.1.3 build lags years behind current Graphviz | Real native Graphviz — the version installed on the host |
| Execution | In-process FFM call → `byte[]` / `String` | JS engine: J2V8 (native V8) or GraalVM JS | Fork a subprocess per render, pipe / temp files |
| Extra runtime deps | None (just the JDK) | viz.js bundle + J2V8 natives or `org.graalvm.js`, plus SLF4J + a logging impl | None in Java, but Graphviz must be on `PATH` |
| Native artifacts | One `libgraphvizjni` (bundled or system) | Per-platform J2V8 `.so`/`.dll`/`.dylib` (unless on GraalJS) | A system Graphviz install |
| Per-render cost | Native function call; reuse one context to amortize setup | JS engine warm-up + Emscripten overhead | Process fork/exec + I/O every time |
| Output formats | svg/ps/json/xdot natively; png + vector pdf via optional jSVG/PDFBox (pure Java), or a Cairo/Pango build | SVG natively; raster formats by rasterizing the SVG in the JVM | Everything the installed Graphviz supports |
| Build graph in memory | Yes — `NativeGraph` via cgraph, no DOT parsing | DOT / model only | DOT text only |
| `java.awt` required | `java.desktop` for Java2D font metrics; headless is fine, no display needed | Yes (so it does not run on Android) | No |
| JDK | 22+ (FFM) | 8+ | 8+ |

### Advantages

- **Current, canonical Graphviz output.** You render with the same `libgvc` that backs the `dot` CLI, at whatever version you link, rather than a years-old JavaScript port — layout, fonts, and newer features match upstream.
- **No subprocess, no temp files, no `PATH`.** A render is a method call returning bytes in memory: no fork/exec per chart, no temp-file plumbing, no shell/argument-injection surface, and — once the library is bundled — nothing to install on the host.
- **No JavaScript engine, tiny footprint.** No viz.js, no J2V8/V8, no GraalVM JS, no SLF4J/logging requirement — zero runtime dependencies beyond the JDK. The only native piece is `libgvc`, which the CLI approach needs anyway.
- **FFM, not JNI.** The binding is pure-Java method handles against a stock shared library at runtime; there is no hand-written JNI glue or separately compiled stub to keep in lockstep with the JVM, so upgrading Graphviz is mostly a matter of swapping the `.so`.
- **Faster in the hot path.** Native layout with no JS warm-up or Emscripten overhead; construct the `Graphviz` context once and reuse it across many renders on a thread.
- **Skip DOT entirely when you want.** `NativeGraph` builds the graph straight through cgraph, avoiding DOT serialisation and re-parsing for high-volume generation.


## Requirements

- **JDK 22+** (built and tested on JDK 25 — uses the *final* FFM API, no preview flags).
- A Graphviz native library: either the bundled `libgraphvizjni` (see [Bundling the native library](#bundling-the-native-library)) or a system install exposing `libgvc` + `libcgraph`.

## Installation

Gradle:

```groovy
dependencies {
    implementation 'com.manticore-projects.tools:graphviz-ffm:0.4.0'
}
```

Maven:

```xml
<dependency>
    <groupId>com.manticore-projects.tools</groupId>
    <artifactId>graphviz-ffm</artifactId>
    <version>0.4.0</version>
</dependency>
```

FFM uses restricted native access. The published JAR sets
`Enable-Native-Access: ALL-UNNAMED` in its manifest, but if you launch with an
explicit module path you may still need `--enable-native-access=ALL-UNNAMED`.

## Quick start

### 1. DOT string &rarr; SVG file

```java
import com.manticore.graphviz.Graphviz;
import java.nio.file.Files;
import java.nio.file.Path;

try (Graphviz gv = new Graphviz()) {
    byte[] svg = gv.render("digraph { a -> b -> c; a -> c; }", "svg");
    Files.write(Path.of("graph.svg"), svg);
}
```

### 2. DOT string &rarr; PNG file

```java
import com.manticore.graphviz.Graphviz;
import java.nio.file.Path;

try (Graphviz gv = new Graphviz()) {
    gv.renderToFile("digraph { Hello -> World }", "png", Path.of("graph.png"));
}
```

### 3. Build a graph fluently &rarr; SVG string

```java
import com.manticore.graphviz.DotGraph;
import com.manticore.graphviz.Graphviz;

String dot = DotGraph.directed("pipeline")
        .nodeDefault("shape", "box")
        .edge("build", "test")
        .edge("test", "deploy")
        .toDot();

try (Graphviz gv = new Graphviz()) {
    String svg = gv.renderSvg(dot);
    System.out.println(svg);
}
```

> A `Graphviz` context is **not thread-safe**. Use one per thread or pool them;
> constructing it (plugin/font setup) is the expensive part, so reuse it across
> many renders on the same thread.

## Building graphs in memory (no DOT text)

`NativeGraph` constructs the graph directly through cgraph
(`agopen`/`agnode`/`agedge`/`agattr`/`agsubg`), skipping DOT serialisation and
parsing — useful for high-volume generation. It also supports clusters and
HTML-like labels:

```java
try (Graphviz gv = new Graphviz();
     NativeGraph g = NativeGraph.directed("G")) {
    g.graphAttr("rankdir", "LR");
    g.nodeDefault("shape", "box");
    NativeGraph.Node a = g.node("a").set("label", "Start");
    NativeGraph.Node b = g.node("b");
    g.edge(a, b).set("label", "next");
    g.edge("b", "c");
    byte[] svg = gv.render(g, "svg");
}
```

Use `DotGraph` when you want portable DOT text (logging, caching, debugging);
use `NativeGraph` when the graph only ever feeds the renderer.

## Raster output (PNG) without native dependencies

Graphviz can only produce PNG natively through its Cairo/Pango plugin, which
drags in the entire GLib/HarfBuzz/fontconfig/FreeType stack and makes a
self-contained native build painful. So `graphviz-ffm` produces raster formats a
lighter way: the normal raster methods render `svg` (the dependency-free `core`
plugin) and rasterize it in-JVM with
[jSVG](https://github.com/weisJ/jsvg) — a small, MIT-licensed, dependency-free
Java2D renderer. **The API is unchanged** — `renderPng(...)`,
`render(..., "png")`, `"jpg"`, `"gif"`, `"bmp"` all keep working against the lean
SVG-only native library.

jSVG is an **optional** dependency; add it when you want raster:

```groovy
implementation 'com.github.weisj:jsvg:2.0.1'
```

```java
try (Graphviz gv = new Graphviz()) {
    byte[] png = gv.renderPng("digraph { a -> b -> c }");   // SVG -> jSVG, transparently
}
```

You can also rasterize an SVG yourself via `RasterRenderer.toImage(svg, scale)` /
`toRaster(svg, "png", scale)`, e.g. to get a `BufferedImage` for Swing. Tune the
oversampling with `gv.setRasterScale(2.0)` (default `3.0`, i.e. 216 dpi). If you skip raster
formats entirely, nothing references jSVG and the library stays dependency-free.

Notes: vector/text formats (`svg`, `ps`, `dot`, `json`, `xdot`, ...) always go
straight to the native renderer. **PDF** works without a Cairo/Pango build too,
via an optional jSVG + Apache PDFBox backend that draws the SVG as a vector PDF;
`renderPdf` prefers a native pdf device when the library has one and otherwise
falls back to this path. Enable it with:

```groovy
implementation 'de.rototor.pdfbox:graphics2d:3.0.5'   // brings Apache PDFBox 3.0.x
```

PDF text from the fallback is drawn as vector shapes (crisp but not selectable);
for selectable text and embedded fonts, build the native Cairo/Pango plugin —
`renderPdf` uses it automatically when present. Set `-Dgraphviz.raster.native=true`
or `-Dgraphviz.pdf.native=true` to force the native renderer for png or pdf when
you have built one.

> **jSVG and Graphviz numbers.** Recent jSVG releases fail to parse numbers with
> an all-zero fraction (`font-size="14.00"`, which Graphviz writes on every
> label) and return no document. graphviz-ffm rewrites such values before
> handing the SVG to jSVG (`RasterRenderer.relaxTextLayout`), so `SvgCanvas`,
> PNG and PDF are unaffected. If you feed Graphviz SVG to jSVG yourself, pass it
> through `relaxTextLayout(...)` first.

## Fonts and text metrics

Without a text-layout plugin, Graphviz sizes labels from a tiny built-in metrics
table (Times, Helvetica, Courier, ...) and falls back to Times for everything
else (`Warning: no hard-coded metrics for 'Roboto'`), so boxes don't fit the
rendered text.

The bundled `libgraphvizjni` instead contains a small `java` text-layout plugin
(`native/gv_builtins.c`) that asks the JVM for each label's width through an FFM
upcall. `TextMetrics` measures it with Java2D — the same font engine jSVG draws
with — so layout and rendering agree, with no Pango, fontconfig or FreeType in
the native library. It is wired up automatically when `Graphviz` is first used;
against a system `libgvc` it is inert and Graphviz uses its own text layout.

- Any font the JVM can resolve works. Graphviz' PostScript defaults
  (`Times-Roman`, `Helvetica-Bold`, `Courier`, ...) map to Java's logical
  `Serif` / `SansSerif` / `Monospaced` fonts, matching how the SVG renders them.
- Fonts that aren't installed on the host (e.g. Roboto on a minimal server) must
  be registered before rendering, otherwise both measuring and drawing fall back
  to Java's `Dialog` font (logged once per font):

```java
try (InputStream in = MyApp.class.getResourceAsStream("/fonts/Roboto-Regular.ttf")) {
    TextMetrics.registerFont(in);   // also registers with GraphicsEnvironment, so jSVG uses it
}
TextMetrics.registerFont("Corporate", someFont);   // extra alias for a Graphviz fontname
```

- Vertical metrics (line height, baseline) intentionally stay those of Graphviz'
  own estimator, so text placement in the SVG is unchanged; only widths come from
  Java2D.
- In a `WITH_PANGO=1` build the `java` plugin still takes precedence (the SVG is
  rendered in the JVM, so JVM metrics are the ones that must match).

## How the native library is resolved

`NativeLibraryLoader` resolves, in order:

1. `-Dgraphviz.library=/abs/path/libgraphvizjni.so` — explicit override.
2. A **bundled** `/native/<os>-<arch>/libgraphvizjni.<ext>` in the classpath, extracted to a temp dir (or `-Dgraphviz.native.dir`) and loaded.
3. **System** Graphviz: `libgvc` + `libcgraph` (override with `-Dgraphviz.libgvc` / `-Dgraphviz.libcgraph`).

So the library works against a normal system Graphviz during development, while
a bundled artifact makes a deployed JAR self-contained.

## Bundling the native library

The published JAR does **not** ship a binary. To make it self-contained, build
the statically-linked library per platform and drop it under
`src/main/resources/native/<os>-<arch>/`:

```bash
GRAPHVIZ_VERSION=12.2.1 ./gradlew buildNativeLibrary   # or run native/build-libgraphvizjni.sh
./gradlew jar                                          # jar now contains the .so
```

`buildNativeLibrary` statically links gvc/cgraph/cdt/pathplan/xdot, the `core`
and `dot_layout` plugins, the `java` text-layout plugin (all registered via
`native/gv_builtins.c`) and libltdl into one `libgraphvizjni.so`. By default it builds **SVG-only**: the result links
against just libc, libm, libz (compressed SVG) and libexpat (Graphviz's
HTML-label lexer) — all tiny and present on essentially every Linux, so it loads
on a minimal box (`apk add expat zlib` on an ultra-minimal target). Pass
`WITH_PANGO=1` to also build the Cairo/Pango plugin for native png/pdf, which
pulls in the full GLib/HarfBuzz/fontconfig stack — easiest to link statically on
musl (Alpine/Alpaquita). The build verifies the result with `ldd -r` and refuses
to emit a library with unresolved symbols.

## Runtime dependencies

**Default (lean) build — what the bundled `libgraphvizjni.so` actually needs.**
With the SVG-only native build (the default, `WITH_PANGO=0`), the only shared
libraries the `.so` links against are these, all tiny and present on essentially
every Linux:

| Library | Why it's needed |
|---|---|
| `libc`, `ld-linux` | C runtime + dynamic loader |
| `libm` | math (layout) |
| `libz` | compressed SVG (`svgz`) |
| `libexpat` | Graphviz' HTML-like label parser (`htmllex`) |

`ldd libgraphvizjni.so` should show nothing beyond those. On a normal distro they
are already installed; on an ultra-minimal musl base (e.g. Alpaquita/Alpine):
`apk add expat zlib`. **No** Cairo, Pango, GLib, HarfBuzz, fontconfig, FreeType,
pixman or X11 are required.

**Optional Java libraries — only for the formats that use them:**

- `com.github.weisj:jsvg` — required for raster formats (`png`, `jpg`, `gif`, `bmp`) and as the `pdf` rasterizer.
- `de.rototor.pdfbox:graphics2d` (brings Apache PDFBox) — required only for `pdf` without a native Cairo/Pango build.

Pure `svg`/`ps`/`dot`/`json`/`xdot` use need neither; the published artifact has
no required dependencies beyond the JDK.

**`WITH_PANGO=1` build — only if you want *native* png/pdf.** This additionally
links the Cairo/Pango stack (`libcairo`, `libpango*`, `libharfbuzz`, `libglib`,
`libgobject`, `libfontconfig`, `libfreetype`, `libpixman`, and their transitive
deps). Avoid it unless you specifically need native raster/PDF — the jSVG/PDFBox
path above covers both without any of these.

## Building from source

```bash
./gradlew build            # compile + test (native tests skip if no library is present)
./gradlew test -Pgraphviz.library=/abs/path/libgraphvizjni.so   # test against a specific build
```

## License

Apache License 2.0 — see [LICENSE](LICENSE).