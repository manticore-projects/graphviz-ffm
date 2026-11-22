#!/usr/bin/env bash
#
# build-libgraphvizjni.sh
# -----------------------
# Produces a single self-contained shared object, libgraphvizjni.so, that
# statically links Graphviz (gvc, cgraph, cdt, pathplan, xdot) together with the
# core + dot layout plugins and the "java" textlayout plugin (gv_builtins.c),
# which takes font metrics from the JVM via an FFM upcall. The result is dropped into:
#
#     src/main/resources/native/<os>-<arch>/libgraphvizjni.so
#
# so the Gradle jar bundles it and NativeLibraryLoader extracts+loads it.
#
# DEPENDENCIES — this is the whole point:
#   * Default (WITH_PANGO=0): SVG / PS / JSON / xdot only, via the `core`
#     plugin. The .so links against only libc, libm, libz (compressed svg) and
#     libexpat (the HTML-like-label lexer) — all tiny and present on essentially
#     every Linux, so it is effectively self-contained and loads on a minimal
#     glibc box. `ldd -r` shows just those plus the loader. RECOMMENDED BUILD.
#     (On an ultra-minimal target without expat/zlib: `apk add expat zlib`.)
#   * WITH_PANGO=1 adds the Cairo/Pango plugin for png/pdf. That pulls in glib,
#     harfbuzz(+gobject), fontconfig, freetype, pixman, libthai, libdatrie,
#     pcre2, libpng, zlib and (via gio) libsystemd. To get a SELF-CONTAINED .so
#     you need STATIC (.a) builds of all of them, which glibc distros (Arch,
#     Ubuntu) do not package — so the link silently falls back to the shared
#     libraries and you get exactly the "X => not found" chain you were trying
#     to avoid. If you need raster output, prefer ONE of:
#       (a) keep WITH_PANGO=0 and rasterize the SVG in Java with Batik, or
#       (b) build this on musl (Alpaquita/Alpine) with the *-static packages, or
#       (c) just `apk add pango cairo` on the target appliance and accept the
#           dynamic deps (they're then present at runtime).
#
# Usage:
#   GRAPHVIZ_VERSION=12.2.1 ./native/build-libgraphvizjni.sh           # SVG-only (lean)
#   WITH_PANGO=1 GRAPHVIZ_VERSION=12.2.1 ./native/build-libgraphvizjni.sh   # + png/pdf
#   TARGET_GLIBC=2.17 ./native/build-libgraphvizjni.sh                 # run on old glibc
#   STRIP=0 ./native/build-libgraphvizjni.sh                           # keep symbols (debug)
#
# PORTABILITY: glibc is forward-incompatible, so a .so built on a modern host
# (Arch/Ubuntu) fails on an older target with "GLIBC_2.xx not found" plus missing
# __isoc23_* / strlcpy symbols. Set TARGET_GLIBC=<oldest glibc you must support>
# and the build post-processes the .so with polyfill-glibc so it loads there,
# while you keep building on your modern host (see the polyfill step at the end).
#
# NOTE: configure results are cached (config.status). After changing WITH_PANGO
# you must wipe the build dir:  rm -rf "${XDG_CACHE_HOME:-$HOME/.cache}/graphviz-ffm/build"
#
set -euo pipefail

GRAPHVIZ_VERSION="${GRAPHVIZ_VERSION:-12.2.1}"
WITH_PANGO="${WITH_PANGO:-0}"
TARGET_GLIBC="${TARGET_GLIBC:-2.27}"
POLYFILL_GLIBC="${POLYFILL_GLIBC:-/usr/bin/polyfill-glibc}"
HERE="$(cd "$(dirname "$0")" && pwd)"
PROJECT_ROOT="$(cd "$HERE/.." && pwd)"

# Autotools `configure` eval's the source/build path unquoted, so any '(', ')'
# or space in it is a fatal syntax error. Build in a sanitized dir OUTSIDE the
# project; only the finished .so is copied back.
DEFAULT_WORK="${XDG_CACHE_HOME:-$HOME/.cache}/graphviz-ffm/build"
WORK="${WORK:-$DEFAULT_WORK}"
case "$WORK" in
  *[!A-Za-z0-9_/.-]*)
    echo ">> WORK '$WORK' has characters autotools can't handle; using a temp dir" >&2
    WORK="$(mktemp -d "${TMPDIR:-/tmp}/graphviz-ffm.XXXXXX")"
    ;;
esac
SRC="$WORK/graphviz-$GRAPHVIZ_VERSION"

# --- resolve target platform tag (matches NativeLibraryLoader) --------------
case "$(uname -s)" in
  Linux)  OS=linux ;;
  Darwin) OS=darwin ;;
  *)      echo "unsupported OS: $(uname -s)" >&2; exit 1 ;;
esac
case "$(uname -m)" in
  x86_64|amd64)  ARCH=x86-64 ;;
  aarch64|arm64) ARCH=arm64 ;;
  *) echo "unsupported arch: $(uname -m)" >&2; exit 1 ;;
