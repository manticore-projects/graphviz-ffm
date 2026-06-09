#!/usr/bin/env bash
#
# build-libgraphvizjni.sh
# -----------------------
# Produces a single self-contained shared object, libgraphvizjni.so, that
# statically links Graphviz (gvc, cgraph, cdt, pathplan, xdot) together with
# the core + dot/neato layout + Cairo/Pango plugins and their third-party
# dependencies. The result is dropped into:
#
#     src/main/resources/native/<os>-<arch>/libgraphvizjni.so
#
# so the Gradle jar bundles it and NativeLibraryLoader extracts+loads it.
#
# WHY THIS IS THE WORK: SVG comes free from the `core` plugin (no external
# deps), but PNG and PDF both render through Cairo/Pango, which drags in
# glib, harfbuzz, fontconfig, freetype, pixman, libpng and zlib. The cost of
# this script is almost entirely getting STATIC (.a) builds of those.
#
#   * On glibc (Arch, Ubuntu) static .a's for the Cairo/Pango/GLib stack are
#     usually NOT packaged — expect to build them yourself (slow, fiddly).
#   * On musl (your Alpaquita/Alpine prod box) it is dramatically easier:
#         apk add graphviz-dev cairo-static pango-dev glib-static \
#                 fontconfig-static freetype-static pixman-static \
#                 harfbuzz-static libpng-static zlib-static expat-static \
#                 fribidi-static pcre2-dev
#     ...then point pkg-config at them. Prefer building this on Alpaquita.
#
# Usage:
#   GRAPHVIZ_VERSION=12.2.1 ./native/build-libgraphvizjni.sh
#
set -euo pipefail

GRAPHVIZ_VERSION="${GRAPHVIZ_VERSION:-12.2.1}"
HERE="$(cd "$(dirname "$0")" && pwd)"
PROJECT_ROOT="$(cd "$HERE/.." && pwd)"
# Autotools `configure` eval's the source/build path unquoted, so any '(', ')'
# or space in it (e.g. a "graphviz-ffm(2)" download folder) is a fatal syntax
# error. Build in a sanitized directory OUTSIDE the project, regardless of where
# the project lives; only the finished .so is copied back (cc/cp handle parens
# fine — they don't shell-eval their args).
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

cd "$SRC"
if [ ! -f config.status ]; then
  ./configure \
    --enable-static --enable-shared=no \
    --with-pic CFLAGS="-fPIC -O2" CXXFLAGS="-fPIC -O2" \
    --with-pangocairo=yes \
    --without-x --disable-tcl --disable-php --disable-perl \
    --disable-python --disable-ruby --disable-r --disable-java \
    --without-gdk --without-gtk --without-poppler --without-rsvg \
    --without-lasi --without-webp --without-gd --without-devil
fi
make -j"$(nproc 2>/dev/null || echo 4)"

# --- link the single shared object ------------------------------------------
# Whole-archive the plugin libs so their gvplugin_*_LTX_library symbols (taken
# by address in gv_builtins.c) and all renderers/codegens survive the link.
echo ">> compiling gv_builtins.c"
# Copy the source into the sanitized work dir so the compile never depends on
# the project path (which may contain parens/spaces) either.
cp "$HERE/gv_builtins.c" "$WORK/gv_builtins.c"
cc -fPIC -O2 -I"$SRC/lib" -I"$SRC" -c "$WORK/gv_builtins.c" -o "$WORK/gv_builtins.o"

L="$SRC"
# lib/util is a convenience archive (gv_fopen and friends) that gvc/cgraph
# reference; it must be on the link line. The graphviz archives reference each
# other circularly, so wrap them in --start-group/--end-group rather than
# fighting flat ordering.
UTIL="$L/lib/util/.libs/libutil_C.a"

# libltdl provides lt_dlopen/lt_dlinit/lt_dlsym/lt_dlerror. Graphviz keeps ltdl
# enabled and resolves the statically-linked plugins through ltdl's preloaded-
# symbol table (lt_preloaded_symbols in gv_builtins.c) without touching disk, so
# link graphviz's in-tree static libltdl to satisfy those symbols.
LTDL="$(find "$L/libltdl" -name 'libltdl*.a' 2>/dev/null | head -n1)"
if [ -z "$LTDL" ]; then
    echo "ERROR: in-tree libltdl static archive not found under $L/libltdl" >&2
    exit 1
fi

echo ">> linking $OUT"
# -Wl,--no-undefined makes unresolved symbols a link-time error instead of a
# silent .so that fails at dlopen. The neato plugin is omitted (it needs GTS +
# VPSC + libstdc++); dot/core/pango cover SVG/PNG/PDF.
cc -shared -fPIC -Wl,--no-undefined -o "$OUT" \
  "$WORK/gv_builtins.o" \
  -Wl,--whole-archive \
    "$L/plugin/dot_layout/.libs/libgvplugin_dot_layout_C.a" \
    "$L/plugin/core/.libs/libgvplugin_core_C.a" \
    "$L/plugin/pango/.libs/libgvplugin_pango_C.a" \
  -Wl,--no-whole-archive \
  -Wl,--start-group \
    "$L/lib/gvc/.libs/libgvc_C.a" \
    "$L/lib/cgraph/.libs/libcgraph_C.a" \
    "$L/lib/cdt/.libs/libcdt_C.a" \
    "$L/lib/pathplan/.libs/libpathplan_C.a" \
    "$L/lib/xdot/.libs/libxdot_C.a" \
    "$UTIL" \
    "$LTDL" \
  -Wl,--end-group \
  $(pkg-config --static --libs pangocairo cairo pango fontconfig freetype2 harfbuzz libpng zlib) \
  -lm -lpthread $([ "$OS" = linux ] && echo -ldl)

echo ">> verifying $OUT"
file "$OUT" 2>/dev/null || true
if [ "$OS" = linux ] && command -v ldd >/dev/null 2>&1; then
    # -r relocates data + function symbols, so this catches anything the link
    # left unresolved (which -shared does not error on) and any missing
    # dynamic dependency, instead of waiting for dlopen to fail at runtime.
    missing="$(ldd -r "$OUT" 2>&1 | grep -E 'undefined symbol|not found' || true)"
    if [ -n "$missing" ]; then
        echo "ERROR: libgraphvizjni.so has unresolved symbols / missing libraries:" >&2
        echo "$missing" >&2
        rm -f "$OUT"   # don't leave a broken artifact in the resources dir
        exit 1
    fi
    echo ">> ldd -r clean"
fi

echo ">> done: $OUT"
