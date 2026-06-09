package com.manticore.graphviz;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;

/**
 * Shared FFM plumbing: a single {@link Linker} and a single {@link SymbolLookup}
 * over the resolved Graphviz library (see {@link NativeLibraryLoader}). Both
 * {@link Graphviz} and {@link NativeGraph} bind their downcalls through here so
 * the native library is loaded exactly once.
 */
final class Native {

    static final Linker LINKER = Linker.nativeLinker();
    static final SymbolLookup LOOKUP = NativeLibraryLoader.load();

    private Native() {
    }

    static MethodHandle downcall(String name, FunctionDescriptor fd) {
        MemorySegment sym = LOOKUP.find(name)
                .orElseThrow(() -> new Graphviz.GraphvizException("Missing native symbol: " + name));
        return LINKER.downcallHandle(sym, fd);
    }

    /** Bind the first symbol that exists, e.g. a 12.x name with a legacy fallback. */
    static MethodHandle downcallEither(FunctionDescriptor fd, String... names) {
        for (String name : names) {
            var sym = LOOKUP.find(name);
            if (sym.isPresent()) {
                return LINKER.downcallHandle(sym.get(), fd);
            }
        }
        throw new Graphviz.GraphvizException("Missing native symbol(s): " + String.join("/", names));
    }

    /** A native global variable as a sized, readable segment (e.g. a descriptor struct). */
    static MemorySegment global(String name, long size) {
        return LOOKUP.find(name)
                .orElseThrow(() -> new Graphviz.GraphvizException("Missing native global: " + name))
                .reinterpret(size);
    }
}
