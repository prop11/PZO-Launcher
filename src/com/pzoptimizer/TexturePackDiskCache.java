package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.EXTTextureCompressionS3TC;
import org.lwjgl.stb.STBDXT;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjglx.opengl.OpenGLException;
import zombie.core.Core;
import zombie.core.opengl.PZGLUtil;
import zombie.core.textures.ImageData;
import zombie.core.textures.MipMapLevel;
import zombie.core.textures.TextureID;
import zombie.core.utils.BooleanGrid;
import zombie.core.utils.DirectBufferAllocator;
import zombie.debug.DebugOptions;
import zombie.fileSystem.FileSystem;

public final class TexturePackDiskCache {
    static final LoadDiskCache CACHE = new LoadDiskCache("TexturePackBC3", budget(), ".bc3");
    static final boolean ENABLED = LaunchOptimization.TEXTURE_PACK_CACHE.enabled();

    private static final String OWNER = "com/pzoptimizer/TexturePackDiskCache";
    private static final String IMAGE = "zombie/core/textures/ImageData";
    private static final String IMAGE_DESC = "L" + IMAGE + ";";
    private static final int COMPRESS = 4, NO_MIPS = 16, MIPS = 64, SIZE_LIMIT = 384, DEPTH = 512;
    private static final int MAX_BYTES = 64 << 20;
    private static final long PENDING_LIMIT = 96L << 20;
    private static final long PNG = 0x89504e470d0a1a0aL;
    private static final int IEND = 0x49454e44, ACTL = 0x6163544c;
    private static final int BC3 = EXTTextureCompressionS3TC.GL_COMPRESSED_RGBA_S3TC_DXT5_EXT;

    private static final Map<ImageData, Prepared> PREPARED = Collections.synchronizedMap(new WeakHashMap<>());
    private static volatile boolean s3tcConfirmed;
    private static volatile boolean failed;

    private TexturePackDiskCache() {}

    // The game's own packs alone come to more than 512 MB, and pages that didn't fit were built and thrown away again
    // on every launch
    private static long budget() {
        try {
            if (ZomboidDir.sub("PZO").getAbsoluteFile().getParentFile().getUsableSpace() > 20L << 30) return 2048L << 20;
        } catch (RuntimeException ignored) {}
        return 512L << 20;
    }

