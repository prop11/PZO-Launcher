
package com.pzoptimizer;

import java.io.IOException;
import java.io.Reader;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import org.luaj.kahluafork.compiler.FuncState;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.LuaClosure;
import se.krka.kahlua.vm.Prototype;

final class LuaSource {
    private LuaSource() {}

    // 42.23 moved the per-file compiler globals and prototype names into ChunkOrigin.
    private static final class Api {
        static final Class<?> ORIGIN_TYPE = originType();
        static final MethodHandle ORIGIN = getter(Prototype.class, "origin", ORIGIN_TYPE);
        static final MethodHandle PUT_ORIGIN = setter(Prototype.class, "origin", ORIGIN_TYPE);
        static final MethodHandle FILE = getter(Prototype.class, "file", String.class);
        static final MethodHandle FILENAME = getter(Prototype.class, "filename", String.class);
        static final MethodHandle PUT_FILE = setter(Prototype.class, "file", String.class);
        static final MethodHandle PUT_FILENAME = setter(Prototype.class, "filename", String.class);
        static final MethodHandle CURRENT_FILE = getter(FuncState.class, "currentFile", String.class);
        static final MethodHandle CURRENT_PATH = getter(FuncState.class, "currentfullFile", String.class);
        static final MethodHandle ORIGIN_FILE = originMethod("file");
        static final MethodHandle ORIGIN_PATH = originMethod("filename");
        static final MethodHandle ORIGIN_MOD = originMethod("modId");
        static final MethodHandle COMPILE = compiler();
        static final MethodHandle NEW_ORIGIN = originConstructor();

        private static Class<?> originType() {
            try {
                return Class.forName("se.krka.kahlua.vm.ChunkOrigin", false, Prototype.class.getClassLoader());
            } catch (ClassNotFoundException e) {
                return null;
            }
        }

        private static MethodHandle getter(Class<?> owner, String name, Class<?> type) {
            if (type == null) return null;
            try {
                return MethodHandles.publicLookup().unreflectGetter(owner.getField(name));
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }

        private static MethodHandle setter(Class<?> owner, String name, Class<?> type) {
            if (type == null) return null;
            try {
                return MethodHandles.publicLookup().unreflectSetter(owner.getField(name));
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }

        private static MethodHandle originMethod(String name) {
            if (ORIGIN_TYPE == null) return null;
            try {
                return MethodHandles.publicLookup().findVirtual(ORIGIN_TYPE, name, MethodType.methodType(String.class));
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }

        private static MethodHandle originConstructor() {
            if (ORIGIN_TYPE == null) return null;
            try {
                return MethodHandles.publicLookup().findConstructor(ORIGIN_TYPE,
                    MethodType.methodType(void.class, String.class, String.class, String.class));
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }

        private static MethodHandle compiler() {
            if (ORIGIN_TYPE == null) return null;
            try {
                return MethodHandles.publicLookup().findStatic(LuaCompiler.class, "loadis",
                    MethodType.methodType(LuaClosure.class, Reader.class, String.class, KahluaTable.class, ORIGIN_TYPE))
                    .asType(MethodType.methodType(LuaClosure.class, Reader.class, String.class, KahluaTable.class, Object.class));
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }
    }

    static String originPath(Prototype prototype) {
        String path = filename(prototype);
        return path != null ? path : file(prototype);
    }

    static String file(Prototype prototype) {
        return Api.ORIGIN == null ? read(Api.FILE, prototype) : read(Api.ORIGIN_FILE, read(Api.ORIGIN, prototype));
    }

    static String filename(Prototype prototype) {
        return Api.ORIGIN == null ? read(Api.FILENAME, prototype) : read(Api.ORIGIN_PATH, read(Api.ORIGIN, prototype));
    }

    static String currentFile(Object origin) {
        return origin == null ? readStatic(Api.CURRENT_FILE) : read(Api.ORIGIN_FILE, origin);
    }

    static String currentPath(Object origin) {
        return origin == null ? readStatic(Api.CURRENT_PATH) : read(Api.ORIGIN_PATH, origin);
    }

    static String prototypeModId(Prototype prototype) {
        return modId(read(Api.ORIGIN, prototype));
    }

    static String modId(Object origin) {
        return read(Api.ORIGIN_MOD, origin);
    }

    static LuaClosure compile(Reader reader, String name, KahluaTable env, Object origin) throws IOException {
        if (origin == null) return LuaCompiler.loadis(reader, name, env);
        try {
            return (LuaClosure) Api.COMPILE.invokeExact(reader, name, env, origin);
        } catch (IOException | RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IOException(t);
        }
    }

    static void restore(Prototype prototype, String file, String filename, Object origin) throws IOException {
        try {
            if (Api.PUT_ORIGIN != null) {
                Api.PUT_ORIGIN.invoke(prototype, origin);
            } else {
                Api.PUT_FILE.invoke(prototype, file);
                Api.PUT_FILENAME.invoke(prototype, filename);
            }
        } catch (Throwable t) {
            throw new IOException(t);
        }
    }

    static void ensureDebugSource(Object value, String path) throws Throwable {
        if (!(value instanceof Prototype prototype)) return;
        if (prototype.name == null) prototype.name = "dynamic_callback";
        String file = file(prototype);
        String filename = filename(prototype);
        if (file == null || filename == null) {
            String safeFile = file == null ? path : file;
            String safeFilename = filename == null ? path : filename;
            Object origin = read(Api.ORIGIN, prototype);
            Object replacement = Api.NEW_ORIGIN == null ? null : Api.NEW_ORIGIN.invoke(safeFile, safeFilename, modId(origin));
            restore(prototype, safeFile, safeFilename, replacement);
        }
        if (prototype.prototypes != null) {
            for (Prototype child : prototype.prototypes) ensureDebugSource(child, path);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T read(MethodHandle handle, Object target) {
        if (handle == null || target == null) return null;
        try {
            return (T) handle.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String readStatic(MethodHandle handle) {
        if (handle == null) return null;
        try {
            return (String) handle.invokeExact();
        } catch (Throwable t) {
            return null;
        }
    }
}
