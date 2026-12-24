package de.audi.app.terminalmode.hmi;

import de.audi.app.terminalmode.ITerminalLogger;
import de.audi.app.terminalmode.osgi.IServiceManager;
import de.audi.app.terminalmode.smartphone.IPlayerModificationListener;
import de.audi.atip.interapp.combi.bap.audio.CombiBAPServiceAudio;
import de.audi.atip.interapp.combi.bap.audio.CombiBAPServiceTerminalModeListener;
import de.audi.atip.interapp.combi.bap.audio.CombiBAPServiceToneListener;
import de.audi.atip.interapp.combi.bap.audio.CombiBAPSourceChangeService;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import org.osgi.framework.ServiceReference;

public class DiamondCarPlaySkip implements CombiBAPServiceTerminalModeListener, CombiBAPServiceToneListener {

    private static final String PREFIX = "[DiamondCarPlaySkip] ";
    private static final String TM_SERVICE = "de.audi.atip.interapp.combi.bap.audio.CombiBAPServiceTerminalMode";
    private static final int LOG_INFO = 1000000;
    private static final int MAX_STEPS = 5;
    private static final long DOUBLE_PRESS_WINDOW_MS = 500;
    private static final long BACKWARD_COOLDOWN_MS = 500;
    private static final long SEEK_REPLY_DELAY_MS = 200;
    private static final int SWITCH_SOURCE_FAILED = 1;
    private static final String DEBUG_LOG_FILENAME = "diamondskip_debug.log";
    private static final long MAX_DEBUG_LOG_BYTES = 1048576L;
    private static final int FILE_LOG_QUEUE_SIZE = 64;
    static String[] debugMounts = new String[] {
        "/fs/sda0", "/fs/sdb0", "/fs/usb0_0", "/fs/usb1_0"
    };
    private static final Object fileLogLock = new Object();
    private static final String[] fileLogQueue = new String[FILE_LOG_QUEUE_SIZE];
    private static int fileLogHead = 0;
    private static int fileLogCount = 0;
    private static long lastLogTimeMs = 0L;
    private static Thread fileLogThread = null;

    private final ITerminalLogger logger;
    private final IServiceManager serviceManager;
    private final IPlayerModificationListener player;
    private final Object skipLock = new Object();
    private final Object playerLock = new Object();
    private boolean pendingForward = false;
    private boolean pendingArmed = false;
    private int pendingGeneration = 0;
    private long pendingSinceMs = 0;
    private long pendingArmStartMs = 0;
    private long pendingDeadlineMs = 0;
    private long cooldownStartMs = 0;
    private long cooldownUntilMs = 0;
    private boolean shutdown = false;
    private Thread timerThread = null;

    public DiamondCarPlaySkip(ITerminalLogger logger, IServiceManager serviceManager,
                              IPlayerModificationListener player) {
        this.logger = logger;
        this.serviceManager = serviceManager;
        this.player = player;
    }

    void start() {
        synchronized (this.skipLock) {
            try {
                ensureTimerThreadLocked();
            } catch (Throwable t) {
                log(this.logger, concat("pre-starting timer thread failed: ", t));
            }
        }
    }

