package com.pzoptimizer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

public class RepeatedErrorsTest {
    static final String STREAM = "zombie/debug/DebugLogStream";

    public static void main(String[] a) {
        try {
            limits();
            debugLogs();
            realStream(a);
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }

    static void limits() {
        // 60 a second for 5 minutes: 10 in full, then one each 30 s, and every one left out is counted
        int logged = 0, counted = 0, total = 0;
        long now = 1_000_000;
        for (int i = 0; i < 60 * 300; i++, now += 1000 / 60) {
            int r = RepeatedErrors.check(error("same"), null, now);
            total++;
            if (r >= 0) { logged++; counted += r; }
            expect(i >= RepeatedErrors.IN_FULL || r == 0, "the first ones are all logged");
        }
        expect(logged >= 18 && logged <= 20, "logged " + logged);
        int last = RepeatedErrors.check(error("same"), null, now + RepeatedErrors.REPEAT_MS);
        expect(last + counted + logged == total, "counts add up");
        for (int i = 0; i < 50; i++) expect(RepeatedErrors.check(error("other " + i), null, now) == 0, "a different message is a different error");
        now += 10 * RepeatedErrors.QUIET_MS;
        for (int i = 0; i < RepeatedErrors.IN_FULL; i++) expect(RepeatedErrors.check(error("same"), null, now) == 0, "starts over after a quiet minute");
        expect(RepeatedErrors.check(error("same"), null, now) == -1, "then limits again");
        for (int i = 0; i < 100; i++) {
            Throwable lua = error("lua");
            lua.setStackTrace(new StackTraceElement[] {new StackTraceElement("se.krka.kahlua.vm.KahluaThread", "luaMainloop", "KahluaThread.java", 1)});
            expect(RepeatedErrors.check(new RuntimeException("outer", lua), null, now) == 0, "Lua errors are never limited");
        }
        System.out.println("  limits ok (" + logged + " of " + total + " logged)");
    }

    static Throwable error(String message) {
        Throwable t = new IllegalStateException(message);
        // The line that made it is part of the stack, and the same error always comes from the same place
        t.setStackTrace(new StackTraceElement[] {new StackTraceElement("zombie.ui.UIManager", "update", "UIManager.java", 680)});
        return t;
    }

    static void debugLogs() throws Exception {
        Path logs = Files.createTempDirectory("pzologs");
        long now = System.currentTimeMillis();
        file(logs.resolve("20-12-26_18-31-12_DebugLog.txt"), now);
        file(logs.resolve("20-12-26_18-31-12_chat.txt"), now);
        file(logs.resolve("logs_2026-12-20_18-31/20-12-26_18-20-50_DebugLog.txt"), now - 60_000);
        file(logs.resolve("logs_2026-12-20_15-00/20-12-26_14-00-00_DebugLog.txt"), now - 7_200_000);
        file(logs.resolve("logs_2026-12-01_15-00/01-12-26_14-00-00_DebugLog.txt"), now - 20L * 86_400_000);
        List<File> found = ReportBundle.recentDebugLogs(logs.toFile(), now - 86_400_000);
        expect(found.size() == 2 && found.get(0).getName().startsWith("20-12-26_18-31") && found.get(1).getName().startsWith("20-12-26_18-20"), "" + found);
        expect(ReportBundle.recentDebugLogs(logs.resolve("missing").toFile(), 0).isEmpty(), "no Logs folder");
        System.out.println("  DebugLog.txt: this session's and the one before");
    }

    static void file(Path p, long time) throws Exception {
        Files.createDirectories(p.getParent());
        Files.writeString(p, "x");
        expect(p.toFile().setLastModified(time), "set time");
    }

    // The game's own printException, stock and patched
    static void realStream(String[] a) throws Exception {
        byte[] stock;
        try (ZipFile z = new ZipFile(a[0]); InputStream in = z.getInputStream(z.getEntry(STREAM + ".class"))) {
            stock = in.readAllBytes();
        }
        byte[] patched = AsmSupport.transform(stock.clone(), RepeatedErrorsTest.class.getClassLoader(), "repeated errors", RepeatedErrors::patchDebugLogStream);
        expect(patched != null, "the patch applies");
        expect(AsmSupport.changedMethodNames(stock, patched).equals(java.util.Set.of("printException")), "only printException changes");
        List<URL> urls = new ArrayList<>();
        for (int i = 1; i < a.length; i++) urls.add(new File(a[i]).toURI().toURL());
        urls.add(new File(a[0]).toURI().toURL());
        int before = printed(urls, stock), after = printed(urls, patched);
        expect(before == 200 && after == RepeatedErrors.IN_FULL, "stock printed " + before + ", patched " + after);
        System.out.println("  game stream: stock printed " + before + ", patched " + after + " of 200");
    }

    static int printed(List<URL> urls, byte[] stream) throws Exception {
        try (URLClassLoader l = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                return name.equals("zombie.debug.DebugLogStream") ? defineClass(name, stream, 0, stream.length) : super.findClass(name);
            }
        }) {
            Class<?> severity = Class.forName("zombie.debug.LogSeverity", true, l), type = Class.forName("zombie.debug.DebugLogStream", true, l);
            Object all = severity.getField("All").get(null), error = severity.getField("Error").get(null);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            PrintStream out = new PrintStream(bytes, true);
            Constructor<?> c = type.getConstructor(PrintStream.class, PrintStream.class, PrintStream.class, severity);
            Object s = c.newInstance(out, out, out, all);
            Method print = type.getMethod("printException", Throwable.class, String.class, String.class, severity);
            for (int i = 0; i < 200; i++) print.invoke(s, error("flood"), null, "Test", error);
            return bytes.toString(StandardCharsets.UTF_8).split("Exception thrown", -1).length - 1;
        }
    }

    static void expect(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
