package com.pzoptimizer.drawplan;

import com.pzoptimizer.PZOLogger;
import com.pzoptimizer.PZOptimAgent;
import com.pzoptimizer.ViewpointStanddownGovernor;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Properties;
import java.util.jar.JarFile;

public final class DrawPlanPatch {
    public static final String CELL = "zombie/iso/fboRenderChunk/FBORenderCell";
    public static final String SQUARE = "zombie/iso/IsoGridSquare";
    public static final String SPRITE = "zombie/iso/sprite/IsoSprite";
    private static final String HOOK = "com/pzoptimizer/drawplan/Hook";
    private static volatile int gate;
    private static final String PINS = """
        zombie/iso/fboRenderChunk/FBORenderCell performRenderTiles(IJ)V a24f3fc40740da68885865e78722693b7441b02d01b0015d8a3d5d1555f546af
        zombie/iso/fboRenderChunk/FBORenderCell renderOneChunk_Translucent(Lzombie/iso/IsoChunk;IILzombie/core/opengl/Shader;Lzombie/core/opengl/Shader;J)V 2d5ffb25a43e534536a570ab9b2f898a3db89816e64581d7fb40fe4bbdc75939
        zombie/iso/fboRenderChunk/FBORenderCell renderOneLevel_Translucent(ILzombie/iso/IsoChunk;I)V 082a18e94e46ec1ac1b0f53a2770749dd780c201664671947860c3eaaec0763f
        zombie/iso/fboRenderChunk/FBORenderCell lambda$renderOneLevel_Translucent$0(ILzombie/iso/IsoGridSquare;)I 38746032e6efb71282fc582fbb4c84236d4da6631e9bdb42445f368be98587cd
        zombie/iso/fboRenderChunk/FBORenderCell renderTranslucent(Lzombie/iso/IsoGridSquare;)V 98e869abb64f3d1e2894317dc395070788c564d15b64e6d53978279574d779d7
        zombie/iso/fboRenderChunk/FBORenderCell renderTranslucentSE(Lzombie/iso/IsoGridSquare;)V a264e3258beb2896c8714356ee7236bdb02e3cbf66fe1a7aa267f326f4147f54
        zombie/iso/fboRenderChunk/FBORenderCell renderTranslucent(Lzombie/iso/IsoGridSquare;Lzombie/iso/fboRenderChunk/ObjectRenderLayer;)V 5badb211ca811c0f258fdf237808e8e6e23806ec36fca0f82da2b2ee887e312e
        zombie/iso/fboRenderChunk/FBORenderCell renderCutawayOutline(Lzombie/iso/IsoGridSquare;Z)V 281b97f1d228bc9817432793cc0a7fd4dc342e6ab11bfc8217c63bff5440e718
        zombie/iso/fboRenderChunk/FBORenderCell shouldRenderSquare(Lzombie/iso/IsoGridSquare;)Z f005df50c6c19b3cd0172519f1ae10ae649e86ba5bf32fab12320c4a163f98fc
        zombie/iso/fboRenderChunk/FBORenderCell calculateObjectRenderInfo(ILzombie/iso/IsoGridSquare;Lzombie/iso/IsoObject;)V c7790f040a1ea0c4a5ddf27fe48dd7d372ac599f39d80d8c5dde2bc7863ab245
        zombie/iso/fboRenderChunk/FBORenderCell calculateObjectRenderInfo(Lzombie/iso/IsoGridSquare;)V 6be9261d1eb8f353c6fb032af4ca078c5a8f740dccabf1fe2f0551541b647fa8
        zombie/iso/fboRenderChunk/FBORenderCell calculateObjectRenderInfo(ILzombie/iso/IsoGridSquare;Ljava/util/List;)V d38ad6019e7bfee3c2bb7443c86f555843db1f29af11138d236b5d7e15a8024d
        zombie/iso/IsoGridSquare IsOnScreen()Z 47d3a4c253e4f0cfe393a1893d9572ab6d0ee22b37d34032269d32327fc49228
        zombie/iso/IsoGridSquare IsOnScreen(Z)Z 3a8176e8d8c063450a24dac2154426465b4bee8e186bb7906637a774ed235202
        zombie/iso/IsoGridSquare getWater()Lzombie/iso/IsoWaterGeometry; 36658aa68cb2f935fdfcd0f2167e803cf5091b8162b94384133fcf325cf23e92
        zombie/iso/IsoGridSquare clearWater()V 7993ad902036e1335915471db12e63a776d73449f0664aef6f45e17e0022da5f
        zombie/iso/sprite/IsoSprite prepareToRenderSprite(Lzombie/iso/sprite/IsoSpriteInstance;Lzombie/iso/IsoObject;FFFLzombie/iso/IsoDirections;FFZILzombie/iso/Vector3;)V cbb61c42f1f3b261d34f0e6902585022f8745aaf9dc33132e5d8682537091031
        zombie/iso/IsoObject render(FFFLzombie/core/textures/ColorInfo;ZZLzombie/core/opengl/Shader;)V eee5da341091e79a7b797acfa893367c608896cef70a48d7aed3b9d882982061
        zombie/iso/objects/IsoTree render(FFFLzombie/core/textures/ColorInfo;ZZLzombie/core/opengl/Shader;)V 19186b13bd2a2ba7b1d8fc61a090be15c76bc6faa1d28e194b13ae5958e34288
        zombie/iso/IsoWaterGeometry init(Lzombie/iso/IsoGridSquare;)Lzombie/iso/IsoWaterGeometry; d864bd7b1e0f9eb1844bf3439d4aa182b91a20c329e53db72894457b2ec535d5
        """;