esac
OUT_DIR="$PROJECT_ROOT/src/main/resources/native/$OS-$ARCH"
EXT=so; [ "$OS" = darwin ] && EXT=dylib
OUT="$OUT_DIR/libgraphvizjni.$EXT"

mkdir -p "$WORK" "$OUT_DIR"

# --- fetch + configure a minimal STATIC graphviz ----------------------------
if [ ! -d "$SRC" ]; then
  URL="https://gitlab.com/api/v4/projects/4207231/packages/generic/graphviz-releases/$GRAPHVIZ_VERSION/graphviz-$GRAPHVIZ_VERSION.tar.xz"
  echo ">> downloading $URL"
  curl -fsSL "$URL" -o "$WORK/graphviz.tar.xz"
  tar -C "$WORK" -xf "$WORK/graphviz.tar.xz"
fi

if [ "$WITH_PANGO" = "1" ]; then PANGO_CFG="--with-pangocairo=yes"; else PANGO_CFG="--without-pangocairo"; fi

cd "$SRC"
if [ ! -f config.status ]; then
  ./configure \
    --enable-static --enable-shared=no \
    --with-pic CFLAGS="-fPIC -O2" CXXFLAGS="-fPIC -O2" \
    $PANGO_CFG \
    --without-x --disable-tcl --disable-php --disable-perl \
    --disable-python --disable-ruby --disable-r --disable-java \
    --without-gdk --without-gtk --without-poppler --without-rsvg \
    --without-lasi --without-webp --without-gd --without-devil
fi
make -j"$(nproc 2>/dev/null || echo 4)"

# --- compile the plugin table -----------------------------------------------
echo ">> compiling gv_builtins.c (WITH_PANGO=$WITH_PANGO)"
cp "$HERE/gv_builtins.c" "$WORK/gv_builtins.c"
PANGO_DEF=""; [ "$WITH_PANGO" = "1" ] && PANGO_DEF="-DWITH_PANGO"
# the java textlayout plugin needs the same include dirs Graphviz's own plugins use
cc -fPIC -O2 -std=gnu11 $PANGO_DEF -I"$SRC" -I"$SRC/lib" \
   -I"$SRC/lib/common" -I"$SRC/lib/gvc" -I"$SRC/lib/cgraph" -I"$SRC/lib/cdt" \
   -I"$SRC/lib/pathplan" \
   -c "$WORK/gv_builtins.c" -o "$WORK/gv_builtins.o"

L="$SRC"
UTIL="$L/lib/util/.libs/libutil_C.a"
LTDL="$(find "$L/libltdl" -name 'libltdl*.a' 2>/dev/null | head -n1)"
if [ -z "$LTDL" ]; then
    echo "ERROR: in-tree libltdl static archive not found under $L/libltdl" >&2
    exit 1
fi

# Plugin archives to whole-archive in (so their *_LTX_library symbols survive).
PLUGIN_ARCHIVES=(
  "$L/plugin/dot_layout/.libs/libgvplugin_dot_layout_C.a"
  "$L/plugin/core/.libs/libgvplugin_core_C.a"
)
EXTERNAL_LIBS=""
if [ "$WITH_PANGO" = "1" ]; then
  PLUGIN_ARCHIVES+=( "$L/plugin/pango/.libs/libgvplugin_pango_C.a" )
  # Prefer static; falls back to shared if the .a's aren't installed (glibc).
  EXTERNAL_LIBS="$(pkg-config --static --libs pangocairo cairo pango fontconfig freetype2 harfbuzz libpng zlib)"
fi

# Export ONLY the symbols FFM resolves by name (dlsym); hide everything else.
# Shrinks .dynsym, speeds dlopen, and keeps Graphviz internals private. Internal
# cross-references between the static archives are resolved at link time and the
# plugin *_LTX_library structs are reached via the lt_preloaded_symbols pointer
# table, so none of those need to be exported. GNU ld only; skipped on macOS.
VERSION_FLAG=""
if [ "$OS" = linux ]; then
  VERSION_SCRIPT="$WORK/libgraphvizjni.map"
  cat > "$VERSION_SCRIPT" <<'MAP'
{
  global:
    /* gvc API */
    gvContext;
    gvContextPlugins;
    gvFreeContext;
    gvLayout;
    gvFreeLayout;
    gvRenderData;
    gvFreeRenderData;
    /* cgraph API */
    agmemread;
    agclose;
    agopen;
    agnode;
    agedge;
    agsubg;
    agattr;
    agattr_text;
    agset;
    agsafeset;
    agsafeset_text;
    agsafeset_html;
    agstrdup_html;
    /* cgraph graph descriptors (passed by value) */
    Agdirected;
    Agundirected;
    Agstrictdirected;
    Agstrictundirected;
    /* statically registered plugin table */
    lt_preloaded_symbols;
    /* java textlayout plugin: FFM upcall hook for Java2D font metrics */
    gvffm_set_text_measure;
  local:
    *;
};
MAP
  VERSION_FLAG="-Wl,--version-script=$VERSION_SCRIPT"
