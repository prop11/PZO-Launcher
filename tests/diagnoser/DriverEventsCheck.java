package com.pzoptimizer;

import java.util.List;
import java.util.Set;

/** The NVIDIA layouts are the ones people posted on its forum; the AMD and Windows ones come from a real PC. */
public final class DriverEventsCheck {
    private static final Set<String> EXES = Set.of("ProjectZomboid64.exe");
    private static final long SINCE = java.time.LocalDateTime.of(2026, 12, 21, 1, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
    private static final String NV = "Unable to recover from a kernel exception. The application must close.\n\n\nError code: 3 (subcode 2)\n (pid=%s tid=8884 projectzomboid64.exe 64bit)";

    public static void main(String[] args) {
        expect("nvidia, ours", event("NVIDIA OpenGL Driver", 1, data(NV.formatted("8472"))), 8472, DriverEvents.CRASH);
        expect("nvidia, any run", event("NVIDIA OpenGL Driver", 1, data(NV.formatted("8472"))), -1, DriverEvents.CRASH);
        expect("nvidia, renamed source", event("NVIDIA OpenGL Driver-1234-ab", 1, data(NV.formatted("8472"))), 8472, DriverEvents.CRASH);
        expect("nvidia, another program", event("NVIDIA OpenGL Driver", 1, data(NV.formatted("99"))), 8472, null);
        expect("nvidia, no program named", event("NVIDIA OpenGL Driver", 1, data("The GPU has been disconnected. Error code: 10")), 8472, DriverEvents.OTHER);
        expect("nvidia kernel driver", event("nvlddmkm", 153, data("\\Device\\Video3") + data("Error occurred on GPUID: 100")), 8472, DriverEvents.OTHER);
        expect("amd suffix", event("amduw23g-206915-0f6fb46c", 7, data("Display is not active")), 8472, DriverEvents.OTHER);
        expect("reset", event("Display", 4101, data("amduw23g") + "<Data></Data>"), 8472, DriverEvents.RESET);
        expect("auto hdr advert", event("Display", 4127, ""), 8472, null);
        expect("unrelated source", event("Application Hang", 1002, data("ProjectZomboid64.exe pid=8472")), 8472, null);
        expect("reset today", wer("141", "20261221"), 8472, DriverEvents.RESET);
        expect("old reset logged again", wer("141", "20261217"), 8472, null);
        expect("not a gpu live dump", wer("1b8", "20261221"), 8472, null);
        String path = DriverEvents.lines(event("NVIDIA OpenGL Driver", 1, data("pid=5 C:\\Users\\Some Name\\x\\ProjectZomboid64.exe")), SINCE, 5, EXES).get(0);
        if (path.contains("Some Name") || !path.contains("ProjectZomboid64.exe")) throw new AssertionError(path);
        System.out.println("PASS driver events");
        for (String line : WindowsCrashEvents.since(System.currentTimeMillis() - 7L * 86_400_000, "")) System.out.println("  this PC: " + line);
    }

    private static String event(String provider, int id, String data) {
        return "<Event xmlns='x'><System><Provider Name='" + provider + "' Guid='{0}'/><EventID Qualifiers='0'>" + id
            + "</EventID><TimeCreated SystemTime='2026-12-21T01:39:30.1Z'/></System><EventData>" + data + "</EventData></Event>";
    }

    private static String wer(String code, String day) {
        return event("Windows Error Reporting", 1001, "<Data Name='EventName'>LiveKernelEvent</Data><Data Name='P1'>" + code
            + "</Data><Data Name='AttachedFiles'>\n\\\\?\\C:\\WINDOWS\\LiveKernelReports\\WATCHDOG\\WATCHDOG-" + day + "-1518.dmp\n</Data>");
    }

    private static String data(String value) {
        return "<Data>" + value.replace("<", "&lt;") + "</Data>";
    }

    private static void expect(String what, String xml, long pid, String prefix) {
        List<String> got = DriverEvents.lines(xml, SINCE, pid, EXES);
        boolean ok = prefix == null ? got.isEmpty() : got.size() == 1 && got.get(0).startsWith(prefix);
        if (!ok) throw new AssertionError(what + ": " + got);
        System.out.println("PASS " + what + (prefix == null ? "" : " -> " + got.get(0)));
    }
}