    // Cached pages come off the disk faster than the render thread takes them
    private static void waitForRoom() {
        long end = System.nanoTime() + 3_000_000_000L;
        while (pendingBytes() > PENDING_LIMIT * 3 / 4 && TextureHandoff.loading() && System.nanoTime() < end) {
            try {
                Thread.sleep(2L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static long pendingBytes() {
        synchronized (PREPARED) {
            long bytes = 0;
            for (Prepared waiting : PREPARED.values()) bytes += waiting.bytes();
            return bytes;
        }
    }

    private record Source(FileSystem fs, String pack, String page, boolean mask, int flags) {
        ImageData load() throws Exception {
            try (InputStream input = fs.openStream(fs.getTexturePackDevice(pack), page)) {
                var image = new ImageData(input, mask);
                if ((flags & MIPS) != 0) image.initMipMaps();
                return image;
            }
        }
    }

    private record Prepared(byte[][] levels, Source fallback) {
        long bytes() {
            long total = 0;
            for (byte[] level : levels) total += level.length;
            return total;
        }
    }

    private static boolean enqueue(ImageData image, Prepared page) {
        synchronized (PREPARED) {
            long bytes = page.bytes();
            for (Prepared waiting : PREPARED.values()) bytes += waiting.bytes();
            if (bytes > PENDING_LIMIT) return false;
            PREPARED.put(image, page);
            return true;
        }
    }

    private static final class ImageFields {
        static final VarHandle SOLID = solid();

        private static VarHandle solid() {
            try {
                return MethodHandles.privateLookupIn(ImageData.class, MethodHandles.lookup())
                    .findVarHandle(ImageData.class, "solid", boolean.class);
            } catch (ReflectiveOperationException e) {
                PZOLogger.warn("[TexturePackBC3] ImageData metadata unavailable, using the stock decoder");
                return null;
            }
        }
    }

    public static ImageData decode(InputStream input, boolean mask, int flags, FileSystem fs, String pack,
                                   String page) throws Exception {
        if (!s3tcConfirmed || failed || !eligible(flags) || !(input instanceof FileInputStream file)
                || ImageFields.SOLID == null) return new ImageData(input, mask);

        waitForRoom();
        long start = System.nanoTime();
        Path entry = null;
        var source = new Source(fs, pack, page, mask, flags);
        boolean mipmapped = mipmapped(flags);
        try {
            entry = key(file, mask, flags);
            if (entry != null) {
                ImageData cached = read(entry, source, mipmapped);
                if (cached != null) {
                    CACHE.hit(System.nanoTime() - start);
                    return cached;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // A missing or invalid entry goes through the original decoder.
        }

        ImageData decoded = new ImageData(input, mask);
        CACHE.miss(System.nanoTime() - start);
        if (entry == null || !eligibleSize(decoded.getWidth(), decoded.getHeight(), flags)
                || decoded.getWidthHW() != storageSize(decoded.getWidth())
                || decoded.getHeightHW() != storageSize(decoded.getHeight())
                || (decoded.mask != null) != mask || decoded.getData().getBuffer() == null) return decoded;

        try {
            if ((flags & MIPS) != 0) decoded.initMipMaps();
            byte[][] levels = encode(decoded, mipmapped);
            enqueue(decoded, new Prepared(levels, null));
            write(entry, decoded, levels);
        } catch (RuntimeException | LinkageError e) {
            disable(e);
        }
        return decoded;
    }

    public static void initMipMaps(ImageData image) {
        if (!PREPARED.containsKey(image)) image.initMipMaps();
    }

    private static boolean eligible(int flags) {
        return (flags & (COMPRESS | DEPTH)) == COMPRESS
            && !DebugOptions.instance.isoSprite.worldMipmapColors.getValue();
    }

    private static boolean mipmapped(int flags) {
        return (flags & (MIPS | NO_MIPS)) == MIPS;
    }

    private static boolean eligibleSize(int width, int height, int flags) {
        if (!validSize(width, height)) return false;
        if ((flags & SIZE_LIMIT) == 0) return true;
        int limit = Core.getInstance().getMaxTextureSizeFromFlags(flags);
        return width <= limit && height <= limit;
    }

    public static ImageData beforeAsset(ImageData image, int flags) throws Exception {
        if (image == null) return null;
        Prepared prepared = PREPARED.get(image);
        if (prepared == null) return image;
        if (!failed && eligible(flags) && eligibleSize(image.getWidth(), image.getHeight(), flags)
                && prepared.levels.length == levelCount(image.getWidthHW(), image.getHeightHW(), mipmapped(flags))) {
            return image;
        }
        return restore(image);
    }

    public static ImageData restore(ImageData image) throws Exception {
        if (image == null) return null;
        Prepared prepared = PREPARED.remove(image);
        if (prepared == null || prepared.fallback == null) return image;
        ImageData original = prepared.fallback.load();
        image.dispose();
        return original;
    }

    public static boolean upload(ImageData image, boolean hasPixels, boolean mipmapped, int format) {
        var capabilities = GL.getCapabilities();
        boolean supportsBc3 = capabilities.GL_EXT_texture_compression_s3tc && capabilities.OpenGL13;
        s3tcConfirmed = supportsBc3;
        if (failed || !supportsBc3 || !hasPixels || image == null || format != GL13C.GL_COMPRESSED_RGBA
                || DebugOptions.instance.isoSprite.worldMipmapColors.getValue()) return false;

        Prepared prepared = PREPARED.get(image);
        if (prepared == null) return false;
        int width = image.getWidthHW(), height = image.getHeightHW();
        byte[][] levels = prepared.levels;
        if (levels.length != levelCount(width, height, mipmapped)) return false;

        ByteBuffer buffer = MemoryUtil.memAlloc(levels[0].length);
        try {
            for (int level = 0; level < levels.length; level++) {
                buffer.clear().put(levels[level]).flip();
                GL13C.glCompressedTexImage2D(GL11C.GL_TEXTURE_2D, level, BC3, width, height, 0, buffer);
                width = ImageData.getNextMipDimension(width);
                height = ImageData.getNextMipDimension(height);
            }
            PZGLUtil.checkGLErrorThrowTexture("PZO texture pack BC3");
            TextureID.totalMemUsed += image.getWidthHW() * image.getHeightHW() * 4;
            PREPARED.remove(image);
            return true;
        } catch (OpenGLException e) {
            disable(e);
            return false;
        } finally {
            MemoryUtil.memFree(buffer);
        }
    }

    private static void disable(Throwable failure) {
        if (!failed) {
            failed = true;
            PZOLogger.warn("[TexturePackBC3] Using stock texture uploads after " + failure);
        }
    }

    private static int levelCount(int width, int height, boolean mips) {
        return mips ? ImageData.calculateNumMips(width, height) : 1;
    }

    private static int levelBytes(int width, int height) {
        return ((width + 3) / 4) * ((height + 3) / 4) * 16;
    }

    private static byte[][] encode(ImageData image, boolean mips) {
        byte[][] levels = new byte[levelCount(image.getWidthHW(), image.getHeightHW(), mips)][];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer block = stack.malloc(64).order(ByteOrder.nativeOrder());
            long blockAddress = MemoryUtil.memAddress(block);
            for (int level = 0; level < levels.length; level++) {
                MipMapLevel mip = mips ? image.getMipMapData(level) : image.getData();
                ByteBuffer rgba = mip.getBuffer().duplicate().order(ByteOrder.nativeOrder());
                if (rgba.remaining() != mip.width * mip.height * 4) {
                    throw new IllegalStateException("Unexpected texture pixel layout");
                }
                int base = rgba.position();
                byte[] bytes = new byte[levelBytes(mip.width, mip.height)];
                ByteBuffer encoded = MemoryUtil.memAlloc(bytes.length);
                try {
                    long output = MemoryUtil.memAddress(encoded);
                    for (int y = 0; y < mip.height; y += 4) {
                        for (int x = 0; x < mip.width; x += 4) {
                            for (int dy = 0; dy < 4; dy++) {
                                int row = Math.min(y + dy, mip.height - 1) * mip.width;
                                for (int dx = 0; dx < 4; dx++) {
                                    int pixel = row + Math.min(x + dx, mip.width - 1);
                                    block.putInt((dy * 4 + dx) * 4, rgba.getInt(base + pixel * 4));
                                }
                            }
                            STBDXT.nstb_compress_dxt_block(output, blockAddress, 1, STBDXT.STB_DXT_HIGHQUAL);
                            output += 16;
                        }
                    }
                    encoded.get(bytes);
                } finally {
                    MemoryUtil.memFree(encoded);
                }
                levels[level] = bytes;
            }
        }
        return levels;
    }

    private static ImageData read(Path file, Source source, boolean mips) throws IOException {
        try (var input = CACHE.open(file)) {
            int width = input.readInt(), height = input.readInt();
            if (!eligibleSize(width, height, source.flags)) return null;
            boolean solid = input.readBoolean();
            BooleanGrid mask = null;
            if (source.mask) {
                mask = new BooleanGrid(width, height);
                byte[] bits = new byte[mask.getWidth() * height * Integer.BYTES];
                input.readFully(bits);
                mask.LoadFromByteBuffer(ByteBuffer.wrap(bits));
            }
            int w = storageSize(width), h = storageSize(height);
            byte[][] levels = new byte[levelCount(w, h, mips)][];
            for (int level = 0; level < levels.length; level++) {
                byte[] blocks = new byte[levelBytes(w, h)];
                input.readFully(blocks);
                levels[level] = blocks;
                w = ImageData.getNextMipDimension(w);
                h = ImageData.getNextMipDimension(h);
            }
            input.verify();

            var image = new ImageData(width, height, DirectBufferAllocator.allocate(4));
            ImageFields.SOLID.set(image, solid);
            image.mask = mask;
            if (enqueue(image, new Prepared(levels, source))) return image;
            image.dispose();
            return null;
        }
    }

    private static void write(Path file, ImageData image, byte[][] levels) {
        // Copied now: the image is gone by the time the writer gets to it
        int width = image.getWidth(), height = image.getHeight();
        boolean solid = image.isSolid();
        byte[] mask = null;
        if (image.mask != null) {
            ByteBuffer bits = ByteBuffer.allocate(image.mask.getWidth() * image.mask.getHeight() * Integer.BYTES);
            image.mask.PutToByteBuffer(bits);
            mask = bits.array();
        }
        byte[] maskBits = mask;
        long bytes = 13L + (mask == null ? 0 : mask.length);
        for (byte[] level : levels) bytes += level.length;
        CACHE.saveLater(file, bytes, output -> {
            output.writeInt(width);
            output.writeInt(height);
            output.writeBoolean(solid);
            if (maskBits != null) output.write(maskBits);
            for (byte[] level : levels) output.write(level);
        });
    }

    private static Path key(FileInputStream input, boolean mask, int flags) throws IOException {
        var digest = LoadDiskCache.digest("texture-bc3-stb-1:" + mask + ":" + flags);
        if (digest == null) return null;
        var channel = input.getChannel();
        long initial = channel.position();
        try {
            // A pack stream continues into the next page. Hash only this PNG and keep the original stream open.
            var data = new DataInputStream(new BufferedInputStream(input, 32768));
            if (data.readLong() != PNG) return null;
            byte[] block = new byte[32768];
            ByteBuffer header = ByteBuffer.allocate(8);
            int total = 8;
            while (total <= MAX_BYTES - 12) {
                int size = data.readInt();
                int type = data.readInt();
                if (size < 0 || size > MAX_BYTES - 12 - total || type == ACTL) return null;
                header.putInt(0, size).putInt(4, type);
                digest.update(header.array());
                for (int remaining = size + 4; remaining > 0;) {
                    int n = Math.min(remaining, block.length);
                    data.readFully(block, 0, n);
                    digest.update(block, 0, n);
                    remaining -= n;
                }
                total += size + 12;
                if (type == IEND) return size == 0 ? CACHE.entry(digest.digest()) : null;
            }
            return null;
        } finally {
            channel.position(initial);
        }
    }

    private static boolean validSize(int width, int height) {
        return width > 0 && height > 0 && width <= 16384 && height <= 16384
            && (long) storageSize(width) * storageSize(height) <= MAX_BYTES / 4;
    }

    private static int storageSize(int size) {
        return size == 1 ? 1 : Integer.highestOneBit(size - 1) << 1;
    }


    static boolean patchLoadTask(ClassNode node) {
        var method = AsmSupport.findMethod(node, "call", "()Ljava/lang/Object;");
        if (method == null) return false;
        TypeInsnNode allocation = null;
        MethodInsnNode constructor = null, initMips = null;
        for (var insn : method.instructions) {
            if (insn instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW && IMAGE.equals(type.desc)) {
                if (allocation != null) return false;
                allocation = type;
            }
            if (insn instanceof MethodInsnNode call && IMAGE.equals(call.owner)) {
                if (call.name.equals("<init>") && call.desc.equals("(Ljava/io/InputStream;Z)V")) {
                    if (constructor != null) return false;
                    constructor = call;
                }
                if (call.name.equals("initMipMaps") && call.desc.equals("()V")) {
                    if (initMips != null) return false;
                    initMips = call;
                }
            }
        }
        if (allocation == null || constructor == null || initMips == null) return false;
        var duplicate = codeAfter(allocation);
        if (duplicate == null || duplicate.getOpcode() != Opcodes.DUP) return false;

        method.instructions.remove(allocation);
        method.instructions.remove(duplicate);
        var args = new InsnList();
        field(args, node.name, "flags", "I");
        field(args, node.name, "fileSystem", "Lzombie/fileSystem/FileSystem;");
        field(args, node.name, "packName", "Ljava/lang/String;");
        field(args, node.name, "imageName", "Ljava/lang/String;");
        method.instructions.insertBefore(constructor, args);
        method.instructions.set(constructor, helper("decode",
            "(Ljava/io/InputStream;ZILzombie/fileSystem/FileSystem;Ljava/lang/String;Ljava/lang/String;)" + IMAGE_DESC));
        method.instructions.set(initMips, helper("initMipMaps", "(" + IMAGE_DESC + ")V"));
        return true;
    }

    static boolean patchUpload(ClassNode node) {
        var set = AsmSupport.findMethod(node, "setImageData", "(" + IMAGE_DESC + ")V");
        var generate = AsmSupport.findMethod(node, "generateHwId", "(Z)V");
        if (set == null || generate == null) return false;
        VarInsnNode uploadStart = null;
        VarInsnNode mips = null;
        LabelNode cleanup = null;
        for (var insn : generate.instructions) {
            if (!(insn instanceof LdcInsnNode marker)) continue;
            if ("TextureID.mipMaps.start".equals(marker.cst)) {
                if (!(codeBefore(marker) instanceof JumpInsnNode mipBranch)
                        || mipBranch.getOpcode() != Opcodes.IFEQ
                        || !(codeBefore(mipBranch) instanceof VarInsnNode mipFlag)
                        || mipFlag.getOpcode() != Opcodes.ILOAD
                        || !(codeBefore(mipFlag) instanceof JumpInsnNode pixelBranch)
                        || pixelBranch.getOpcode() != Opcodes.IFEQ
                        || !(codeBefore(pixelBranch) instanceof VarInsnNode pixelFlag)
                        || pixelFlag.getOpcode() != Opcodes.ILOAD || pixelFlag.var != 1) return false;
                uploadStart = pixelFlag;
                mips = mipFlag;
            }
            if ("TextureID.noMips.end".equals(marker.cst)) {
                var next = codeAfter(marker);
                while (next != null && !(next instanceof JumpInsnNode) && next.getOpcode() != Opcodes.RETURN) {
                    next = codeAfter(next);
                }
                if (!(next instanceof JumpInsnNode completed) || completed.getOpcode() != Opcodes.GOTO) return false;
                cleanup = completed.label;
            }
        }
        if (uploadStart == null || cleanup == null) return false;
        var tail = codeAfter(cleanup);
        if (!(tail instanceof VarInsnNode self) || self.getOpcode() != Opcodes.ALOAD || self.var != 0
                || !(codeAfter(tail) instanceof FieldInsnNode data) || data.getOpcode() != Opcodes.GETFIELD
                || !data.name.equals("data") || !data.desc.equals(IMAGE_DESC)) return false;

        String params = node.name + "$TextureIDAssetParams";
        String paramsDesc = "L" + params + ";";
        var prepare = new InsnList();
        var noParams = new LabelNode();
        var haveFlags = new LabelNode();
        prepare.add(new VarInsnNode(Opcodes.ALOAD, 1));
        field(prepare, node.name, "assetParams", paramsDesc);
        prepare.add(new InsnNode(Opcodes.DUP));
        prepare.add(new JumpInsnNode(Opcodes.IFNULL, noParams));
        prepare.add(new FieldInsnNode(Opcodes.GETFIELD, params, "flags", "I"));
        prepare.add(new JumpInsnNode(Opcodes.GOTO, haveFlags));
        prepare.add(noParams);
        prepare.add(new InsnNode(Opcodes.POP));
        prepare.add(new InsnNode(Opcodes.ICONST_0));
        prepare.add(haveFlags);
        prepare.add(helper("beforeAsset", "(" + IMAGE_DESC + "I)" + IMAGE_DESC));
        prepare.add(new VarInsnNode(Opcodes.ASTORE, 1));
        set.instructions.insert(prepare);

        var upload = new InsnList();
        field(upload, node.name, "data", IMAGE_DESC);
        upload.add(new VarInsnNode(Opcodes.ILOAD, 1));
        upload.add(new VarInsnNode(Opcodes.ILOAD, mips.var));
        field(upload, node.name, "internalFormat", "I");
        upload.add(helper("upload", "(" + IMAGE_DESC + "ZZI)Z"));
        upload.add(new JumpInsnNode(Opcodes.IFNE, cleanup));
        upload.add(new VarInsnNode(Opcodes.ALOAD, 0));
        field(upload, node.name, "data", IMAGE_DESC);
        upload.add(helper("restore", "(" + IMAGE_DESC + ")" + IMAGE_DESC));
        upload.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, "data", IMAGE_DESC));
        generate.instructions.insertBefore(uploadStart, upload);
        return true;
    }

    private static AbstractInsnNode codeBefore(AbstractInsnNode instruction) {
        var previous = instruction.getPrevious();
        while (previous != null && previous.getOpcode() < 0) previous = previous.getPrevious();
        return previous;
    }

    private static AbstractInsnNode codeAfter(AbstractInsnNode instruction) {
        var next = instruction.getNext();
        while (next != null && next.getOpcode() < 0) next = next.getNext();
        return next;
    }

    private static void field(InsnList instructions, String owner, String name, String descriptor) {
        instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        instructions.add(new FieldInsnNode(Opcodes.GETFIELD, owner, name, descriptor));
    }

    private static MethodInsnNode helper(String name, String descriptor) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, name, descriptor, false);
    }
}