fi

echo ">> linking $OUT"
# -Wl,--no-undefined: unresolved symbols become a link error, not a .so that
# dies at dlopen.  -Wl,--as-needed: drop any DT_NEEDED we don't actually call.
cc -shared -fPIC -Wl,--no-undefined -Wl,--as-needed $VERSION_FLAG -o "$OUT" \
  "$WORK/gv_builtins.o" \
  -Wl,--whole-archive "${PLUGIN_ARCHIVES[@]}" -Wl,--no-whole-archive \
  -Wl,--start-group \
    "$L/lib/gvc/.libs/libgvc_C.a" \
    "$L/lib/cgraph/.libs/libcgraph_C.a" \
    "$L/lib/cdt/.libs/libcdt_C.a" \
    "$L/lib/pathplan/.libs/libpathplan_C.a" \
    "$L/lib/xdot/.libs/libxdot_C.a" \
    "$UTIL" \
    "$LTDL" \
  -Wl,--end-group \
  $EXTERNAL_LIBS \
  -lm -lz -lexpat -lpthread $([ "$OS" = linux ] && echo -ldl)

echo ">> verifying $OUT"
file "$OUT" 2>/dev/null || true
if [ "$OS" = linux ] && command -v ldd >/dev/null 2>&1; then
    missing="$(ldd -r "$OUT" 2>&1 | grep -E 'undefined symbol|not found' || true)"
    if [ -n "$missing" ]; then
        echo "ERROR: libgraphvizjni.so has unresolved symbols / missing libraries:" >&2
        echo "$missing" >&2
        rm -f "$OUT"
        exit 1
    fi
    echo ">> ldd -r clean"
    echo ">> dynamic dependencies:"
    ldd "$OUT" | awk '{print "     " $0}'
fi

# --- optional: strip symbols to shrink the bundled .so ----------------------
# Safe for FFM: gvContext/agopen/... are resolved by dlopen/dlsym via the
# DYNAMIC symbol table (.dynsym), which strip keeps; only the non-allocated
# .symtab and any debug info are removed (and polyfill-glibc still reads
# .dynsym fine). Set STRIP=0 to keep symbols for readable native backtraces.
if [ "${STRIP:-1}" != "0" ] && command -v strip >/dev/null 2>&1; then
    before=$(wc -c < "$OUT")
    if [ "$OS" = darwin ]; then strip -x "$OUT"; else strip --strip-unneeded "$OUT"; fi
    after=$(wc -c < "$OUT")
    echo ">> stripped: $before -> $after bytes"
fi

# --- optional: lower the glibc requirement with polyfill-glibc --------------
# glibc is forward-incompatible: built on a modern host, the .so references
# symbol versions (GLIBC_2.38, __isoc23_sscanf/strtol, strlcpy, ...) absent on
# older targets, so it fails to load there. polyfill-glibc
# (https://github.com/corsix/polyfill-glibc, MIT, x86_64/aarch64) rewrites the
# ELF in place to require only an older glibc, statically linking polyfills for
# the newer libc functions. Opt in with TARGET_GLIBC; keep building on Arch.
#
# Provide the tool on PATH or via POLYFILL_GLIBC=/path/to/polyfill-glibc.
# Build it once (needs git, a C11 compiler, ninja):
#   git clone https://github.com/corsix/polyfill-glibc.git
#   (cd polyfill-glibc && ninja polyfill-glibc)
#   export POLYFILL_GLIBC="$PWD/polyfill-glibc/polyfill-glibc"
if [ "$OS" = linux ] && [ -n "${TARGET_GLIBC:-}" ]; then
    POLY="${POLYFILL_GLIBC:-polyfill-glibc}"
    if ! command -v "$POLY" >/dev/null 2>&1 && [ ! -x "$POLY" ]; then
        echo "ERROR: TARGET_GLIBC=$TARGET_GLIBC set, but '$POLY' was not found." >&2
        echo "       Build it once, then put it on PATH or set POLYFILL_GLIBC:" >&2
        echo "         git clone https://github.com/corsix/polyfill-glibc.git" >&2
        echo "         (cd polyfill-glibc && ninja polyfill-glibc)" >&2
        echo "         export POLYFILL_GLIBC=\"\$PWD/polyfill-glibc/polyfill-glibc\"" >&2
        rm -f "$OUT"; exit 1
    fi

    highest_glibc() {
        objdump -T "$1" 2>/dev/null \
            | grep -oE 'GLIBC_[0-9]+(\.[0-9]+)+' | sort -uV | tail -n1
    }

    echo ">> glibc requirement before polyfill: $(highest_glibc "$OUT")"
    echo ">> lowering glibc requirement to $TARGET_GLIBC via $POLY"
    "$POLY" --target-glibc="$TARGET_GLIBC" "$OUT"
    echo ">> glibc requirement after polyfill:  $(highest_glibc "$OUT")"
fi

echo ">> done: $OUT"