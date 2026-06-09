/*
 * gv_builtins.c — statically registered Graphviz plugins for libgraphvizjni.
 *
 * lt_preloaded_symbols is libltdl's preloaded-symbol table. With ltdl enabled
 * and libltdl linked, gvContext() resolves these plugins through the preload
 * table instead of demand-loading .so files from disk. Only the plugins listed
 * here are available:
 *
 *   dot_layout : the "dot" hierarchical layout engine
 *   core       : text renderers — svg, ps, json, plain, ...
 *   pango      : Cairo/Pango renderers — png, pdf, ...
 *
 * The "neato" layout plugin is intentionally omitted: it drags in the GTS
 * triangulation and VPSC constraint-solver code, which would otherwise be left
 * as undefined symbols. Re-add it (and link lib/vpsc + libstdc++, and build
 * with --without-gts) only if you need neato/fdp/twopi/circo.
 */
#include <gvc/gvplugin.h>

extern gvplugin_library_t gvplugin_dot_layout_LTX_library;
extern gvplugin_library_t gvplugin_core_LTX_library;
extern gvplugin_library_t gvplugin_pango_LTX_library;

lt_symlist_t lt_preloaded_symbols[] = {
    {"gvplugin_dot_layout_LTX_library", &gvplugin_dot_layout_LTX_library},
    {"gvplugin_core_LTX_library",       &gvplugin_core_LTX_library},
    {"gvplugin_pango_LTX_library",      &gvplugin_pango_LTX_library},
    {0, 0}
};
