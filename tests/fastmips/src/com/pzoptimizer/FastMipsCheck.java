package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.lwjgl.stb.STBDXT;
import org.lwjgl.system.MemoryUtil;
import zombie.core.textures.ImageData;
import zombie.core.textures.MipMapLevel;

/** "patch <in> <out>" writes the patched ImageData; "digest <pack> <pages>" prints a digest of every level of every image. */
public final class FastMipsCheck {
    public static void main(String[] args) throws Exception {
        if (args[0].equals("patch")) {
            ClassNode node = new ClassNode();
            new ClassReader(Files.readAllBytes(Path.of(args[1]))).accept(node, ClassReader.SKIP_FRAMES);
            if (!FastMipsPatch.patch(node)) throw new AssertionError("ImageData not patched");
            ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
                @Override
                protected String getCommonSuperClass(String a, String b) {
                    return "java/lang/Object";
                }
            };
            node.accept(w);
            Files.createDirectories(Path.of(args[2]).getParent());
            Files.write(Path.of(args[2]), w.toByteArray());
            return;
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long[] ns = new long[3];
        Random random = new Random(7);
        int images = 0;
        int[][] sizes = {{1, 1}, {1, 8}, {8, 1}, {2, 2}, {3, 5}, {16, 64}, {64, 16}, {33, 65}, {256, 256}};
        for (int[] size : sizes) for (int kind = 0; kind < 4; kind++) for (int keep = 0; keep < 2; keep++) {
            ImageData image = new ImageData(size[0], size[1]);
            ByteBuffer b = image.getData().getBuffer();
            for (int i = 0; i < image.getWidthHW() * image.getHeightHW(); i++) {
                int p = random.nextInt();
                if (kind == 1 && random.nextInt(3) > 0) p &= 0xFFFFFF00;
                if (kind == 2) p |= 255;
                if (kind == 3 && random.nextBoolean()) p = 0;
                b.putInt(i * 4, p);
            }
            image.preserveTransparentColor = keep == 1;
            add(digest, image, ns);
            images++;
        }
        long bytes = 0;
        try (FileChannel pack = FileChannel.open(Path.of(args[1]))) {
            var map = pack.map(FileChannel.MapMode.READ_ONLY, 0, pack.size());
            int pages = Integer.parseInt(args[2]);
            for (int i = 0; i < map.limit() - 8 && pages > 0; i++) {
                if (map.get(i) != (byte) 0x89 || map.getLong(i) != 0x89504e470d0a1a0aL) continue;
                int end = i + 8;
                while (map.getInt(end + 4) != 0x49454e44) end += map.getInt(end) + 12;
                byte[] png = new byte[end + 12 - i];
                map.get(i, png);
                i = end + 11;
                long t = System.nanoTime();
                ImageData image = new ImageData(new ByteArrayInputStream(png), false);
                ns[0] += System.nanoTime() - t;
                bytes += (long) image.getWidthHW() * image.getHeightHW() * 4;
                add(digest, image, ns);
                images++;
                pages--;
            }
        }
        System.out.println("DIGEST " + HexFormat.of().formatHex(digest.digest()) + " " + images);
        System.out.printf("TIME decode %.0f ms, mips %.0f ms, BC3 %.0f ms for %d MB of base pixels%n", ns[0] / 1e6, ns[1] / 1e6, ns[2] / 1e6, bytes >> 20);
        System.exit(0);
    }

    private static void add(MessageDigest digest, ImageData image, long[] ns) {
        long t = System.nanoTime();
        image.initMipMaps();
        ns[1] += System.nanoTime() - t;
        for (int i = 0; i < image.getMipMapCount(); i++) {
            MipMapLevel level = image.getMipMapData(i);
            ByteBuffer b = level.getBuffer();
            if (b.position() != 0) throw new AssertionError("buffer not rewound");
            byte[] copy = new byte[level.width * level.height * 4];
            b.get(0, copy);
            digest.update(copy);
            if (level.width < 4 || level.height < 4) continue;
            long out = MemoryUtil.nmemAlloc(16), block = MemoryUtil.nmemAlloc(64), from = MemoryUtil.memAddress(b, 0);
            t = System.nanoTime();
            for (int y = 0; y < level.height; y += 4) for (int x = 0; x < level.width; x += 4) {
                for (int r = 0; r < 4; r++) MemoryUtil.memCopy(from + ((long) (y + r) * level.width + x) * 4, block + r * 16, 16);
                STBDXT.nstb_compress_dxt_block(out, block, 1, STBDXT.STB_DXT_HIGHQUAL);
            }
            ns[2] += System.nanoTime() - t;
            MemoryUtil.nmemFree(out);
            MemoryUtil.nmemFree(block);
        }
        image.dispose();
    }
}
