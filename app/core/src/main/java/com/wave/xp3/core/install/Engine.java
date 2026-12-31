package com.wave.xp3.core.install;

import com.wave.xp3.core.root.Facts;
import com.wave.xp3.core.root.PmResult;
import com.wave.xp3.core.root.Scripts;
import com.wave.xp3.core.root.Shell;
import com.wave.xp3.core.root.Watchdog;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Carries out a {@link Plan} through root, and says how it is going (design
 * section 4, "Doing things"). Plain Java: the phone comes in through
 * {@link Shell} (the `su` shell) and {@link Platform} (what only Android can
 * read), so the whole state machine runs on a desktop JVM against a fake
 * `su`.
 *
 * Downloads go to the cache first, up to {@link #PARALLEL} at once, each
 * checked for size and SHA-256. When they have all ended, the steps run one
 * at a time in the plan's order: check the file is what the manifest says,
 * install or remove through root, record the receipt, delete the download.
 * When the phone hasn't room for every download together, the plan goes in
 * rounds of as many as fit ({@link #download}). A module also goes on the boot
 * watchdog's pending list, and before the first module the watchdog's own
 * scripts are put in place if the phone's are missing or older. Wave's own
 * update is always the last step and runs detached (Android stops Wave to
 * replace it). The first failure stops the run: what is left is reported as
 * not done, since later steps may depend on the failed one. A failed download
 * is its step's failure, so the steps before it still run, and the downloads
 * after it stop at once.
 */
public final class Engine {

    /** What only Android knows. */
    public interface Platform {
        /** Where downloads go (cache/downloads); emptied after every run. */
        File downloads();

        /** What the platform reads from an APK, against the phone's copy. */
        Apk read(File apk, String packageName);

        /** Wave's own launcher activity, to start again after updating itself. */
        String selfActivity();
    }

    /**
     * How apps are installed when not through root: on a phone without it,
     * the app hands them to Android's (or the Updater's) installer and waits
     * for its answer. Modules always need root.
     */
    public interface Apps {
        /**
         * Installs `apk` and returns the answer; blocks until there is one.
         * For Wave itself (`self`) it may never return, as Android stops
         * Wave to replace it.
         */
        PmResult install(File apk, String packageName, boolean self) throws IOException;

        PmResult uninstall(String packageName) throws IOException;
    }

    /** An APK as the platform read it. */
    public static final class Apk {
        /** Null when the file couldn't be read as an app. */
        public final String packageName;
        public final String versionName;
        public final long versionCode;
        /** The phone's copy's versionCode, -1 when not installed. */
        public final long phoneCode;
        public final String phoneVersion;
        /** Signed with the same key as the phone's copy. */
        public final boolean sameKey;

        public Apk(String packageName, String versionName, long versionCode, long phoneCode, String phoneVersion,
                boolean sameKey) {
            this.packageName = packageName;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.phoneCode = phoneCode;
            this.phoneVersion = phoneVersion;
            this.sameKey = sameKey;
        }
    }

    public enum Phase { WAITING, PREPARING, DOWNLOADING, CHECKING, INSTALLING, REMOVING, DONE, FAILED, SKIPPED }

    /** Where one step is. */
    public static final class Item {
        public final Plan.Step step;
        public volatile Phase phase = Phase.WAITING;
        /** 0-100 while downloading, else -1. */
        public volatile int percent = -1;
        /** Why it failed or was skipped; for a step done, a note or null. */
        public volatile String message;

        Item(Plan.Step step) {
            this.step = step;
        }

        @Override
        public String toString() {
            return step.op + " " + step.id + ": " + phase + (message != null ? " (" + message + ")" : "");
        }
    }

    public interface Listener {
        /** Something changed; called on the engine's or a download's thread, one call at a time. */
        void changed(Engine engine);
    }

    public static final long QUICK_MS = 30000;
    public static final long INSTALL_MS = 5 * 60000;
    /** Downloads at once: enough to fill the phone's connection, few enough for its memory. */
    static final int PARALLEL = 3;
    /**
     * Free space a round of several downloads needs, times their size: the
     * files themselves, and what installing them writes (Android's copy and
     * its compiled code, or an unpacked module) while the rest still wait.
     */
    static final int ROOM = 3;

    private final Shell shell;
    private final Platform platform;
    private final Receipts receipts;
    private final Listener listener;
    private final String source;
    private final String self;
    private final List<Item> items = new ArrayList<>();
    private Apps apps;
    private volatile boolean stop;
    private volatile boolean finished;
    private volatile boolean rebootNeeded;
    private volatile boolean selfUpdating;
    private volatile String watchdogNote;
    /** The first step in the plan whose download failed; nothing after it is worth fetching. Guarded by this. */
    private int failedDownload = Integer.MAX_VALUE;

    /**
     * `source` is recorded in the receipts of packages whose own
     * {@link Plan.Package#source} is null (null when unknown); `self` is
     * Wave's own package name.
     */
    public Engine(Plan plan, Shell shell, Platform platform, Receipts receipts, Listener listener, String source,
            String self) {
        this.shell = shell;
        this.platform = platform;
        this.receipts = receipts;
        this.listener = listener;
        this.source = source;
        this.self = self;
        for (Plan.Step step : plan.steps) items.add(new Item(step));
    }

    /**
     * Installs and removes apps through `apps` instead of root; null (the
     * default) uses root. Set before {@link #run}.
     */
    public Engine apps(Apps apps) {
        this.apps = apps;
        return this;
    }

    public List<Item> items() {
        return Collections.unmodifiableList(items);
    }

    /** Stops the downloads, or after the current script; what isn't installed by then won't be. */
    public void stop() {
        stop = true;
    }

    public boolean finished() {
        return finished;
    }

    /** A module changed: it takes effect at the next boot. */
    public boolean rebootNeeded() {
        return rebootNeeded;
    }

    /** Wave handed itself to a detached shell and is about to be stopped. */
    public boolean selfUpdating() {
        return selfUpdating;
    }

    public boolean succeeded() {
        for (Item i : items) if (i.phase != Phase.DONE) return false;
        return true;
    }

    /** Runs the whole plan; returns when it is done or failed. Call on a worker. */
    public void run() {
        try {
            Item failed = prepareModules();
            if (failed != null) {
                skipRest(because(failed));
            } else {
                int downloaded = 0; // The steps before this one have been through download().
                for (int i = 0; i < items.size(); i++) {
                    if (i == downloaded && !stop) downloaded = download(i);
                    if (stop) {
                        skipRest("Stopped.");
                        break;
                    }
                    Item item = items.get(i);
                    if (item.phase == Phase.FAILED || !step(item)) {
                        skipRest(because(item));
                        break;
                    }
                }
            }
        } finally {
            clean();
            finished = true;
            changed();
        }
    }

    private static String because(Item failed) {
        return "Wave skipped this change because " + failed.step.name + " failed.";
    }

    /**
     * Downloads for the steps from `from`, several at once, and returns the
     * step the next round starts at. Returns only when every download here has
     * ended, so nothing is written while free space is counted or a package
     * installs. The first always goes, with Download's own check, as it would
     * alone; more join it, in order, while there is {@link #ROOM} for all.
     */
    private int download(int from) {
        // A removal first: what it frees may be what the next download needs.
        if (items.get(from).step.op == Plan.Op.REMOVE) return from + 1;
        long free = platform.downloads().getUsableSpace();
        long total = 0;
        List<Integer> round = new ArrayList<>();
        int to = from;
        for (; to < items.size(); to++) {
            Plan.Step s = items.get(to).step;
            if (s.op == Plan.Op.REMOVE) continue;
            // An absurd size is Download's to refuse; bounded here so the sum can't overflow.
            total += Math.max(0, Math.min(s.pkg.size, Download.MAX));
            if (!round.isEmpty() && total * ROOM + Download.SPARE > free) break;
            round.add(to);
        }
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(PARALLEL, round.size()),
            task -> new Thread(task, "wave-download"));
        for (int index : round) pool.execute(() -> download(items.get(index), index));
        pool.shutdown();
        boolean interrupted = false;
        for (boolean ended = false; !ended; ) {
            try {
                ended = pool.awaitTermination(1, TimeUnit.HOURS);
            } catch (InterruptedException e) {
                interrupted = true;
                stop = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        return to;
    }

    /** One download, on its own thread; however it ends, the item says so. */
    private void download(Item item, int index) {
        String problem = null;
        try {
            if (!unwanted(index)) fetch(item, () -> unwanted(index));
        } catch (IOException e) {
            problem = message(e);
        } catch (RuntimeException e) {
            problem = "An unknown error occurred.";
        }
        synchronized (this) {
            item.percent = -1;
            if (unwanted(index)) {
                // Cancelled, whatever it had come to; only a real failure is shown as one.
                item.message = stop ? "Stopped." : because(items.get(failedDownload));
                item.phase = Phase.SKIPPED;
            } else if (problem != null) {
                failDownload(item, index, problem);
                return;
            } else {
                item.message = "Downloaded";
                item.phase = Phase.WAITING;
            }
            changed();
        }
    }

    private synchronized boolean unwanted(int index) {
        return stop || failedDownload < index;
    }

    /** Fails the step and skips the ones after it now, so the screen doesn't show them waiting. Holds the lock. */
    private void failDownload(Item item, int index, String why) {
        failedDownload = index; // Below any earlier one, or this would have been unwanted.
        for (Item later : items.subList(index + 1, items.size())) {
            if (later.phase == Phase.WAITING) {
                later.message = because(item);
                later.phase = Phase.SKIPPED;
            }
        }
        fail(item, why);
    }

    private void fetch(Item item, Download.Cancel cancel) throws IOException {
        Plan.Package p = item.step.pkg;
        item.percent = 0;
        item.phase = Phase.DOWNLOADING;
        changed();
        Download.fetch(p.url, p.size, p.sha256, file(item.step), (done, total) -> {
            int percent = total > 0 ? (int) (done * 100 / total) : -1;
            if (percent != item.percent) {
                item.percent = percent;
                changed();
            }
        }, cancel, p.credential);
    }

    /** Where a step's download goes. The @ is in no id or version, so no two steps share a file. */
    private File file(Plan.Step s) {
        return new File(platform.downloads(), safe(s.id) + "@" + safe(s.pkg.version)
            + (s.kind == Plan.Kind.APK ? ".apk" : ".zip"));
    }

    /**
     * Before any module: Magisk must be there, and the boot watchdog in place
     * (installed or brought up to this app's version). Without the watchdog
     * no module is installed.
     */
    private Item prepareModules() {
        boolean modules = false;
        for (Item i : items) {
            if (i.step.kind == Plan.Kind.MODULE && i.step.op != Plan.Op.REMOVE) modules = true;
        }
        if (!modules) return null;
        Item first = null;
        for (Item i : items) {
            if (i.step.kind == Plan.Kind.MODULE) {
                first = i;
                break;
            }
        }
        first.phase = Phase.PREPARING;
        changed();
        try {
            Facts facts = Facts.parse(shell.run(Scripts.facts(), QUICK_MS).output);
            if (!facts.hasMagisk()) {
                fail(first, "Magisk isn't installed. Modules need Magisk.");
                return first;
            }
            if (Watchdog.needsInstall(facts)) {
                Shell.Result r = shell.run(Watchdog.install(), QUICK_MS);
                if (!r.ok()) {
                    fail(first, "Wave couldn't install the boot watchdog.");
                    return first;
                }
                watchdogNote = "Boot watchdog " + Watchdog.version() + " installed.";
            }
            first.phase = Phase.WAITING;
            return null;
        } catch (IOException e) {
            fail(first, message(e));
            return first;
        }
    }

    private boolean fail(Item item, String why) {
        item.message = why;
        item.percent = -1;
        item.phase = Phase.FAILED;
        changed();
        return false;
    }

    private void skipRest(String why) {
        for (Item i : items) {
            if (i.phase == Phase.WAITING || i.phase == Phase.PREPARING) {
                i.phase = Phase.SKIPPED;
                i.message = why;
            }
        }
        changed();
    }

    private boolean step(Item item) {
        Plan.Step s = item.step;
        try {
            if (s.op == Plan.Op.REMOVE) return remove(item);
            return install(item);
        } catch (Download.Stopped e) {
            // Cancelled, not failed: the run's own check skips the rest the same way.
            stop = true;
            item.message = "Stopped.";
            item.percent = -1;
            item.phase = Phase.SKIPPED;
            changed();
            return true;
        } catch (IOException e) {
            return fail(item, message(e));
        } catch (IllegalArgumentException e) {
            // An id or version the scripts won't put in a shell (see Scripts): the step fails, the app doesn't.
            return fail(item, "Wave won't run " + item.step.name + ". Wave can't use its name or version safely.");
        }
    }

    private boolean remove(Item item) throws IOException {
        Plan.Step s = item.step;
        item.phase = Phase.REMOVING;
        changed();
        if (s.kind == Plan.Kind.APK) {
            PmResult pm;
            if (apps != null) {
                pm = apps.uninstall(s.id);
            } else {
                Shell.Result r = shell.run(Scripts.uninstallApk(s.id), INSTALL_MS);
                pm = PmResult.parse(r.output, r.exit);
            }
            if (!pm.ok) return fail(item, pm.message);
        } else {
            Shell.Result r = shell.run(Scripts.removeModule(s.id), QUICK_MS);
            if (!r.ok()) return fail(item, "Wave couldn't mark the mod for removal.");
            rebootNeeded = true;
            item.message = "Removed upon restart";
        }
        try {
            receipts.forget(s.id);
        } catch (IOException e) {
            item.message = "Wave removed it, but couldn't update its records: " + message(e);
        }
        item.phase = Phase.DONE;
        changed();
        return true;
    }

    private boolean install(final Item item) throws IOException {
        Plan.Step s = item.step;
        Plan.Package p = s.pkg;
        File file = file(s);
        try {
            // Android may empty the cache while a download waits its turn: then it is fetched again.
            if (file.length() != p.size) fetch(item, () -> stop);
            item.message = null;
            item.phase = Phase.CHECKING;
            item.percent = -1;
            changed();
            String problem;
            if (s.kind == Plan.Kind.APK) {
                Apk apk = platform.read(file, s.id);
                problem = Verify.apk(s.id, p.version, apk.packageName, apk.versionName, apk.versionCode,
                    apk.phoneCode, apk.phoneVersion, apk.sameKey);
            } else {
                problem = Verify.module(file, s.id, p.version);
            }
            if (problem != null) return fail(item, problem);
            if (stop) throw new Download.Stopped();

            item.phase = Phase.INSTALLING;
            changed();
            Receipts.Receipt receipt = new Receipts.Receipt(s.id, s.kind, p.version,
                p.source != null ? p.source : source, p.sha256, System.currentTimeMillis());
            if (s.kind == Plan.Kind.APK && s.id.equals(self)) {
                // Android stops Wave part way through, before it could note
                // the update afterwards; so it is noted first, and put back
                // if the update can't even start.
                Receipts.Receipt before = receipts.get(s.id);
                note(item, receipt);
                selfUpdating = true;
                changed();
                String failed;
                if (apps != null) {
                    PmResult pm = apps.install(file, s.id, true);
                    failed = pm.ok ? null : pm.message;
                } else {
                    Shell.Result r = shell.run(Scripts.selfUpdate(file.getAbsolutePath(), file.length(), self,
                        platform.selfActivity()), QUICK_MS);
                    failed = r.ok() ? null : "Wave couldn't start its update.";
                }
                if (failed != null) {
                    selfUpdating = false;
                    unnote(s.id, before);
                    return fail(item, failed);
                }
            } else if (s.kind == Plan.Kind.APK) {
                PmResult pm;
                if (apps != null) {
                    pm = apps.install(file, s.id, false);
                } else {
                    Shell.Result r = shell.run(Scripts.installApk(file.getAbsolutePath(), file.length()), INSTALL_MS);
                    pm = PmResult.parse(r.output, r.exit);
                }
                if (!pm.ok) return fail(item, pm.message);
                // Noted before compiling, which can take minutes: a run cut
                // off then still knows where the app came from.
                note(item, receipt);
                if (apps == null) {
                    // Ahead-of-time compiling only makes it start faster; a failure is not the install's.
                    try {
                        shell.run(Scripts.compile(s.id), INSTALL_MS);
                    } catch (IOException ignored) {
                        // Left to Android's own background compile.
                    }
                }
            } else {
                Shell.Result r = shell.run(Scripts.installModule(file.getAbsolutePath(), s.id), INSTALL_MS);
                if (!r.ok()) return fail(item, moduleFailure(r.output));
                rebootNeeded = true;
                item.message = "Effective upon restart";
                note(item, receipt);
            }
            item.phase = Phase.DONE;
            changed();
            return true;
        } finally {
            // Wave's own update copied it for the detached shell already.
            file.delete();
        }
    }

    /**
     * Records what was installed. The install itself has happened by now, so
     * a full disk here doesn't fail the step; it says so instead.
     */
    private void note(Item item, Receipts.Receipt receipt) {
        try {
            receipts.record(receipt);
        } catch (IOException e) {
            item.message = "Wave installed it, but couldn't record the install: " + message(e);
        }
    }

    private void unnote(String id, Receipts.Receipt before) {
        try {
            if (before != null) receipts.record(before);
            else receipts.forget(id);
        } catch (IOException ignored) {
            // The list is only wrong about where Wave came from.
        }
    }

    /** Magisk's installer prints its errors as lines starting with "! ". */
    static String moduleFailure(String output) {
        String found = null;
        for (String line : output.split("\n")) {
            if (line.startsWith("! ")) {
                found = line.substring(2).trim();
                break;
            }
        }
        // Anything else it printed is for a shell, not a person.
        return found == null || found.isEmpty() ? "Magisk couldn't install the mod." : "Magisk couldn't install the mod: " + found;
    }

    /** Leaves no download behind (Wave's own update has its own copy by now). */
    private void clean() {
        File[] files = platform.downloads().listFiles();
        if (files == null) return;
        for (File f : files) f.delete();
    }

    public String watchdogNote() {
        return watchdogNote;
    }

    private synchronized void changed() {
        if (listener != null) listener.changed(this);
    }

    private static String safe(String text) {
        return text.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String message(IOException e) {
        return e.getMessage() != null && !e.getMessage().trim().isEmpty() ? e.getMessage() : "An unknown error occurred.";
    }
}
