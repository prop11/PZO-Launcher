package com.pzoptimizer;

import java.io.StringReader;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaCallFrame;

/**
 * LuaCost through the patched KahluaThread: results unchanged, self time split right across a Lua -> Java -> Lua
 * call, the stack back to empty after a Lua error, nothing measured while off, and the cost per call on and off.
 */
public final class CostCheck {
    public static void main(String[] args) {
        try {
            System.exit(run());
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static int bad;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (!ok) bad++;
    }

    private static int run() throws Exception {
        check(CostAgent.failure == null, "transformer ran" + (CostAgent.failure == null ? "" : ": " + CostAgent.failure));
        check(CostAgent.patched, "KahluaThread loaded first, retransformed with the LuaCost hooks");

        J2SEPlatform platform = J2SEPlatform.getInstance();
        KahluaTable env = platform.newEnvironment();
        KahluaThread thread = new KahluaThread(platform, env);
        thread.debugOwnerThread = Thread.currentThread();
        env.rawset("callInner", (JavaFunction) (LuaCallFrame frame, int n) -> {
            Object[] r = thread.pcall(env.rawget("inner"), new Object[0]);
            frame.push(r.length > 1 ? r[1] : null);
            return 1;
        });
        String source = "function inner() local s = 0 for i = 1, 20000 do s = s + i end return s end\n"
            + "function outer() local s = 0 for i = 1, 20000 do s = s + i end return s + callInner() end\n"
            + "function boom() error('test boom') end\n"
            + "function empty() end\n";
        Object chunk = LuaCompiler.loadis(new StringReader(source), "costcheck", env);
        thread.pcall(chunk, new Object[0]);
        Object outer = env.rawget("outer"), boom = env.rawget("boom"), empty = env.rawget("empty");
        double expected = 2.0 * 20000 * 20001 / 2;

        // Off: nothing is measured, results as stock
        for (int i = 0; i < 50; i++) {
            Object[] r = thread.pcall(outer, new Object[0]);
            if (!Boolean.TRUE.equals(r[0]) || !(r[1] instanceof Double d) || d != expected) {
                check(false, "off: outer() = " + java.util.Arrays.toString(r));
                return 1;
            }
        }
        StringBuilder sb = new StringBuilder();
        LuaCost.handlers(sb, false, "total", "", "");
        check(!sb.toString().contains("\nH\t"), "off: nothing recorded");

        // On
        LuaCost.setFramed(true);
        for (int i = 0; i < 200; i++) {
            Object[] r = thread.pcall(outer, new Object[0]);
            if (!Boolean.TRUE.equals(r[0]) || !(r[1] instanceof Double d) || d != expected) {
                check(false, "on: outer() = " + java.util.Arrays.toString(r));
                return 1;
            }
        }
        LuaCost.endFrame(System.nanoTime(), false, false);
        sb.setLength(0);
        LuaCost.handlers(sb, false, "total", "", "");
        double outerSelf = -1, innerSelf = -1;
        long outerCalls = 0, innerCalls = 0;
        for (String line : sb.toString().split("\n")) {
            String[] c = line.split("\t", -1);
            if (!"H".equals(c[0])) continue;
            System.out.println("     " + line.replace('\t', ' '));
            if (c[4].endsWith(":outer")) {
                outerSelf = Double.parseDouble(c[6]);
                outerCalls = Long.parseLong(c[7]);
            } else if (c[4].endsWith(":inner")) {
                innerSelf = Double.parseDouble(c[6]);
                innerCalls = Long.parseLong(c[7]);
            }
        }
        check(outerCalls == 200 && innerCalls == 200, "on: 200 calls each of outer and inner (" + outerCalls + ", " + innerCalls + ")");
        double ratio = innerSelf > 0 ? outerSelf / innerSelf : -1;
        check(ratio > 0.4 && ratio < 1.8, String.format("self time: outer %.2f ms, inner %.2f ms (inner not counted twice, ratio %.2f)",
            outerSelf, innerSelf, ratio));

        // A Lua error unwinds through the hook and leaves the stack empty
        long errorsBefore = LuaCost.errorCount();
        Object[] r = thread.pcall(boom, new Object[0]);
        check(Boolean.FALSE.equals(r[0]), "boom() fails as stock: " + (r.length > 1 ? r[1] : ""));
        check(LuaCost.stackDepth() == 0, "stack empty after the error (" + LuaCost.stackDepth() + ")");
        System.out.println("     errors seen by the hook: " + (LuaCost.errorCount() - errorsBefore));
        for (String e : KahluaThread.m_errors_list) System.out.println("     [list] " + e.replace('\n', '|'));

        // Stack sampler and the flame graph export: deep() runs inside middle() inside top()
        zombie.Lua.LuaManager.thread = thread;
        // Not tail calls: a tail call replaces the caller's frame
        thread.pcall(LuaCompiler.loadis(new StringReader(
            "function deep() local s = 0 for i = 1, 3000000 do s = s + i % 7 end return s end\n"
                + "function middle() local r = deep() return r end\nfunction top() local r = middle() return r end\n"), "sampled", env), new Object[0]);
        ProfilerSampler.begin(ProfilerSampler.RECORDING);
        long until = System.nanoTime() + 600_000_000L;
        while (System.nanoTime() < until) thread.pcall(env.rawget("top"), new Object[0]);
        ProfilerSampler.end(ProfilerSampler.RECORDING);
        java.io.File folded = java.io.File.createTempFile("pzo", ".folded");
        folded.deleteOnExit();
        check(ProfilerSampler.writeFolded(folded), "folded stacks written");
        String text = java.nio.file.Files.readString(folded.toPath());
        String best = "";
        long bestN = 0;
        for (String line : text.split("\n")) {
            int sp = line.lastIndexOf(' ');
            if (sp < 0) continue;
            long n = Long.parseLong(line.substring(sp + 1));
            if (n > bestN) {
                bestN = n;
                best = line;
            }
        }
        System.out.println("     hottest stack: " + best);
        int t = best.indexOf(" top"), mi = best.indexOf(" middle"), de = best.indexOf(" deep");
        check(best.startsWith("Lua;") && t > 0 && t < mi && mi < de, "hottest stack is Lua;top;middle;deep, root first");
        sb.setLength(0);
        ProfilerSampler.reportRows(sb);
        boolean deepHot = false;
        int deepId = -1;
        for (String line : sb.toString().split("\n")) {
            String[] c = line.split("\t", -1);
            if (c[0].equals("LF") && c[4].endsWith(" deep")) {
                deepHot = Double.parseDouble(c[1]) > 50;
                deepId = Integer.parseInt(c[5]);
                System.out.println("     " + line.replace('\t', ' '));
                break;
            }
        }
        check(deepHot, "deep() has most of the self time in the samples");

        // Line heat map: the hot loop line of deep() has most of its samples
        sb.setLength(0);
        ProfilerSampler.source(sb, deepId);
        long hotLine = 0, inRange = 0;
        for (String line : sb.toString().split("\n")) {
            String[] c = line.split("\t", -1);
            if (c[0].equals("SL")) {
                inRange += Long.parseLong(c[2]);
                if (c[1].equals("1")) hotLine = Long.parseLong(c[2]);
            }
        }
        check(sb.toString().startsWith("SR\t") && hotLine > 0 && hotLine * 2 > inRange,
            "source view: line 1 (deep's loop) has most samples (" + hotLine + " of " + inRange + ")");

        // Time in failed calls
        sb.setLength(0);
        LuaCost.errorTime(sb);
        System.out.println("     " + sb.toString().trim().replace('\t', ' '));
        check(sb.toString().contains("\t1\t") && sb.toString().contains(":boom"), "failed call time: boom() counted once");

        // Zones: inside outer2(), the zone takes the loop's time off outer2's own time
        env.rawset("zb", (JavaFunction) (LuaCallFrame frame, int nArgs) -> {
            LuaCost.zoneBegin(String.valueOf(frame.get(0)));
            return 0;
        });
        env.rawset("ze", (JavaFunction) (LuaCallFrame frame, int nArgs) -> {
            LuaCost.zoneEnd();
            return 0;
        });
        thread.pcall(LuaCompiler.loadis(new StringReader(
            "function outer2() zb('myzone') local s = 0 for i = 1, 50000 do s = s + i end ze() return s end\n"
                + "function leaky() zb('open') return 1 end\n"), "zones", env), new Object[0]);
        for (int i = 0; i < 100; i++) thread.pcall(env.rawget("outer2"), new Object[0]);
        thread.pcall(env.rawget("leaky"), new Object[0]);
        check(LuaCost.stackDepth() == 0, "a zone left open is closed with its call (" + LuaCost.stackDepth() + ")");
        LuaCost.endFrame(System.nanoTime(), false, false);
        sb.setLength(0);
        LuaCost.handlers(sb, false, "total", "", "");
        double zoneMs = -1, outer2Ms = -1;
        for (String line : sb.toString().split("\n")) {
            String[] c = line.split("\t", -1);
            if (!"H".equals(c[0])) continue;
            if (c[3].equals("zone") && c[2].equals("myzone")) zoneMs = Double.parseDouble(c[6]);
            if (c[4].endsWith(":outer2")) outer2Ms = Double.parseDouble(c[6]);
        }
        check(zoneMs > 0 && zoneMs > outer2Ms, String.format("zone myzone %.2f ms holds most of outer2 (%.2f ms own)", zoneMs, outer2Ms));

        // Stutter recorder: calls go in the ring, a long frame copies itself out
        BlackBox.autoMs = 50;
        BlackBox.setOn(true);
        check(LuaCost.on, "stutter recorder keeps the profiler measuring");
        for (int f = 0; f < 3; f++) {
            long fs = System.nanoTime();
            for (int i = 0; i < 20; i++) thread.pcall(outer, new Object[0]);
            BlackBox.frame(System.nanoTime(), System.nanoTime() - fs, new double[8], false);
        }
        long fs = System.nanoTime();
        thread.pcall(outer, new Object[0]);
        BlackBox.frame(System.nanoTime(), 120_000_000L, new double[8], false);
        sb.setLength(0);
        BlackBox.rows(sb);
        String kRow = null;
        for (String line : sb.toString().split("\n")) if (line.startsWith("K\t")) kRow = line;
        System.out.println("     " + (kRow == null ? "no capture" : kRow.replace('\t', ' ')));
        check(kRow != null && kRow.split("\t")[4].equals("1") && (kRow.contains(":outer") || kRow.contains(":inner")),
            "a 120 ms frame was captured on its own, with its Lua in it");
        int snap = BlackBox.snapshot();
        sb.setLength(0);
        BlackBox.detail(sb, snap, -1);
        int frames = 0, cl = 0, ct = 0;
        for (String line : sb.toString().split("\n")) {
            if (line.startsWith("FR\t")) frames++;
            if (line.startsWith("CL\t")) cl++;
            if (line.startsWith("CT\t")) ct++;
        }
        check(snap > 0 && frames == 4 && cl > 0 && ct > 0, "snapshot holds 4 frames with a timeline (" + frames + ", " + cl + ", " + ct + ")");
        BlackBox.setOn(false);

        // Throttle and mute
        String key = HandlerControl.keyFor((se.krka.kahlua.vm.LuaClosure) outer, "OnTick");
        check(key.equals("@other|?:outer|OnTick"), "throttle key matches the Scripts tab columns (" + key + ")");
        HandlerControl.command("set\t" + key + "\t2\t0");
        int skipped = 0;
        for (int f = 0; f < 100; f++) {
            LiveProfiler.framesEver++;
            if (HandlerControl.skip(outer, "OnTick")) skipped++;
        }
        check(skipped == 50, "every 2nd frame: 50 of 100 skipped (" + skipped + ")");
        check(!HandlerControl.skip(boom, "OnTick"), "other handlers untouched");
        HandlerControl.command("set\t" + key + "\t1\t0.2");
        boolean muted = HandlerControl.skip(outer, "OnTick");
        Thread.sleep(260);
        boolean back = !HandlerControl.skip(outer, "OnTick");
        check(muted && back && !HandlerControl.any, "mute for 0.2 s runs out by itself");

        // HTML viewer: plain ASCII, data inside
        java.io.File json = java.io.File.createTempFile("pzo", ".json"), html = java.io.File.createTempFile("pzo", ".html");
        json.deleteOnExit();
        html.deleteOnExit();
        java.nio.file.Files.writeString(json.toPath(), "{\"pzo\":\"t\",\"live\":{\"mods:all\":[{\"row\":\"M\",\"mod\":\"Caf" + (char) 0xe9 + "</script>\"}]}}");
        check(ProfilerHtml.write(html, json, folded), "HTML viewer written");
        byte[] page = java.nio.file.Files.readAllBytes(html.toPath());
        boolean ascii = true;
        for (byte b : page) if (b < 0) ascii = false;
        String ps = new String(page, java.nio.charset.StandardCharsets.US_ASCII);
        check(ascii && ps.contains("Caf\\u00e9\\u003c/script>") && ps.contains("Lua;") && !ps.contains("@@DATA@@"),
            "HTML is ASCII, escapes the data and holds the stacks");

        // Cost per call
        int n = 200_000;
        for (int round = 0; round < 3; round++) {
            LuaCost.setFramed(false);
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) thread.pcall(empty, new Object[0]);
            long off = System.nanoTime() - t0;
            LuaCost.setFramed(true);
            t0 = System.nanoTime();
            for (int i = 0; i < n; i++) thread.pcall(empty, new Object[0]);
            long on = System.nanoTime() - t0;
            LuaCost.endFrame(System.nanoTime(), false, false);
            if (round == 2) {
                System.out.println(String.format("     empty pcall: %.0f ns off, %.0f ns on (+%.0f ns measured)", off / (double) n, on / (double) n,
                    (on - off) / (double) n));
                check((on - off) / (double) n < 400, "measuring costs under 0.4 us a call");
            }
        }
        LuaCost.setFramed(false);
        System.out.println(bad == 0 ? "PASS" : bad + " failed");
        return bad == 0 ? 0 : 1;
    }
}