    public void skip(int count) {
        try {
            log(this.logger, concat("cluster skip received, count=", count));
            if (count == 0 || count == 1 || count == 2) {
                boolean doublePress = false;
                boolean coalesced = false;
                int generation = 0;
                long elapsedMs = 0;
                long cooldownRemaining = 0;
                long now = System.currentTimeMillis();
                synchronized (this.skipLock) {
                    if (this.cooldownUntilMs > 0) {
                        if (now < this.cooldownStartMs) {
                            this.cooldownStartMs = 0;
                            this.cooldownUntilMs = 0;
                        } else if (now < this.cooldownUntilMs) {
                            cooldownRemaining = this.cooldownUntilMs - now;
                        } else {
                            this.cooldownStartMs = 0;
                            this.cooldownUntilMs = 0;
                        }
                    }
                    if (cooldownRemaining == 0) {
                        if (count == 2) {
                            this.pendingForward = false;
                            this.pendingArmed = false;
                            this.pendingGeneration++;
                            this.cooldownStartMs = now;
                            this.cooldownUntilMs = now + BACKWARD_COOLDOWN_MS;
                            this.skipLock.notifyAll();
                            coalesced = true;
                        } else if (this.pendingForward) {
                            this.pendingForward = false;
                            this.pendingArmed = false;
                            this.pendingGeneration++;
                            elapsedMs = now - this.pendingSinceMs;
                            this.cooldownStartMs = now;
                            this.cooldownUntilMs = now + BACKWARD_COOLDOWN_MS;
                            this.skipLock.notifyAll();
                            doublePress = true;
                        } else {
                            this.pendingForward = true;
                            this.pendingArmed = false;
                            this.pendingGeneration++;
                            this.pendingSinceMs = now;
                            generation = this.pendingGeneration;
                        }
                    }
                }
                if (cooldownRemaining > 0) {
                    log(this.logger, concatLong("skip ignored during backward cooldown, remainingMs=", cooldownRemaining));
                    reportSkipResult(true);
                    return;
                }
                if (coalesced) {
                    log(this.logger, "coalesced double press (count=2), skipping backward");
                    boolean ok = sendSkip(false, 1);
                    reportSkipResult(ok);
                    return;
                }
                if (doublePress) {
                    log(this.logger, concatLong("double press detected, elapsedMs=", elapsedMs));
                    boolean ok = sendSkip(false, 1);
                    reportSkipResult(ok);
                } else {
                    reportSkipResult(true);
                    boolean armed = false;
                    boolean fallbackForward = false;
                    synchronized (this.skipLock) {
                        if (!this.shutdown && this.pendingForward && this.pendingGeneration == generation) {
                            long armStart = System.currentTimeMillis();
                            this.pendingArmStartMs = armStart;
                            this.pendingDeadlineMs = armStart + DOUBLE_PRESS_WINDOW_MS;
                            this.pendingArmed = true;
                            try {
                                ensureTimerThreadLocked();
                                this.skipLock.notifyAll();
                                armed = true;
                            } catch (Throwable t) {
                                log(this.logger, concat("double press timer failed, skipping forward immediately: ", t));
                                this.pendingForward = false;
                                this.pendingArmed = false;
                                this.pendingGeneration++;
                                fallbackForward = true;
                            }
                        }
                    }
                    if (armed) {
                        log(this.logger, concatLong("armed forward timer, windowMs=", DOUBLE_PRESS_WINDOW_MS));
                    } else if (fallbackForward) {
                        sendSkip(true, 1);
                    }
                }
                return;
            }

            cancelPendingSkip();
            boolean forward = count >= 0;
            int steps = count == Integer.MIN_VALUE ? MAX_STEPS : (count < 0 ? -count : count);
            if (steps > MAX_STEPS) {
                steps = MAX_STEPS;
            }
            boolean ok = sendSkip(forward, steps);
            reportSkipResult(ok);
        } catch (Throwable t) {
            log(this.logger, concat("skip handler error: ", t));
            reportSkipResult(false);
        }
    }

    private void ensureTimerThreadLocked() {
        if (this.shutdown) {
            return;
        }
        if (this.timerThread == null || !this.timerThread.isAlive()) {
            Thread t = new Thread(new Runnable() {
                public void run() {
                    timerLoop();
                }
            }, "DiamondCarPlaySkip-timer");
            t.setDaemon(true);
            t.start();
            this.timerThread = t;
        }
    }

