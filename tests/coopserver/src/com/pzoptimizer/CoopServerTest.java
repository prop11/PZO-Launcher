package com.pzoptimizer;

import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

// Offline check for CoopServerLaunch: the launchServer patch applies once to the real CoopMaster and passes the
// verifier inside a loader holding the whole game; mainClass() on a sample command adds the jar, the flags and
// returns the PZO entry point; CoopServerEntrypoint links against the game.
public class CoopServerTest {
    static final String OWNER = CoopServerLaunch.COOP_MASTER;

    public static void main(String[] a) {
        try {
            check(a);
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    static void check(String[] a) throws Throwable {
        String jar = a[0];
        byte[] stock;
        try (ZipFile z = new ZipFile(jar); InputStream in = z.getInputStream(z.getEntry(OWNER + ".class"))) {
            stock = in.readAllBytes();
        }
        ClassLoader cl = CoopServerTest.class.getClassLoader();
        byte[] patched = AsmSupport.transform(stock.clone(), cl, "test", CoopServerLaunch::patch);
        if (patched == null) throw new AssertionError("patch did not apply to " + jar);
        if (AsmSupport.transform(patched.clone(), cl, "test", CoopServerLaunch::patch) != null) {
            throw new AssertionError("patch applied twice");
        }

        List<URL> urls = new ArrayList<>();
        for (int i = 1; i < a.length; i++) urls.add(new File(a[i]).toURI().toURL());
        urls.add(new File(jar).toURI().toURL());
        try (Loader loader = new Loader(urls.toArray(new URL[0]), patched)) {
            try {
                Class.forName(OWNER.replace('/', '.'), true, loader);
            } catch (SecurityException | LinkageError e) {
                if (!(e instanceof NoClassDefFoundError) && !(e instanceof ExceptionInInitializerError)) {
                    throw new AssertionError("patched CoopMaster did not link", e);
                }
            } catch (Throwable expected) {
                // Static init needs a running game; verification happens before it
            }
            if (!loader.definedPatched) throw new AssertionError("patched class never defined");
            Class<?> entry = Class.forName(CoopServerLaunch.PZO_MAIN, true, loader);
            entry.getMethod("main", String[].class);
        }

        File own = new File(CoopServerLaunch.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> cmd = new ArrayList<>(List.of("java", "-Xms2048m", "-Xmx2048m", "-Djava.library.path=.",
            "-Djava.class.path=projectzomboid.jar", "-Duser.dir=.", "-XX:-OmitStackTraceInFastThrow"));
        String main = CoopServerLaunch.mainClass(cmd);
        System.out.println("command: " + cmd + " main=" + main);
        if (own.isFile()) {
            if (!CoopServerLaunch.PZO_MAIN.equals(main)) throw new AssertionError("expected the PZO entry point");
            if (!cmd.get(4).endsWith(File.pathSeparator + own.getAbsolutePath())) throw new AssertionError("jar not added to classpath");
            if (!cmd.contains("-XX:+EnableDynamicAgentLoading") || !cmd.contains("-Dpzo.coopServer=1")) throw new AssertionError("flags missing");
            List<String> again = new ArrayList<>(cmd.subList(0, cmd.indexOf("-Duser.dir=.") + 1));
            int before = again.get(4).length();
            CoopServerLaunch.mainClass(again);
            if (again.get(4).length() != before) throw new AssertionError("jar added twice");
        } else {
            // Engine as a classes folder: no jar to hand over to, so the stock server must start
            if (!CoopServerLaunch.STOCK_MAIN.equals(main) || cmd.size() != 7) throw new AssertionError("fallback changed the command");
        }
        System.out.println("coop server patch OK on " + jar + " (engine " + (own.isFile() ? "jar" : "folder, fallback path") + ")");
    }

    static final class Loader extends URLClassLoader {
        final byte[] patched;
        boolean definedPatched;

        Loader(URL[] urls, byte[] patched) {
            super(urls, ClassLoader.getPlatformClassLoader());
            this.patched = patched;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (name.equals(OWNER.replace('/', '.'))) {
                definedPatched = true;
                return defineClass(name, patched, 0, patched.length);
            }
            return super.findClass(name);
        }
    }
}
