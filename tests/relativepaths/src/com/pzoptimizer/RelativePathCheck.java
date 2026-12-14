package com.pzoptimizer;

import java.io.File;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** RelativePathFast against the stock URI route, run from the game folder. args: game folder. */
public class RelativePathCheck {
    // ZomboidFileSystem.getRelativeFile(URI, String), 42.23
    static String stock(URI root, String string) {
        String absolutePath = new File(string).getAbsolutePath();
        URI uri = new File(absolutePath.toLowerCase(Locale.ENGLISH)).toURI();
        URI rel = root.relativize(uri);
        if (rel.equals(uri)) return string;
        String relPath = rel.getPath();
        if (string.endsWith("/") && !relPath.endsWith("/")) relPath = relPath + "/";
        return relPath;
    }

    public static void main(String[] a) throws Exception {
        var home = RelativePathFast.class.getDeclaredField("home");
        home.setAccessible(true);
        home.set(null, 1);
        URI root = new File(new File("").getAbsolutePath().toLowerCase(Locale.ENGLISH)).toURI();
        List<String> names = new ArrayList<>(List.of("a.png", "./media/X.PNG", "media/../media/a.txt", "../x.png",
            "media\\Textures\\A.png", "media//lua//x.lua", "media/./a b.png", "media/%41.png", "media/#x.png", "media/x.png/",
            "media/ui/..", "...", "media/Ünïcode.png", "media/a..b.png", "media/dir.v2/x"));
        Path base = Path.of("");
        try (Stream<Path> s = Files.walk(Path.of("media"))) {
            s.filter(Files::isRegularFile).limit(20000).forEach(p -> names.add(base.relativize(p).toString()));
        }
        int checked = 0, fast = 0, bad = 0;
        for (String n : names) {
            String mine = RelativePathFast.relative(null, n);
            checked++;
            if (mine == null) continue;
            fast++;
            String want = stock(root, n);
            if (!mine.equals(want)) {
                bad++;
                if (bad < 20) System.out.println("DIFF " + n + " -> " + mine + " / stock " + want);
            }
        }
        System.out.println("checked " + checked + ", answered " + fast + ", different " + bad);
        System.out.println(bad == 0 && fast > 1000 ? "PASS" : "FAIL");
        System.exit(bad == 0 && fast > 1000 ? 0 : 1);
    }
}
