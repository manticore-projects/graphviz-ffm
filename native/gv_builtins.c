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
 */
#include <gvc/gvplugin.h>

extern gvplugin_library_t gvplugin_dot_layout_LTX_library;
extern gvplugin_library_t gvplugin_core_LTX_library;
#ifdef WITH_PANGO
extern gvplugin_library_t gvplugin_pango_LTX_library;
#endif

lt_symlist_t lt_preloaded_symbols[] = {
    {"gvplugin_dot_layout_LTX_library", &gvplugin_dot_layout_LTX_library},
    {"gvplugin_core_LTX_library",       &gvplugin_core_LTX_library},
#ifdef WITH_PANGO
    {"gvplugin_pango_LTX_library",      &gvplugin_pango_LTX_library},
#endif
    {0, 0}
};