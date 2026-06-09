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
- **No runtime dependencies** beyond the JDK.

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
| Output formats | Everything your `libgvc` supports (svg/png/pdf/…), Cairo/Pango fonts | SVG natively; raster formats by rasterizing the SVG in the JVM | Everything the installed Graphviz supports |
| Build graph in memory | Yes — `NativeGraph` via cgraph, no DOT parsing | DOT / model only | DOT text only |
| `java.awt` required | No (headless / server-friendly) | Yes (so it does not run on Android) | No |
| JDK | 22+ (FFM) | 8+ | 8+ |

### Advantages

- **Current, canonical Graphviz output.** You render with the same `libgvc` that backs the `dot` CLI, at whatever version you link, rather than a years-old JavaScript port — layout, fonts, and newer features match upstream.
- **No subprocess, no temp files, no `PATH`.** A render is a method call returning bytes in memory: no fork/exec per chart, no temp-file plumbing, no shell/argument-injection surface, and — once the library is bundled — nothing to install on the host.
- **No JavaScript engine, tiny footprint.** No viz.js, no J2V8/V8, no GraalVM JS, no SLF4J/logging requirement — zero runtime dependencies beyond the JDK. The only native piece is `libgvc`, which the CLI approach needs anyway.
- **FFM, not JNI.** The binding is pure-Java method handles against a stock shared library at runtime; there is no hand-written JNI glue or separately compiled stub to keep in lockstep with the JVM, so upgrading Graphviz is mostly a matter of swapping the `.so`.
- **Faster in the hot path.** Native layout with no JS warm-up or Emscripten overhead; construct the `Graphviz` context once and reuse it across many renders on a thread.
- **Skip DOT entirely when you want.** `NativeGraph` builds the graph straight through cgraph, avoiding DOT serialisation and re-parsing for high-volume generation.

It is **not** the right tool everywhere: it needs **JDK 22+** and a native
`libgvc` for your platform (bundled or installed), and a `Graphviz` context is
not thread-safe. If you must run on an old JDK, on Android, or on an exotic
platform with no Graphviz build, the viz.js route trades performance and
fidelity for that portability.

## Requirements

- **JDK 22+** (built and tested on JDK 25 — uses the *final* FFM API, no preview flags).
- A Graphviz native library: either the bundled `libgraphvizjni` (see [Bundling the native library](#bundling-the-native-library)) or a system install exposing `libgvc` + `libcgraph`.

## Installation

Gradle:

```groovy
dependencies {
    implementation 'com.manticore-projects.tools:graphviz-ffm:0.1.0'
}
```

Maven:

```xml
<dependency>
    <groupId>com.manticore-projects.tools</groupId>
    <artifactId>graphviz-ffm</artifactId>
    <version>0.1.0</version>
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

`buildNativeLibrary` statically links gvc/cgraph/cdt/pathplan/xdot + the `core`
and Cairo/Pango plugins (registered via `native/gv_builtins.c`) and libltdl into
one `libgraphvizjni.so`. SVG needs no external deps; PNG/PDF pull in the
Cairo/Pango stack — easiest to build statically on musl (Alpine/Alpaquita). The
build verifies the result with `ldd -r` and refuses to emit a library with
unresolved symbols.

## Building from source

```bash
./gradlew build            # compile + test (native tests skip if no library is present)
./gradlew test -Pgraphviz.library=/abs/path/libgraphvizjni.so   # test against a specific build
```

## License

Apache License 2.0 — see [LICENSE](LICENSE).