    private DrawPlanPatch() {}

    static Patcher.Names names() {
        var properties = new Properties();
        try {
            properties.load(new StringReader("""
                cell.class=zombie/iso/fboRenderChunk/FBORenderCell
                cell.tiles=performRenderTiles
                cell.tiles.desc=(Lzombie/iso/IsoCell$PerPlayerRender;IJ)V
                cell.tiles.desc.alt=(IJ)V
                cell.players=renderPlayers
                cell.players.desc=(I)V
                cell.level=renderOneLevel_Translucent
                cell.level.desc=(ILzombie/iso/IsoChunk;I)V
                cell.object=renderTranslucent
                cell.object.desc=(Lzombie/iso/IsoObject;)V
                cell.square=renderTranslucent
                cell.square.desc=(Lzombie/iso/IsoGridSquare;)V
                cell.squareSE=renderTranslucentSE
                cell.squareSE.desc=(Lzombie/iso/IsoGridSquare;)V
                cell.outline=renderCutawayOutline
                cell.outline.desc=(Lzombie/iso/IsoGridSquare;Z)V
                cell.items=renderWorldInventoryObjects
                cell.items.desc=(Lzombie/iso/IsoGridSquare;Lzombie/iso/IsoGridSquare;Z)V
                cell.frameOutline=renderWindowFrameOutline
                cell.perPlayer=perPlayerData
                ppd.class=zombie/iso/fboRenderChunk/FBORenderCell$PerPlayerData
                ppd.chunks=chunksWithTranslucentNonFloor
                chunk.class=zombie/iso/IsoChunk
                chunk.levels=renderLevels
                chunk.cuts=cutawayData
                chunk.wx=wx
                chunk.wy=wy
                chunk.square=getGridSquare
                chunk.square.desc=(III)Lzombie/iso/IsoGridSquare;
                levels.class=zombie/iso/fboRenderChunk/FBORenderLevels
                levels.onScreen=isOnScreen
                levels.onScreen.desc=(I)Z
                levels.items=getCachedSquares_Items
                levels.frames=getCachedSquares_CutawayWindowFrames
                levels.trans=getCachedSquares_TranslucentNonFloor
                levels.list.desc=(I)Ljava/util/List;
                cuts.class=zombie/iso/fboRenderChunk/FBORenderCutaways$ChunkLevelsData
                cuts.map=levelData
                map.class=gnu/trove/map/hash/TIntObjectHashMap
                map.get=get
                map.get.desc=(I)Ljava/lang/Object;
                ld.class=zombie/iso/fboRenderChunk/FBORenderCutaways$ChunkLevelData
                ld.flags=squareFlags
                ld.level=level
                ld.owner=levelsData
                square.class=zombie/iso/IsoGridSquare
                square.x=x
                square.y=y
                square.z=z
                square.chunk=chunk
                square.objects=objects
                square.worldObjects=worldObjects
                square.hasTree=hasTree
                object.class=zombie/iso/IsoObject
                object.info=renderInfo
                object.square=square
                info.class=zombie/iso/fboRenderChunk/ObjectRenderInfo
                info.layer=layer
                info.outline=cutawayOutline
                layer.class=zombie/iso/fboRenderChunk/ObjectRenderLayer
                layer.trans=Translucent
                layer.transSE=TranslucentSE
                tree.class=zombie/iso/objects/IsoTree
                trees.class=zombie/iso/fboRenderChunk/FBORenderTrees
                trees.current=current
                trees.list=trees
                trees.alloc=alloc
                trees.alloc.desc=()Lzombie/iso/fboRenderChunk/FBORenderTrees;
                trees.init=init
                trees.init.desc=()V
                sprites.class=zombie/core/SpriteRenderer
                sprites.instance=instance
                sprites.generic=drawGeneric
                sprites.generic.desc=(Lzombie/core/textures/TextureDraw$GenericDrawer;)Lzombie/core/textures/TextureDraw;
                camera.class=zombie/iso/IsoCamera
                camera.frameState=frameState
                fs.class=zombie/iso/IsoCamera$FrameState
                fs.offX=offX
                fs.offY=offY
                fs.width=offscreenWidth
                fs.height=offscreenHeight
                utils.class=zombie/iso/IsoUtils
                utils.x=XToScreen
                utils.y=YToScreen
                utils.desc=(FFFI)F
                world.class=zombie/iso/IsoWorld
                world.instance=instance
                world.meta=getMetaGrid
                world.meta.desc=()Lzombie/iso/IsoMetaGrid;
                meta.class=zombie/iso/IsoMetaGrid
                meta.maxX=getMaxX
                meta.maxX.desc=()I
                debug.class=zombie/debug/DebugOptions
                debug.instance=instance
                debug.fbo=fboRenderChunk
                dfbo.class=zombie/iso/fboRenderChunk/FBORenderDebugOptions
                dfbo.items=itemsInChunkTexture
                opt.class=zombie/debug/BooleanDebugOption
                opt.get=getValue
                opt.get.desc=()Z
                reader.square.lightInfo=lightInfo
                reader.square.cutaway=targetPlayerCutawayFlags
                reader.square.lighting=lighting
                reader.square.water=water
                reader.square.properties=properties
                reader.object.sprite=sprite
                reader.object.alpha=alpha
                reader.object.targetAlpha=targetAlpha
                reader.object.culled=isSceneCulled
                reader.object.attached=attachedAnimSprite
                reader.object.wind=windRenderEffects
                reader.object.dir=dir
                reader.sprite.class=zombie/iso/sprite/IsoSprite
                reader.sprite.anim=currentAnim
                reader.sprite.depthTexture=depthTexture
                reader.sprite.def=def
                reader.sprite.texture=texture
                reader.sprite.properties=properties
                reader.sprite.tileType=tileType
                reader.sprite.depthFlags=depthFlags
                reader.anim.class=zombie/iso/sprite/IsoAnim
                reader.anim.framesArray=framesArray
                reader.anim.frames=frames
                reader.frame.class=zombie/iso/sprite/IsoDirectionFrame
                reader.frame.directions=directions
                reader.texture.class=zombie/core/textures/Texture
                reader.texture.widthOrig=widthOrig
                reader.texture.data=dataid
                reader.asset.class=zombie/asset/Asset
                reader.asset.priv=priv
                reader.priv.class=zombie/asset/Asset$PRIVATE
                reader.priv.state=currentState
                reader.color.class=zombie/core/textures/ColorInfo
                reader.color.r=r
                reader.depth.class=zombie/tileDepth/TileDepthTexture
                reader.depth.empty=empty
                reader.def.class=zombie/iso/sprite/IsoSpriteInstance
                reader.def.frame=frame
                gl.class=zombie/IndieGL
                gl.depthFunc=glDepthFunc
                sprites.states=states
                states.class=zombie/core/sprite/SpriteRendererStates
                states.active=getPopulatingActiveState
                states.active.desc=()Lzombie/core/sprite/GenericSpriteRenderState;
                gstate.class=zombie/core/sprite/GenericSpriteRenderState
                gstate.num=numSprites
                glstate.class=zombie/core/opengl/GLState
                glstate.func=DepthFunc
                glstate.mask=DepthMask
                glstate.test=DepthTest
                ostate.class=zombie/core/opengl/IOpenGLState
                ostate.value=currentValue
                ostate.dirty=dirty
                ival.class=zombie/core/opengl/GLState$CIntValue
                ival.value=value
                bval.class=zombie/core/opengl/GLState$CBooleanValue
                bval.value=value
                water.sprite.class=zombie/iso/sprite/IsoSprite
                water.prep=prepareToRenderSprite
                water.prep.desc=(Lzombie/iso/sprite/IsoSpriteInstance;Lzombie/iso/IsoObject;FFFLzombie/iso/IsoDirections;FFZILzombie/iso/Vector3;)V
                water.get=getWater
                water.get.desc=()Lzombie/iso/IsoWaterGeometry;
                water.clear=clearWater
                water.clear.desc=()V
                water.field=water
                water.geo.class=zombie/iso/IsoWaterGeometry
                water.geo.init=init
                water.geo.init.desc=(Lzombie/iso/IsoGridSquare;)Lzombie/iso/IsoWaterGeometry;
                water.geo.has=hasWater
                water.geo.shore=shore
                water.geo.valid=isValid
                """));
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
        return Patcher.Names.from(properties);
    }

    private static final class Names {
        static final Patcher.Names VALUE = names();
    }

    public static byte[] transform(String owner, byte[] stock, byte[] current, ClassLoader loader) {
        if (!owner.equals(CELL) && !owner.equals(SQUARE) && !owner.equals(SPRITE)) return null;
        try {
            if (!allowed(loader)) return null;
            if (!pinned(owner, stock)) {
                gate = -1;
                PZOLogger.warn("[DrawPlan] Incoming target differs from its pin: " + owner);
                return null;
            }
            if (owner.equals(CELL)) {
                byte[] edited = Patcher.apply(current, Names.VALUE, new int[4]);
                var reader = new ClassReader(edited);
                var node = new ClassNode();
                reader.accept(node, 0);
                for (var method : node.methods) {
                    if (!method.name.equals("performRenderTiles") || !method.desc.equals("(IJ)V")) continue;
                    for (var instruction : method.instructions.toArray()) {
                        if (instruction.getOpcode() != Opcodes.RETURN) continue;
                        var finish = new InsnList();
                        finish.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "finish", "()V", false));
                        method.instructions.insertBefore(instruction, finish);
                    }
                }
                var writer = new ClassWriter(reader, 0);
                node.accept(writer);
                Hook.on = true;
                Depth.on = Depth.ITEM;
                PZOLogger.info("[DrawPlan] Installed tile plan");
                return writer.toByteArray();
            }
            if (!Water.ITEM) return null;
            if (owner.equals(SPRITE)) {
                byte[] edited = Water.editSprite(current, Names.VALUE, new int[1]);
                Water.spriteEdited = true;
                return edited;
            }
            byte[] edited = Water.editSquare(current, Names.VALUE, new int[3]);
            Water.squareEdited = true;
            return edited;
        } catch (IOException | RuntimeException failure) {
            gate = -1;
            PZOLogger.warn("[DrawPlan] Patch refused for " + owner + ": " + failure);
            return null;
        }
    }

    private static synchronized boolean allowed(ClassLoader loader) throws IOException {
        if (gate != 0) return gate > 0;
        if (competingRenderer()) {
            gate = -1;
            PZOLogger.info("[DrawPlan] Another agent declares the same tile pass");
            return false;
        }
        String lastOwner = "";
        for (String row : PINS.strip().split("\\R")) {
            String owner = row.split(" ", 2)[0];
            if (owner.equals(lastOwner)) continue;
            try (var input = loader.getResourceAsStream(owner + ".class")) {
                if (input == null || !pinned(owner, input.readAllBytes())) {
                    gate = -1;
                    PZOLogger.warn("[DrawPlan] Stock method pin mismatch in " + owner);
                    return false;
                }
            }
            lastOwner = owner;
        }
        gate = 1;
        return true;
    }

    static boolean standDownForView() {
        return ViewpointStanddownGovernor.ownViewNow();
    }

    private static boolean competingRenderer() {
        var seen = new HashSet<Path>();
        for (String argument : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (!argument.startsWith("-javaagent:")) continue;
            var file = Path.of(argument.substring("-javaagent:".length()).split("=", 2)[0]).toAbsolutePath().normalize();
            if (seen.add(file) && declaresTilePass(file)) return true;
        }
        var instrumentation = PZOptimAgent.getInstrumentation();
        if (instrumentation != null) {
            for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
                var source = loaded.getProtectionDomain().getCodeSource();
                if (source == null || !"file".equals(source.getLocation().getProtocol())) continue;
                try {
                    var file = Path.of(source.getLocation().toURI()).toAbsolutePath().normalize();
                    if (seen.add(file) && declaresTilePass(file)) return true;
                } catch (java.net.URISyntaxException | IllegalArgumentException ignored) {
                }
            }
        }
        return false;
    }

    private static boolean declaresTilePass(Path file) {
        if (!Files.isRegularFile(file)) return false;
        try (var jar = new JarFile(file.toFile())) {
            return declaresTilePass(jar);
        } catch (IOException ignored) {
            return false;
        }
    }

    public static synchronized void observeAgent(JarFile jar) {
        if (gate >= 0 && declaresTilePass(jar)) {
            gate = -1;
            PZOLogger.info("[DrawPlan] Another agent declares the same tile pass");
        }
    }

    private static boolean declaresTilePass(JarFile jar) {
        var entries = jar.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            if (!entry.getName().endsWith("/names.properties")) continue;
            var names = new Properties();
            try (var stream = jar.getInputStream(entry)) {
                names.load(stream);
                if (CELL.equals(names.getProperty("cell.class"))
                        && "performRenderTiles".equals(names.getProperty("cell.tiles"))) return true;
            } catch (IOException | IllegalArgumentException ignored) {
            }
        }
        return false;
    }

    static boolean active() {
        return gate > 0;
    }

    private static boolean pinned(String owner, byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG);
        for (String row : PINS.strip().split("\\R")) {
            String[] columns = row.split(" ");
            if (!columns[0].equals(owner)) continue;
            String result = digest(node, columns[1]);
            if (!result.equals(columns[2])) return false;
        }
        return true;
    }

    public static String digest(ClassNode node, String signature) {
        for (var method : node.methods) {
            if (!(method.name + method.desc).equals(signature)) continue;
            var writer = new ClassWriter(0);
            writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "PinnedMethod", null, "java/lang/Object", null);
            method.accept(writer);
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(writer.toByteArray()));
            } catch (NoSuchAlgorithmException failure) {
                throw new AssertionError(failure);
            }
        }
        return "absent";
    }
}