    private void timerLoop() {
        try {
            while (true) {
                boolean shouldFire = false;
                synchronized (this.skipLock) {
                    while (!this.shutdown && (!this.pendingForward || !this.pendingArmed)) {
                        try {
                            this.skipLock.wait();
                        } catch (InterruptedException e) {
                            if (this.pendingForward) {
                                this.pendingForward = false;
                                this.pendingArmed = false;
                                this.pendingGeneration++;
                            }
                            log(this.logger, "double press timer interrupted while idle, exiting");
                            return;
                        }
                    }
                    if (this.shutdown) {
                        return;
                    }
                    int gen = this.pendingGeneration;
                    long start = this.pendingArmStartMs;
                    long deadline = this.pendingDeadlineMs;
                    while (!this.shutdown && this.pendingForward && this.pendingArmed && this.pendingGeneration == gen) {
                        long now = System.currentTimeMillis();
                        long remaining = now < start ? 0 : deadline - now;
                        if (remaining <= 0) {
                            this.pendingForward = false;
                            this.pendingArmed = false;
                            this.pendingGeneration++;
                            shouldFire = true;
                            break;
                        }
                        try {
                            this.skipLock.wait(remaining);
                        } catch (InterruptedException e) {
                            if (this.pendingForward && this.pendingGeneration == gen) {
                                this.pendingForward = false;
                                this.pendingArmed = false;
                                this.pendingGeneration++;
                            }
                            log(this.logger, "double press timer interrupted, pending skip cancelled");
                            return;
                        }
                    }
                }
                if (shouldFire) {
                    log(this.logger, "forward timer expired, sending forward skip");
                    sendSkip(true, 1);
                }
            }
        } catch (Throwable t) {
            synchronized (this.skipLock) {
                this.pendingForward = false;
                this.pendingArmed = false;
                this.pendingGeneration++;
            }
            log(this.logger, concat("double press timer error: ", t));
        } finally {
            synchronized (this.skipLock) {
                if (this.timerThread == Thread.currentThread()) {
                    this.timerThread = null;
                }
            }
        }
    }

    void cancelPendingSkip() {
        synchronized (this.skipLock) {
            if (this.pendingForward) {
                this.pendingForward = false;
                this.pendingArmed = false;
                this.pendingGeneration++;
                this.skipLock.notifyAll();
            }
        }
    }

    void shutdown() {
        synchronized (this.skipLock) {
            this.shutdown = true;
            this.pendingForward = false;
            this.pendingArmed = false;
            this.cooldownStartMs = 0;
            this.cooldownUntilMs = 0;
            this.pendingGeneration++;
            this.skipLock.notifyAll();
        }
    }

    private boolean sendSkip(boolean forward, int steps) {
        try {
            synchronized (this.playerLock) {
                for (int i = 0; i < steps; i++) {
                    this.player.skipButton(forward, false);
                    this.player.skipButton(forward, true);
                }
            }
            log(this.logger, forward ? "sent CarPlay skip forward" : "sent CarPlay skip backward");
            return true;
        } catch (Throwable t) {
            log(this.logger, concat("skip failed: ", t));
            return false;
        }
    }

    private void reportSkipResult(final boolean ok) {
        withClusterService(new ClusterCall() {
            public void call(Object service) {
                ((CombiBAPServiceAudio) service).skipResult(ok);
                log(logger, ok ? "reported skip result: success" : "reported skip result: failed");
            }
        }, "skipResult");
    }

    interface ClusterCall {
        void call(Object service);
    }

    private void withClusterService(ClusterCall action, String what) {
        try {
            Class serviceClass = Class.forName(TM_SERVICE);
            ServiceReference[] refs = this.serviceManager.getServiceReferences(serviceClass);
            if (refs == null || refs.length == 0) {
                log(this.logger, concat("cluster service not found for ", what));
                return;
            }
            try {
                Object service = this.serviceManager.getService(refs[0]);
                if (service instanceof CombiBAPServiceAudio) {
                    action.call(service);
                } else {
                    log(this.logger, concat("cluster service has unexpected type for ", what));
                }
            } finally {
                this.serviceManager.releaseService(refs[0]);
            }
        } catch (Throwable t) {
            log(this.logger, concat(concat(what, " failed: "), t));
        }
    }

