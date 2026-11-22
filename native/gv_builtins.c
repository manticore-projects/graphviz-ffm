/*
 * gv_builtins.c — statically registered Graphviz plugins for libgraphvizjni.
 *
 * lt_preloaded_symbols is libltdl's preloaded-symbol table. With ltdl enabled
 * and libltdl linked, gvContextPlugins() resolves these plugins through the
 * preload table instead of demand-loading .so files from disk. Only the plugins
 * listed here are available:
 *
 *   dot_layout : the "dot" hierarchical layout engine
 *   core       : text renderers — svg, ps, json, plain, xdot, ...   (NO external deps)
 *   java       : text layout (font metrics) delegated to the JVM via an FFM upcall
 *   pango      : Cairo/Pango renderers — png, pdf, ...              (compiled in only with -DWITH_PANGO)
 *
 * SVG needs only dot_layout + core, which link against nothing but libc/libm.
 * The Cairo/Pango plugin (png/pdf) drags in glib, harfbuzz, fontconfig,
 * freetype, pixman, thai/datrie, libpng, zlib and (via gio) libsystemd — i.e.
 * the entire chain that shows up as "not found" on a minimal box. It is
 * therefore opt-in: build with WITH_PANGO=1 only if you actually need raster.
 *
 * The "neato" layout plugin is intentionally omitted (it needs GTS + VPSC +
 * libstdc++). Re-add it only if you need neato/fdp/twopi/circo.
 *
 * ---------------------------------------------------------------------------
 * The "java" textlayout plugin
 * ---------------------------------------------------------------------------
 * Without a textlayout plugin Graphviz sizes labels from a tiny hard-coded
 * metrics table (Times/Helvetica/Courier/...) and falls back to Times for any
 * other family ("no hard-coded metrics for 'Roboto'"). This plugin instead asks
 * the JVM: Java installs a measuring function with gvffm_set_text_measure(),
 * which measures with Java2D — the same font engine jSVG draws the SVG with, so
 * layout and rendering agree and no native font stack is needed.
 *
 * All access to Graphviz's textspan_t happens HERE, compiled against the exact
 * Graphviz headers being linked. Java only sees (font name, size, flags, text)
 * and returns a width, so a struct layout change in a future Graphviz release
 * is a compile error, never silent memory corruption.
 *
 * If no measuring function is installed (or it reports failure), textlayout
 * returns false and Graphviz falls back to its built-in estimate as before.
 */
#include "config.h"

#include <stdbool.h>
#include <stddef.h>

#include <common/geom.h>     /* pointf: textspan.h uses it without including geom.h */
#include <common/textspan.h>
#include <gvc/gvplugin.h>
#include <gvc/gvplugin_textlayout.h>

#ifndef LINESPACING
#define LINESPACING 1.20 /* same as lib/common/const.h */
#endif

/*
 * Returns non-zero on success and writes the advance width of `text`, set in
 * `fontname` at `size` points, to *width (in points). `flags` carries the
 * HTML-label font flags (bit 0 = bold, bit 1 = italic, ...).
 */
typedef int (*gvffm_measure_fn)(const char *fontname, double size, int flags,
                                const char *text, double *width);

static gvffm_measure_fn gvffm_measure = NULL;

/* Exported: Java installs (or clears, with NULL) its FFM upcall stub here. */
void gvffm_set_text_measure(gvffm_measure_fn fn) {
    gvffm_measure = fn;
}

static bool java_textlayout(textspan_t *span, char **fontpath) {
    double width = 0.0;
    double size;

    if (gvffm_measure == NULL || span == NULL || span->font == NULL || span->font->name == NULL)
        return false;

    size = span->font->size;
    if (!gvffm_measure(span->font->name, size, (int) span->font->flags,
                       span->str != NULL ? span->str : "", &width))
        return false;

    /* Vertical metrics deliberately match Graphviz's own estimator
     * (estimate_textspan_size), so baselines in the core SVG renderer stay where
     * they were; only the width — the part the estimate gets wrong — changes. */
    span->size.x = width;
    span->size.y = size * LINESPACING;
    span->yoffset_layout = 0.0;
    span->yoffset_centerline = 0.1 * size;
    span->layout = NULL;
    span->free_layout = NULL;

    if (fontpath != NULL)
        *fontpath = (char *) "[java2d]";
    return true;
}

static gvtextlayout_engine_t java_textlayout_engine = {
    java_textlayout
};

/* Quality 10 beats Pango (0) when both are built in: the SVG is rendered in the
 * JVM, so JVM metrics are the ones that must match. */
static gvplugin_installed_t gvtextlayout_java_types[] = {
    {0, "textlayout", 10, &java_textlayout_engine, NULL},
    {0, NULL, 0, NULL, NULL}
};

static gvplugin_api_t gvplugin_java_apis[] = {
    {API_textlayout, gvtextlayout_java_types},
    {(api_t) 0, 0},
};

gvplugin_library_t gvplugin_java_LTX_library = { "java", gvplugin_java_apis };

/* ------------------------------------------------------------------------- */

extern gvplugin_library_t gvplugin_dot_layout_LTX_library;
extern gvplugin_library_t gvplugin_core_LTX_library;
#ifdef WITH_PANGO
extern gvplugin_library_t gvplugin_pango_LTX_library;
#endif

lt_symlist_t lt_preloaded_symbols[] = {
    {"gvplugin_dot_layout_LTX_library", &gvplugin_dot_layout_LTX_library},
    {"gvplugin_core_LTX_library",       &gvplugin_core_LTX_library},
    {"gvplugin_java_LTX_library",       &gvplugin_java_LTX_library},
#ifdef WITH_PANGO
    {"gvplugin_pango_LTX_library",      &gvplugin_pango_LTX_library},
#endif
    {0, 0}
};