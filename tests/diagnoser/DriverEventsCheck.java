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
        String low = event("NVIDIA OpenGL Driver", 2, data("The Nvidia Quadro driver detected high GPU memory usage. This will impact application performance.\n (pid=2264 projectzomboid64.exe 64bit)"));
        expect("nvidia low memory", low, 2264, DriverEvents.MEMORY);
        expect("nvidia other warning", event("NVIDIA OpenGL Driver", 9, data("pid=8472")).replace("<TimeCreated", "<Level>3</Level><TimeCreated"), 8472, DriverEvents.OTHER);

        // The same crash as Windows 10 (no names, no 0x) and Windows 11 write it
        String[] values = {"ProjectZomboid64.exe", "0.0.0.0", "68784bb1", "unknown", "0.0.0.0", "00000000", "c0000005", "000001f2a4b1c2d3",
            "8d8", "01dd9100aabbccdd", "K:\\Games\\ProjectZomboid64.exe", "unknown", "guid", "", ""};
        StringBuilder plain = new StringBuilder();
        for (String v : values) plain.append(data(v));
        String named = "<Data Name='AppName'>ProjectZomboid64.exe</Data><Data Name='ModuleName'>unknown</Data><Data Name='ModuleVersion'>0.0.0.0</Data>"
            + "<Data Name='ExceptionCode'>c0000005</Data><Data Name='FaultingOffset'>000001f2a4b1c2d3</Data><Data Name='ProcessId'>0x8d8</Data>"
            + "<Data Name='ModulePath'>unknown</Data>";
        for (String layout : new String[] {plain.toString(), named}) {
            List<String> got = WindowsCrashEvents.crashes(event("Application Error", 1000, layout), 2264, EXES);
            if (got.size() != 1 || !got.get(0).contains("(pid 2264) crashed in unknown 0.0.0.0, exception 0xc0000005 (access violation)")) {
                throw new AssertionError(got);
            }
            if (AhriCrashGuard.namesModule(got)) throw new AssertionError("an unknown module clears nobody");
            System.out.println("PASS crash record -> " + got.get(0));
        }
        if (!WindowsCrashEvents.crashes(event("Application Error", 1000, plain.toString()), 5, EXES).isEmpty()) throw new AssertionError("another run");
        if (!AhriCrashGuard.namesModule(List.of(WindowsCrashEvents.CRASH + "x: a.exe (pid 1) crashed in ntdll.dll 1.0"))) throw new AssertionError("named module");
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
