package com.pzoptimizer;

import zombie.core.skinnedmodel.model.VertexBufferObject.VertexFormat;
import zombie.core.skinnedmodel.model.VertexBufferObject.VertexType;

/** The vertex layouts the game really builds, against Ahri's stock-layout rule. */
final class LayoutProbe {
    static void check() {
        // ImportedSkinnedMesh: position, normal, weights, bone indices, then one or more uv sets
        for (int uvs = 1; uvs <= 2; uvs++) {
            var imported = new VertexFormat(4 + uvs);
            imported.setElement(0, VertexType.VertexArray, 12);
            imported.setElement(1, VertexType.NormalArray, 12);
            imported.setElement(2, VertexType.BlendWeightArray, 16);
            imported.setElement(3, VertexType.BlendIndexArray, 16);
            for (int i = 0; i < uvs; i++) imported.setElement(4 + i, VertexType.TextureCoordArray, 8);
            imported.calculate();
            require(AhriOpaqueModelPass.stockLayout(imported, false), "imported skinned mesh with " + uvs + " uv set(s) rejected");
            require(!AhriOpaqueModelPass.stockLayout(imported, true), "skinned mesh accepted as static");
            require(imported.getElement(AhriOpaqueModelPass.uvSlot(false)).byteOffset == 56, "skinned uv offset");
        }
        // ModelLoader .txt skinned: stock reads its tangent as weights, so Ahri must leave it to stock
        var txt = new VertexFormat(6);
        txt.setElement(0, VertexType.VertexArray, 12);
        txt.setElement(1, VertexType.NormalArray, 12);
        txt.setElement(2, VertexType.TangentArray, 12);
        txt.setElement(3, VertexType.TextureCoordArray, 8);
        txt.setElement(4, VertexType.BlendWeightArray, 16);
        txt.setElement(5, VertexType.BlendIndexArray, 16);
        txt.calculate();
        require(!AhriOpaqueModelPass.stockLayout(txt, false), ".txt skinned layout accepted");
        // Imported static mesh: position, normal, uv
        var still = new VertexFormat(3);
        still.setElement(0, VertexType.VertexArray, 12);
        still.setElement(1, VertexType.NormalArray, 12);
        still.setElement(2, VertexType.TextureCoordArray, 8);
        still.calculate();
        require(AhriOpaqueModelPass.stockLayout(still, true), "static mesh rejected");
        require(!AhriOpaqueModelPass.stockLayout(still, false), "static mesh accepted as skinned");
        System.out.println("PASS: vertex layouts follow the game's element-to-attribute binding (imported skinned meshes "
            + "accepted with one or two uv sets, .txt skinned order left to stock, static meshes)");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
