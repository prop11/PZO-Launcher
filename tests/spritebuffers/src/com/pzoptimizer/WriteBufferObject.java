package com.pzoptimizer;

import java.nio.file.Files;
import java.nio.file.Path;

/** Writes the game's GLVertexBufferObject with PZO's hooks. args: output folder */
public final class WriteBufferObject {
    public static void main(String[] args) throws Exception {
        String name = "zombie/core/VBO/GLVertexBufferObject.class";
        ClassLoader loader = WriteBufferObject.class.getClassLoader();
        byte[] stock = loader.getResourceAsStream(name).readAllBytes();
        byte[] hooked = AsmSupport.transform(stock, loader, "test", PersistentSpriteVboAsm::patchBufferObject);
        Path out = Path.of(args[0], name);
        Files.createDirectories(out.getParent());
        Files.write(out, hooked);
    }
}