    public void startSeek(int direction) {
        cancelPendingSkip();
        log(this.logger, concat("startSeek not supported for CarPlay, reporting seek stopped: ", direction));
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(SEEK_REPLY_DELAY_MS);
                } catch (InterruptedException e) {
                }
                reportSeekStopped();
            }
        }, "DiamondCarPlaySkip-seek");
        t.setDaemon(true);
        t.start();
    }

    public void cancelSeek() {
        log(this.logger, "cancelSeek, reporting seek stopped");
        reportSeekStopped();
    }

    private void reportSeekStopped() {
        withClusterService(new ClusterCall() {
            public void call(Object service) {
                ((CombiBAPServiceAudio) service).updateSeekStatus(false);
            }
        }, "updateSeekStatus");
    }

    public void setActiveSourceState(final int a, final int b) {
        log(this.logger, concat("setActiveSourceState echoed back: ", a));
        withClusterService(new ClusterCall() {
            public void call(Object service) {
                ((CombiBAPServiceAudio) service).updateActiveSourceState(a, b);
            }
        }, "updateActiveSourceState");
    }

    public void selectListEntry(int entry) {
        log(this.logger, concat("ignored selectListEntry ", entry));
    }

    public void selectListEntryPresetList(int entry) {
        log(this.logger, concat("ignored selectListEntryPresetList ", entry));
    }

    public void selectListEntryFavoriteList(int entry) {
        log(this.logger, concat("ignored selectListEntryFavoriteList ", entry));
    }

    public void selectListEntrySiriusAlertList(int entry) {
        log(this.logger, concat("ignored selectListEntrySiriusAlertList ", entry));
    }

    public void selectListEntryLastStationList(int entry) {
        log(this.logger, concat("ignored selectListEntryLastStationList ", entry));
    }

    public void setPreferredList(final int list) {
        log(this.logger, concat("setPreferredList echoed back: ", list));
        withClusterService(new ClusterCall() {
            public void call(Object service) {
                ((CombiBAPServiceAudio) service).updatePreferredList(list);
            }
        }, "updatePreferredList");
    }

    public void getNextListPos(int a, int b) {
        log(this.logger, concat("ignored getNextListPos ", a));
    }

    public void switchSource(int sourceType, int slot, int partition) {
        cancelPendingSkip();
        log(this.logger, concat("switchSource not supported for CarPlay, reporting failure: ", sourceType));
        withClusterService(new ClusterCall() {
            public void call(Object service) {
                if (service instanceof CombiBAPSourceChangeService) {
                    ((CombiBAPSourceChangeService) service).switchSourceResult(SWITCH_SOURCE_FAILED);
                }
            }
        }, "switchSourceResult");
    }

    public void activateSource(int source) {
        log(this.logger, concat("ignored activateSource ", source));
    }

    public void requestCoverArt(long id, int size) {
        log(this.logger, "ignored requestCoverArt");
    }

    public void setMuteState(boolean muted) {
        log(this.logger, "ignored setMuteState");
    }

    public void setVolume(int a, int b) {
        log(this.logger, "ignored setVolume");
    }

    private static final String SELF = "de.audi.app.terminalmode.hmi.DiamondCarPlaySkip";
    private static final String[] LISTENER_INTERFACES = new String[] {
        "de.audi.atip.interapp.combi.bap.audio.CombiBAPServiceTerminalModeListener",
        "de.audi.atip.interapp.combi.bap.audio.CombiBAPServiceToneListener"
    };

    static String compatibilityProblem() {
        try {
            Class self = Class.forName(SELF);
            for (int i = 0; i < LISTENER_INTERFACES.length; i++) {
                Class iface = Class.forName(LISTENER_INTERFACES[i]);
                if (!iface.isAssignableFrom(self)) {
                    return concat("handler does not implement ", LISTENER_INTERFACES[i]);
                }
                Method[] methods = iface.getMethods();
                for (int m = 0; m < methods.length; m++) {
                    Method impl;
                    try {
                        impl = self.getMethod(methods[m].getName(), methods[m].getParameterTypes());
                    } catch (NoSuchMethodException e) {
                        return concat("missing method ", methods[m].getName());
                    }
                    if (Modifier.isAbstract(impl.getModifiers()) || impl.getDeclaringClass() != self
                            || impl.getReturnType() != methods[m].getReturnType()) {
                        return concat("listener method not handled: ", methods[m].getName());
                    }
                }
            }
            Class player = Class.forName("de.audi.app.terminalmode.smartphone.IPlayerModificationListener");
            player.getMethod("skipButton", new Class[] { Boolean.TYPE, Boolean.TYPE });
            Class audio = Class.forName("de.audi.atip.interapp.combi.bap.audio.CombiBAPServiceAudio");
            audio.getMethod("skipResult", new Class[] { Boolean.TYPE });
            audio.getMethod("updateSeekStatus", new Class[] { Boolean.TYPE });
            audio.getMethod("updateActiveSourceState", new Class[] { Integer.TYPE, Integer.TYPE });
            audio.getMethod("updatePreferredList", new Class[] { Integer.TYPE });
            Class tm = Class.forName(TM_SERVICE);
            if (!audio.isAssignableFrom(tm)) {
                return "CarPlay cluster service has a different type";
            }
            return null;
        } catch (Throwable t) {
            return String.valueOf(t);
        }
    }

    static String concat(String text, int value) {
        StringBuffer sb = new StringBuffer(text);
        sb.append(value);
        return sb.toString();
    }

    static String concatLong(String text, long value) {
        StringBuffer sb = new StringBuffer(text);
        sb.append(value);
        return sb.toString();
    }

    static String concat(String text, Object value) {
        StringBuffer sb = new StringBuffer(text);
        sb.append(String.valueOf(value));
        return sb.toString();
    }

    static void log(ITerminalLogger logger, String message) {
        try {
            StringBuffer sb = new StringBuffer(PREFIX);
            sb.append(message);
            logger.hmi().log(LOG_INFO, sb.toString());
        } catch (Throwable t) {
        }
        enqueueFileLog(message);
    }

    private static void enqueueFileLog(String message) {
        try {
            long now = System.currentTimeMillis();
            synchronized (fileLogLock) {
                long delta = lastLogTimeMs == 0L ? 0L : (now - lastLogTimeMs);
                lastLogTimeMs = now;

                StringBuffer line = new StringBuffer();
                line.append(now);
                line.append(" (+");
                line.append(delta);
                line.append("ms) ");
                line.append(PREFIX);
                line.append(message);
                line.append('\n');

                if (fileLogCount == FILE_LOG_QUEUE_SIZE) {
                    fileLogHead = (fileLogHead + 1) % FILE_LOG_QUEUE_SIZE;
                    fileLogCount--;
                }
                int tail = (fileLogHead + fileLogCount) % FILE_LOG_QUEUE_SIZE;
                fileLogQueue[tail] = line.toString();
                fileLogCount++;

                if (fileLogThread == null || !fileLogThread.isAlive()) {
                    Thread t = new Thread(new Runnable() {
                        public void run() {
                            fileLogLoop();
                        }
                    }, "DiamondCarPlaySkip-filelog");
                    t.setDaemon(true);
                    t.start();
                    fileLogThread = t;
                }
                fileLogLock.notifyAll();
            }
        } catch (Throwable t) {
        }
    }

    private static void fileLogLoop() {
        try {
            while (true) {
                StringBuffer batch = new StringBuffer();
                synchronized (fileLogLock) {
                    while (fileLogCount == 0) {
                        try {
                            fileLogLock.wait();
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    while (fileLogCount > 0) {
                        batch.append(fileLogQueue[fileLogHead]);
                        fileLogQueue[fileLogHead] = null;
                        fileLogHead = (fileLogHead + 1) % FILE_LOG_QUEUE_SIZE;
                        fileLogCount--;
                    }
                }
                writeDebugLog(batch.toString());
            }
        } catch (Throwable t) {
        } finally {
            synchronized (fileLogLock) {
                if (fileLogThread == Thread.currentThread()) {
                    fileLogThread = null;
                }
            }
        }
    }

    private static void writeDebugLog(String text) {
        FileOutputStream out = null;
        try {
            File target = findDebugLogFile();
            if (target == null) {
                return;
            }
            if (target.length() >= MAX_DEBUG_LOG_BYTES) {
                return;
            }
            out = new FileOutputStream(target.getPath(), true);
            out.write(text.getBytes("UTF-8"));
            out.flush();
        } catch (Throwable t) {
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable t) {
                }
            }
        }
    }

    private static File findDebugLogFile() {
        String[] mounts = debugMounts;
        if (mounts == null) {
            return null;
        }
        for (int i = 0; i < mounts.length; i++) {
            try {
                File f = new File(mounts[i], DEBUG_LOG_FILENAME);
                if (f.isFile()) {
                    return f;
                }
            } catch (Throwable t) {
            }
        }
        return null;
    }
}
