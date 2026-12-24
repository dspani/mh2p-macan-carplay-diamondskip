import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;

public class Harness {
    static List<String> calls = new ArrayList<>();
    static Object registered;
    static Class<?> c(String n) throws Exception { return Class.forName(n); }

    static Object proxy(String iface, InvocationHandler h) throws Exception {
        return Proxy.newProxyInstance(Harness.class.getClassLoader(), new Class<?>[]{ c(iface) }, h);
    }

    public static void main(String[] a) throws Exception {
        Object tmService = proxy("de.audi.atip.interapp.combi.bap.audio.CombiBAPServiceTerminalMode", (p, m, args) -> {
            calls.add("cluster." + m.getName() + Arrays.toString(args)); return null; });
        Object ref = proxy("org.osgi.framework.ServiceReference", (p, m, args) -> m.getName().equals("toString") ? "ref" : null);
        Object tracker = proxy("de.audi.app.terminalmode.osgi.IServiceTracker", (p, m, args) -> {
            calls.add("tracker." + m.getName()); return null; });
        Object sm = proxy("de.audi.app.terminalmode.osgi.IServiceManager", (p, m, args) -> {
            switch (m.getName()) {
                case "createServiceTracker":
                    calls.add("createServiceTracker(" + ((Class<?>) args[0]).getName() + ", " + args[1].getClass().getName() + ")");
                    return tracker;
                case "registerService":
                    registered = args[1];
                    calls.add("registerService(" + ((Class<?>) args[0]).getName() + ", " + args[1].getClass().getName() + ")");
                    return proxy("org.osgi.framework.ServiceRegistration", (pp, mm, aa) -> null);
                case "unregisterService": calls.add("unregisterService"); return null;
                case "getServiceReferences":
                    calls.add("getServiceReferences(" + ((Class<?>) args[0]).getName() + ")");
                    Object arr = Array.newInstance(c("org.osgi.framework.ServiceReference"), 1);
                    Array.set(arr, 0, ref); return arr;
                case "getService": return tmService;
                case "releaseService": calls.add("releaseService"); return null;
            }
            return null;
        });
        Object player = proxy("de.audi.app.terminalmode.smartphone.IPlayerModificationListener", (p, m, args) -> {
            calls.add("carplay." + m.getName() + Arrays.toString(args)); return null; });
        Object logger = proxy("de.audi.app.terminalmode.ITerminalLogger", (p, m, args) -> null);
        Object props = proxy("de.audi.app.terminalmode.smartphone.ISmartphoneProperties", (p, m, args) -> null);

        Path debugDir = Files.createTempDirectory("diamondskip-harness-");
        Path debugLog = debugDir.resolve("diamondskip_debug.log");
        Files.createFile(debugLog);
        Field debugMountsField = c("de.audi.app.terminalmode.hmi.DiamondCarPlaySkip").getDeclaredField("debugMounts");
        debugMountsField.setAccessible(true);
        debugMountsField.set(null, new String[] { debugDir.toString() });

        Class<?> hook = c("de.audi.app.terminalmode.hmi.TMSkipOverJokerkey");
        System.out.println("hook loaded from: " + hook.getProtectionDomain().getCodeSource().getLocation());
        Object h = hook.getConstructor(c("de.audi.app.terminalmode.ITerminalLogger"), c("de.audi.app.terminalmode.osgi.IServiceManager"),
                c("de.audi.app.terminalmode.smartphone.ISmartphoneProperties"), c("de.audi.app.terminalmode.smartphone.IPlayerModificationListener"))
                .newInstance(logger, sm, props, player);
        hook.getMethod("init").invoke(h);
        Method skip = registered.getClass().getMethod("skip", int.class);
        calls.add("--- cluster sends single skip(1), forward expected ~500ms later"); skip.invoke(registered, 1);
        calls.add("    (immediately after single skip(1) returned)");
        Thread.sleep(650);
        calls.add("--- cluster sends relaxed double skip(1) 350ms apart, backward expected immediately on 2nd press");
        skip.invoke(registered, 1);
        Thread.sleep(350);
        skip.invoke(registered, 1);
        Thread.sleep(650);
        calls.add("--- cluster sends triple skip(1) (200ms, 200ms), backward on 2nd + 3rd ignored by 500ms cooldown");
        skip.invoke(registered, 1);
        Thread.sleep(200);
        skip.invoke(registered, 1);
        Thread.sleep(200);
        skip.invoke(registered, 1);
        Thread.sleep(650);
        calls.add("--- cluster sends coalesced skip(2), backward expected immediately");
        skip.invoke(registered, 2);
        Thread.sleep(550);
        calls.add("--- cluster sends skip(-1)"); skip.invoke(registered, -1);
        calls.add("--- cluster sends skip(0), forward expected ~500ms later"); skip.invoke(registered, 0);
        Thread.sleep(650);
        calls.add("--- cluster sends switchSource"); registered.getClass().getMethod("switchSource", int.class, int.class, int.class).invoke(registered, 1, 2, 3);
        calls.add("--- cluster sends cancelSeek"); registered.getClass().getMethod("cancelSeek").invoke(registered);
        calls.add("--- cluster sends setActiveSourceState(2,0)"); registered.getClass().getMethod("setActiveSourceState", int.class, int.class).invoke(registered, 2, 0);
        calls.add("--- cluster sends setPreferredList(3)"); registered.getClass().getMethod("setPreferredList", int.class).invoke(registered, 3);
        calls.add("--- cluster sends setVolume (tone interface)"); registered.getClass().getMethod("setVolume", int.class, int.class).invoke(registered, 1, 1);
        calls.add("--- cluster sends startSeek(0), reply expected ~200ms later"); registered.getClass().getMethod("startSeek", int.class).invoke(registered, 0);
        calls.add("    (immediately after startSeek returned)");
        Thread.sleep(500);
        calls.add("--- cluster sends skip(1) then deinit() 100ms later, pending forward must be cancelled");
        skip.invoke(registered, 1);
        Thread.sleep(100);
        hook.getMethod("deinit").invoke(h);
        Thread.sleep(850);
        for (String s : calls) System.out.println(s);
        System.out.println("=== SD card debug log output ===");
        System.out.print(new String(Files.readAllBytes(debugLog), "UTF-8"));
        Files.deleteIfExists(debugLog);
        Files.deleteIfExists(debugDir);
    }
}
