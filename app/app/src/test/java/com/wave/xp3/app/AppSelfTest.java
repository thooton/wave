package com.wave.xp3.app;

import com.wave.xp3.data.WaveData;
import com.wave.xp3.data.WaveData.Change;
import com.wave.xp3.data.WaveData.Detail;
import com.wave.xp3.data.WaveData.PlanItem;
import com.wave.xp3.data.WaveData.PlanView;
import com.wave.xp3.data.WaveData.Pkg;
import com.wave.xp3.data.WaveData.QueueItem;
import com.wave.xp3.data.WaveData.QueueView;
import com.wave.xp3.data.WaveData.Snapshot;
import com.wave.xp3.data.WaveData.Src;
import com.wave.xp3.data.WaveData.State;
import com.xp3.common.Check;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

/**
 * Everything in :app:app that decides something without needing a View, on a
 * desktop JVM: what the rows and pages say (Pages, Format), what a package
 * offers and what pressing it does (Actions), how the phone and the sources
 * become rows (CatalogModel) and the snapshot's lookups (WaveData). Run with
 * {@code ./gradlew :app:app:selfTest}.
 */
public final class AppSelfTest {
    public static void main(String[] args) throws Exception {
        Check check = new Check();
        check.run("Sizes, dates and addresses", () -> formats(check));
        check.run("Capsule words and presses", () -> capsules(check));
        check.run("A package's menu", () -> menus(check));
        check.run("Installed rows and empty states", () -> installed(check));
        check.run("Sources and Wave tab text", () -> sourcesAndHome(check));
        check.run("Details page notes, byline and facts", () -> details(check));
        check.run("Confirm and queue text", () -> planAndQueue(check));
        check.run("Search states", () -> search(check));
        check.run("Snapshot lookups", () -> snapshots(check));
        check.run("Add to Queue", () -> queuing(check));
        check.run("Version history", () -> history(check));
        com.wave.xp3.data.DataTests.run(check);
        if (!check.report()) System.exit(1);
    }

    // ---------------------------------------------------------------- builders

    static final Predicate<Pkg> OPENABLE = p -> true, NOT_OPENABLE = p -> false;

    static Pkg pkg(String id, State state) {
        return new Pkg(id, "Name " + id, "Summary of " + id, null, "2.0", state == State.NONE ? null : "1.0", state,
            null, false, false, null, "src", "Source", "Section");
    }

    /** `p` with some fields replaced; the rest is kept. */
    static class Edit {
        String id, name, summary, version, installed, unfit, source, sourceName, section;
        State state;
        boolean newer, module;
        Change change;

        Edit(Pkg p) {
            id = p.id; name = p.name; summary = p.summary; version = p.version; installed = p.installedVersion; unfit = p.unfitReason;
            source = p.sourceId; sourceName = p.sourceName; section = p.sectionName; state = p.state; newer = p.needsNewerWave;
            module = p.isModule; change = p.newestChange;
        }

        Pkg build() {
            return new Pkg(id, name, summary, null, version, installed, state, unfit, newer, module, change, source, sourceName, section);
        }
    }

    static Pkg unfit(Pkg p) {
        Edit e = new Edit(p);
        e.unfit = "Not compatible with this model";
        return e.build();
    }

    static Pkg needsNewerWave(Pkg p) {
        Edit e = new Edit(p);
        e.unfit = "Needs a newer Wave";
        e.newer = true;
        return e.build();
    }

    static Pkg module(Pkg p) {
        Edit e = new Edit(p);
        e.module = true;
        return e.build();
    }

    static Pkg kept(Pkg p) {
        Edit e = new Edit(p);
        e.source = null; e.sourceName = ""; e.section = ""; e.summary = "";
        return e.build();
    }

    static Detail detail(Pkg p) {
        return new Detail(p, "Describes " + p.id, "An Author", 48_213, Collections.emptyList(), Collections.emptyList(),
            Collections.emptyList(), Collections.emptyList(), false);
    }

    static Detail detail(Pkg p, String description, String author, long size, List<String> depends, List<String> conflicts,
                         List<String> replaces, boolean firmware) {
        return new Detail(p, description, author, size, Collections.emptyList(), depends, conflicts, replaces, firmware);
    }

    static Src src(String id, boolean refreshing, String error, boolean newer, long refreshedAt, int count) {
        return new Src(id, "Source " + id, "https://example.org/" + id + ".git", null, false, "Maker", refreshedAt, count,
            refreshing, error, newer);
    }

    static Snapshot snapshot(String firstLoadError, List<Src> sources, List<Pkg> updates, List<Pkg> upToDate) {
        return new Snapshot(WaveData.Root.OK, firstLoadError, null, sources, WaveData.Shelf.empty(), Collections.emptyMap(),
            updates, upToDate, Collections.emptyList(), Collections.emptyList(), null, null);
    }

    static Snapshot snapshot(WaveData.Root root, WaveData.Facts facts) {
        return new Snapshot(root, null, null, Collections.emptyList(), WaveData.Shelf.empty(), Collections.emptyMap(),
            Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), facts, null);
    }

    // ---------------------------------------------------------------- Format

    private static void formats(Check check) {
        check.same("no size", null, Format.size(0));
        check.same("negative size", null, Format.size(-5));
        check.same("under a kilobyte rounds up to 1", "1 KB", Format.size(1));
        check.same("kilobytes", "48 KB", Format.size(48_213));
        check.same("just under a megabyte", "1000 KB", Format.size(999_999));
        check.same("a megabyte", "1.0 MB", Format.size(1_000_000));
        check.same("megabytes", "4.1 MB", Format.size(4_107_233));
        check.same("progress megabytes", "0.5", Format.megabytes(500_000));

        Calendar now = Calendar.getInstance();
        now.clear();
        now.set(2026, Calendar.NOVEMBER, 19, 15, 30);
        check.same("today", "Today", Format.date("2026-11-19", now));
        check.same("a time of day on the same date is still today", "Today", Format.date("2026-11-19T01:00:00", now));
        check.same("yesterday", "Yesterday", Format.date("2026-11-18", now));
        check.same("older", "Nov 12, 2026", Format.date("2026-11-12", now));
        check.same("last year", "Dec 31, 2025", Format.date("2025-12-31", now));
        check.same("tomorrow is a date, not 'today'", "Nov 20, 2026", Format.date("2026-11-20", now));
        check.same("not a date: as it is", "soon", Format.date("soon", now));
        check.same("an impossible day: as it is", "2026-02-30", Format.date("2026-02-30", now));
        check.same("no date", null, Format.date(null, now));
        Calendar newYear = Calendar.getInstance();
        newYear.clear();
        newYear.set(2026, Calendar.JANUARY, 1, 9, 0);
        check.same("yesterday across a year", "Yesterday", Format.date("2025-12-31", newYear));

        check.same("never refreshed", null, Format.refreshed(0, now));
        long at = now.getTimeInMillis(), minute = 60000L, hour = 60 * minute, day = 24 * hour;
        check.same("refreshed this second", "0 seconds ago", Format.refreshed(at - 400L, now));
        check.same("refreshed a second ago", "1 second ago", Format.refreshed(at - 1000L, now));
        check.same("refreshed seconds ago", "59 seconds ago", Format.refreshed(at - 59000L, now));
        check.same("refreshed a minute ago", "1 minute ago", Format.refreshed(at - minute, now));
        check.same("refreshed minutes ago", "15 minutes ago", Format.refreshed(at - 15 * minute - 30000L, now));
        check.same("refreshed an hour ago", "1 hour ago", Format.refreshed(at - 61 * minute, now));
        check.same("refreshed hours ago", "2 hours ago", Format.refreshed(at - 2 * hour, now));
        check.same("refreshed a day ago", "1 day ago", Format.refreshed(at - 25 * hour, now));
        check.same("refreshed a month ago", "1 month ago", Format.refreshed(at - 31 * day, now));
        check.same("refreshed years ago", "2 years ago", Format.refreshed(at - 800 * day, now));
        check.same("a clock behind the source", "0 seconds ago", Format.refreshed(at + hour, now));

        check.same("scheme and .git dropped", "github.com/thooton/wave_repository", Format.shortUrl("https://github.com/thooton/wave_repository.git"));
        check.same("trailing slash", "example.org/src", Format.shortUrl("https://example.org/src/"));
        check.same("a source is kept apart from its .git twin only by the name", "example.org/src", Format.shortUrl("https://example.org/src.git"));
        check.same("no address", "", Format.shortUrl(null));
        check.same("not a URL", "plain", Format.shortUrl("plain"));
    }

    private static long millis(int year, int month, int day, int hour) {
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(year, month, day, hour, 0);
        return c.getTimeInMillis();
    }

    // ---------------------------------------------------------------- capsules and presses

    private static void capsules(Check check) {
        Pkg none = pkg("a", State.NONE), update = pkg("a", State.UPDATE), installed = pkg("a", State.INSTALLED);
        check.same("get", "GET", Actions.capsule(none, NOT_OPENABLE));
        check.same("update", "UPDATE", Actions.capsule(update, OPENABLE));
        check.same("installed and launchable", "OPEN", Actions.capsule(installed, OPENABLE));
        check.same("installed with no launcher (a mod, Wave)", null, Actions.capsule(installed, NOT_OPENABLE));
        check.same("newer than the source offers: open", "OPEN", Actions.capsule(pkg("a", State.NEWER), OPENABLE));
        for (State s : new State[]{State.OFF, State.PENDING_INSTALL, State.PENDING_REMOVAL}) {
            check.same(s + " has no capsule", null, Actions.capsule(pkg("a", s), OPENABLE));
        }
        check.same("not installed and unfit: no capsule", null, Actions.capsule(unfit(none), OPENABLE));
        check.same("not installed and needs a newer Wave: no capsule", null, Actions.capsule(needsNewerWave(none), OPENABLE));
        check.same("an update this phone can't take opens the app", "OPEN", Actions.capsule(unfit(update), OPENABLE));
        check.same("an update this phone can't take and can't open", null, Actions.capsule(unfit(update), NOT_OPENABLE));
        check.same("an update that needs a newer Wave is no update", "OPEN", Actions.capsule(needsNewerWave(update), OPENABLE));

        int[] asked = {0};
        Predicate<Pkg> counting = p -> { asked[0]++; return true; };
        Actions.capsule(none, counting);
        Actions.capsule(update, counting);
        check.same("the phone is not asked for packages it isn't needed for", 0, asked[0]);

        check.same("badge: update", 2, Actions.badge(update));
        check.same("badge: installed", 1, Actions.badge(installed));
        check.same("badge: newer", 1, Actions.badge(pkg("a", State.NEWER)));
        check.same("badge: off", 1, Actions.badge(pkg("a", State.OFF)));
        check.same("badge: waiting to install", 1, Actions.badge(pkg("a", State.PENDING_INSTALL)));
        check.same("badge: waiting to remove", 0, Actions.badge(pkg("a", State.PENDING_REMOVAL)));
        check.same("badge: none", 0, Actions.badge(none));

        check.same("press get", Actions.Press.GET, Actions.press(none, OPENABLE));
        check.same("press update", Actions.Press.UPDATE, Actions.press(update, OPENABLE));
        check.same("press an update that doesn't fit: open", Actions.Press.OPEN, Actions.press(unfit(update), OPENABLE));
        check.same("press an update that doesn't fit, no launcher: details", Actions.Press.DETAILS, Actions.press(unfit(update), NOT_OPENABLE));
        check.same("press installed", Actions.Press.OPEN, Actions.press(installed, OPENABLE));
        check.same("press installed mod: details", Actions.Press.DETAILS, Actions.press(module(installed), NOT_OPENABLE));
        check.same("press a get that doesn't fit: nothing", Actions.Press.NOTHING, Actions.press(unfit(none), OPENABLE));
        check.same("press off: details", Actions.Press.DETAILS, Actions.press(pkg("a", State.OFF), OPENABLE));
        check.same("press waiting: details", Actions.Press.DETAILS, Actions.press(pkg("a", State.PENDING_INSTALL), OPENABLE));

        check.same("installed row, update: press", Actions.Press.UPDATE, Actions.pressInstalledRow(update, OPENABLE));
        check.same("installed row, openable", Actions.Press.OPEN, Actions.pressInstalledRow(installed, OPENABLE));
        check.same("installed row, a mod: its details", Actions.Press.DETAILS, Actions.pressInstalledRow(installed, NOT_OPENABLE));
        check.same("installed row, turned off: its details", Actions.Press.DETAILS, Actions.pressInstalledRow(pkg("a", State.OFF), OPENABLE));

        check.same("details capsule: get even if it doesn't fit (it is greyed)", "GET", Actions.detailsCapsule(unfit(none), OPENABLE));
        check.same("details capsule: update", "UPDATE", Actions.detailsCapsule(update, OPENABLE));
        check.same("details capsule: open", "OPEN", Actions.detailsCapsule(installed, OPENABLE));
        check.same("details capsule: a mod has none", null, Actions.detailsCapsule(module(installed), NOT_OPENABLE));
        check.same("details capsule: off has none", null, Actions.detailsCapsule(pkg("a", State.OFF), OPENABLE));
        check.ok("greyed: get that doesn't fit", Actions.greyed(unfit(none)));
        check.ok("greyed: update that needs a newer Wave", Actions.greyed(needsNewerWave(update)));
        check.ok("not greyed: installed that doesn't fit", !Actions.greyed(unfit(installed)));
        check.ok("not greyed: a get that fits", !Actions.greyed(none));
        check.same("OK on a greyed page does nothing", Actions.Ok.NOTHING, Actions.detailsOk(unfit(none), OPENABLE));
        check.same("OK opens", Actions.Ok.OPEN, Actions.detailsOk(installed, OPENABLE));
        check.same("OK presses get", Actions.Ok.PRESS, Actions.detailsOk(none, OPENABLE));
        check.same("OK on an installed mod opens the menu", Actions.Ok.MENU, Actions.detailsOk(module(installed), NOT_OPENABLE));
        check.same("OK on a turned off mod opens the menu", Actions.Ok.MENU, Actions.detailsOk(pkg("a", State.OFF), OPENABLE));
    }

    // ---------------------------------------------------------------- Add to Queue

    private static WaveData.Request ask(String id, WaveData.Action action) {
        return new WaveData.Request(id, action);
    }

    private static void queuing(Check check) {
        Queued q = new Queued();
        check.ok("starts empty", q.isEmpty());
        check.same("nothing queued: the plan is what was asked", Collections.singletonList(ask("a", WaveData.Action.GET)),
            q.with(Collections.singletonList(ask("a", WaveData.Action.GET))));
        check.ok("asking doesn't queue", q.isEmpty());
        q.set(Arrays.asList(ask("a", WaveData.Action.GET), ask("b", WaveData.Action.UPDATE)));
        check.same("the next plan takes the queue along, oldest first",
            Arrays.asList(ask("a", WaveData.Action.GET), ask("b", WaveData.Action.UPDATE), ask("c", WaveData.Action.REMOVE)),
            q.with(Collections.singletonList(ask("c", WaveData.Action.REMOVE))));
        check.same("asking again for a queued package replaces its action in place",
            Arrays.asList(ask("a", WaveData.Action.REMOVE), ask("b", WaveData.Action.UPDATE)),
            q.with(Collections.singletonList(ask("a", WaveData.Action.REMOVE))));
        check.same("Confirm Queue asks for nothing more", q.requests(), q.with(Collections.emptyList()));
        check.same("kept while Wave is closed", q.requests(), Queued.load(q.save()).requests());
        check.same("an unreadable entry is left out", Collections.singletonList(ask("x", WaveData.Action.GET)),
            Queued.load("x:GET,y:FLY,:GET,junk").requests());
        check.ok("nothing saved, nothing queued", Queued.load(null).isEmpty() && Queued.load("").isEmpty());
        q.clear();
        check.ok("Clear Queue empties it", q.isEmpty() && q.size() == 0);

        // What Add to Queue keeps from a sheet: what was asked, not what it pulled in.
        Pkg a = pkg("a", State.NONE), dep = pkg("dep", State.NONE), old = pkg("old", State.INSTALLED);
        PlanView plan = new PlanView(Arrays.asList(new PlanItem(dep, "Needed by Name a", WaveData.Action.GET),
            new PlanItem(a, null, WaveData.Action.GET), new PlanItem(old, "Replaced by Name a", WaveData.Action.REMOVE)), 0, false, null);
        check.same("the sheet queues what was asked", Collections.singletonList(ask("a", WaveData.Action.GET)), Pages.askedRequests(plan));
        check.same("queued line", "1 change", Pages.queuedLine(1));
        check.same("queued line, several", "3 changes", Pages.queuedLine(3));
        check.same("toast", "Queued 2 changes", Pages.queuedToast(2));
        check.same("menu", "Confirm Queue (2)", Pages.confirmQueue(2));
        check.same("Installed's badge says Q'd while something is queued, as Cydia's", "Q'd", TabBar.badgeText(3, true));
        check.same("Q'd even with no updates", "Q'd", TabBar.badgeText(0, true));
        check.same("else the updates", "4", TabBar.badgeText(4, false));
        check.same("no badge for nothing", null, TabBar.badgeText(0, false));
        check.same("a long count", "99+", TabBar.badgeText(120, false));
    }

    // ---------------------------------------------------------------- version history

    private static void history(Check check) {
        Pkg installed = pkg("a", State.UPDATE); // 1.0 on the phone, 2.0 offered
        List<Change> changes = new ArrayList<>();
        for (int i = 9; i >= 1; i--) changes.add(new Change(i + ".0", "2026-0" + i + "-01", "Changes in " + i));
        changes.add(new Change(null, null, null));
        Detail d = new Detail(installed, "", "", 0, changes, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), false);
        List<Pages.Version> versions = Pages.history(installed, d);
        check.same("every version the source lists, not What's New's few", changes.size(), versions.size());
        check.ok("more than What's New shows", versions.size() > Pages.MAX_CHANGES);
        check.same("newest first", "Version 9.0", versions.get(0).title);
        check.same("with its text", "Changes in 9", versions.get(0).text);
        check.ok("with its date", versions.get(0).date != null);
        int marked = 0;
        for (Pages.Version v : versions) if (v.installed) marked++;
        check.same("one version marked installed", 1, marked);
        check.ok("the one on the phone", versions.get(8).installed && "Version 1.0".equals(versions.get(8).title));
        Pages.Version bare = versions.get(versions.size() - 1);
        check.ok("a version without number, date or text", "Earlier Version".equals(bare.title) && bare.date == null && bare.text == null);
        for (Pages.Version v : Pages.history(pkg("a", State.NONE), d)) check.ok("nothing installed, nothing marked", !v.installed);
        check.same("count", "1 version", Pages.historyCount(1));
        check.same("count, several", "10 versions", Pages.historyCount(10));

        Pkg none = pkg("a", State.NONE), have = pkg("a", State.INSTALLED);
        check.same("See Version History after Details", Arrays.asList("Get", "Details", "See Version History"),
            menu(none, true, true));
        check.same("on the details page, after the action", Arrays.asList("Open", "See Version History", "Reinstall", "!Remove"),
            menu(have, false, true));
        check.same("not without versions listed", Arrays.asList("Get", "Details"), menu(none, true, false));
        check.same("What's New still goes right after Details", 2,
            Actions.whatsNewAt(Arrays.asList("Update", "Details", "See Version History", "!Remove")));
    }

    private static List<String> menu(Pkg p, boolean details, boolean history) {
        List<String> titles = new ArrayList<>();
        for (Actions.Item item : Actions.menu(p, details, OPENABLE, false, false, history)) titles.add(item.title);
        return titles;
    }

    // ---------------------------------------------------------------- menus

    private static List<String> titles(Pkg p, boolean details, Predicate<Pkg> open, boolean self, boolean waveUpdate) {
        List<String> titles = new ArrayList<>();
        for (Actions.Item item : Actions.menu(p, details, open, self, waveUpdate)) titles.add(item.title);
        return titles;
    }

    private static void menus(Check check) {
        Pkg none = pkg("a", State.NONE), update = pkg("a", State.UPDATE), installed = pkg("a", State.INSTALLED);
        check.same("not installed", Arrays.asList("Get", "Details"), titles(none, true, OPENABLE, false, false));
        check.same("not installed, details left to the page", Collections.singletonList("Get"), titles(none, false, OPENABLE, false, false));
        check.same("update", Arrays.asList("Update", "Details", "!Remove"), titles(update, true, OPENABLE, false, false));
        check.same("installed", Arrays.asList("Open", "Details", "Reinstall", "!Remove"), titles(installed, true, OPENABLE, false, false));
        check.same("installed with no launcher", Arrays.asList("Details", "Reinstall", "!Remove"), titles(module(installed), true, NOT_OPENABLE, false, false));
        check.same("Wave itself is never removed here", Arrays.asList("Open", "Details", "Reinstall"), titles(installed, true, OPENABLE, true, false));
        check.same("newer than the source offers",
            Arrays.asList("Open", "Details", "Reinstall", "!Remove"), titles(pkg("a", State.NEWER), true, OPENABLE, false, false));
        check.same("turned off", Arrays.asList("Details", "Enable", "Reinstall", "!Remove"), titles(module(pkg("a", State.OFF)), true, NOT_OPENABLE, false, false));
        check.same("waiting to install: remove only", Arrays.asList("Details", "!Remove"), titles(module(pkg("a", State.PENDING_INSTALL)), true, NOT_OPENABLE, false, false));
        check.same("waiting to be removed: nothing but details", Collections.singletonList("Details"), titles(module(pkg("a", State.PENDING_REMOVAL)), true, NOT_OPENABLE, false, false));

        // What a package kept by its receipt (its source was removed) can't do.
        Pkg kept = kept(installed);
        check.same("kept: no reinstall, no source to download from", Arrays.asList("Open", "Details", "!Remove"), titles(kept, true, OPENABLE, false, false));
        check.same("kept and off", Arrays.asList("Details", "Enable", "!Remove"), titles(kept(module(pkg("a", State.OFF))), true, NOT_OPENABLE, false, false));

        // A package this phone can't take.
        check.same("doesn't fit, not installed: only details", Collections.singletonList("Details"), titles(unfit(none), true, OPENABLE, false, false));
        check.same("doesn't fit, installed: no reinstall", Arrays.asList("Open", "Details", "!Remove"), titles(unfit(installed), true, OPENABLE, false, false));
        check.same("update that doesn't fit: open it, no update, no reinstall", Arrays.asList("Open", "Details", "!Remove"),
            titles(unfit(update), true, OPENABLE, false, false));
        check.same("update that doesn't fit, no launcher", Arrays.asList("Details", "!Remove"), titles(unfit(update), true, NOT_OPENABLE, false, false));

        // "Needs a newer Wave" and Wave's own update.
        Pkg newerNone = needsNewerWave(none);
        check.same("needs a newer Wave, none offered", Collections.singletonList("Details"), titles(newerNone, true, OPENABLE, false, false));
        check.same("needs a newer Wave, Wave's update offered", Arrays.asList("Update Wave", "Details"), titles(newerNone, true, OPENABLE, false, true));
        check.same("Wave's update is only offered to what needs it", Arrays.asList("Get", "Details"), titles(none, true, OPENABLE, false, true));
        check.same("a package that doesn't fit for another reason doesn't offer it", Collections.singletonList("Details"),
            titles(unfit(none), true, OPENABLE, false, true));
        check.same("installed and needs a newer Wave, offered", Arrays.asList("Open", "Update Wave", "Details", "!Remove"),
            titles(needsNewerWave(installed), true, OPENABLE, false, true));

        check.same("updatable skips what doesn't fit", Arrays.asList("b", "d"), Actions.updatable(Arrays.asList(
            pkg("b", State.UPDATE), unfit(pkg("c", State.UPDATE)), pkg("d", State.UPDATE), needsNewerWave(pkg("e", State.UPDATE)))));
        check.same("updatable of nothing", Collections.emptyList(), Actions.updatable(Collections.emptyList()));
        Snapshot offered = snapshot(null, Collections.singletonList(src("s", false, null, false, 9, 1)),
            Arrays.asList(pkg("a", State.UPDATE), pkg("com.wave.xp3", State.UPDATE)), Collections.emptyList());
        check.same("Wave's update is the update with Wave's id", "com.wave.xp3", Actions.waveUpdate(offered, "com.wave.xp3").id);
        check.same("none when no source offers one", null, Actions.waveUpdate(snapshot(null, Collections.emptyList(), Collections.singletonList(pkg("a", State.UPDATE)),
            Collections.emptyList()), "com.wave.xp3"));
        check.same("none before the first snapshot", null, Actions.waveUpdate(null, "com.wave.xp3"));
        // An update this phone can't take is never among the updates, so it is never offered either (see CatalogModel).
        check.ok("an app with a launcher can be opened", Actions.openable(installed, "com.wave.xp3", () -> true));
        check.ok("an app without one can't", !Actions.openable(installed, "com.wave.xp3", () -> false));
        check.ok("a mod can't, whatever the phone says", !Actions.openable(module(installed), "com.wave.xp3", () -> { throw new AssertionError("asked"); }));
        check.ok("nor can Wave itself", !Actions.openable(pkg("com.wave.xp3", State.INSTALLED), "com.wave.xp3", () -> { throw new AssertionError("asked"); }));
        check.same("What's New after Details", 2, Actions.whatsNewAt(Arrays.asList("Open", "Details", "!Remove")));
        check.same("What's New first without Details", 0, Actions.whatsNewAt(Arrays.asList("Get")));
    }

    // ---------------------------------------------------------------- Installed

    private static void installed(Check check) {
        Pkg app = pkg("a", State.INSTALLED);
        check.same("an app's version", "MUTED:Version 1.0", Pages.installedLine(app, false).toString());
        check.same("a mod's version", "MUTED:System mod, 1.0", Pages.installedLine(module(app), false).toString());
        check.same("the offered version when the phone's is unknown", "MUTED:Version 2.0",
            Pages.installedLine(new Edit(app) {{ installed = null; }}.build(), false).toString());
        check.same("off, by the user or safe mode", "RED:Disabled", Pages.installedLine(pkg("a", State.OFF), false).toString());
        check.same("off by the watchdog", "RED:Disabled: boot failed", Pages.installedLine(pkg("a", State.OFF), true).toString());
        check.same("pending install", "BLUE:Starts after a reboot", Pages.installedLine(pkg("a", State.PENDING_INSTALL), false).toString());
        check.same("pending removal", "BLUE:Removed after a reboot", Pages.installedLine(pkg("a", State.PENDING_REMOVAL), false).toString());
        check.same("a pending package has no capsule", null, Pages.installedCapsule(pkg("a", State.PENDING_INSTALL), OPENABLE));
        check.same("an off package has no capsule", null, Pages.installedCapsule(pkg("a", State.OFF), OPENABLE));
        check.same("an installed one follows the rule", "OPEN", Pages.installedCapsule(app, OPENABLE));
        check.same("update row: date", "Nov 12, 2026", Pages.updateLine(new Edit(pkg("a", State.UPDATE)) {{ change = new Change("2.0", "2026-11-12", "x"); }}.build()));
        check.same("update row: no date, the version", "Version 2.0", Pages.updateLine(new Edit(pkg("a", State.UPDATE)) {{ change = new Change("2.0", null, "x"); }}.build()));
        check.same("update row: no change at all", "Version 2.0", Pages.updateLine(pkg("a", State.UPDATE)));
        check.ok("notes shown", Pages.hasNotes(new Edit(pkg("a", State.UPDATE)) {{ change = new Change("2.0", null, "Fixes."); }}.build()));
        check.ok("empty notes hidden", !Pages.hasNotes(new Edit(pkg("a", State.UPDATE)) {{ change = new Change("2.0", null, ""); }}.build()));
        check.ok("no change, no notes", !Pages.hasNotes(pkg("a", State.UPDATE)));

        // The page with nothing on it: which message, in which precedence.
        Src fetched = src("s", false, null, false, 1700000000000L, 3), never = src("n", false, null, false, 0, 0);
        List<Pkg> none = Collections.emptyList();
        Pages.Message m = Pages.installedEmpty(snapshot(null, Collections.singletonList(never), none, none));
        check.ok("nothing read yet and no error: a spinner", m.spinner && m.title == null);
        check.ok("no sources at all: a spinner", Pages.installedEmpty(snapshot(null, Collections.emptyList(), none, none)).spinner);
        m = Pages.installedEmpty(snapshot("Couldn't reach the source.", Collections.singletonList(never), none, none));
        check.same("nothing read and an error: the error", "Can't Load Sources", m.title);
        check.same("with its text", "Couldn't reach the source.", m.body);
        check.same("and a retry", "Try Again", m.button);
        m = Pages.installedEmpty(snapshot("Couldn't reach the source.", Collections.singletonList(fetched), none, none));
        check.same("something was read, so an error doesn't hide that nothing is installed", "Nothing Installed", m.title);
        m = Pages.installedEmpty(snapshot(null, Collections.singletonList(fetched), none, none));
        check.same("read, nothing installed", "What Wave installs is listed here.", m.body);
        check.ok("no retry on that", m.button == null && !m.spinner);
        check.ok("a source with packages but no refresh time counts as fetched", !Pages.nothingFetched(
            snapshot(null, Collections.singletonList(src("p", false, null, false, 0, 4)), none, none)));
        check.ok("a refresh time without packages counts as fetched", !Pages.nothingFetched(
            snapshot(null, Collections.singletonList(src("p", false, null, false, 5, 0)), none, none)));
    }

    // ---------------------------------------------------------------- Sources and Wave

    private static void sourcesAndHome(Check check) {
        List<Pkg> none = Collections.emptyList();
        Src never = src("n", false, null, false, 0, 0);
        Snapshot loading = snapshot("Couldn't reach the source.", Collections.singletonList(never), none, none);
        check.same("Sources tab: the error replaces the list", "Can't Load Sources", Pages.sourcesEmpty(loading).title);
        check.same("its retry", "Try Again", Pages.sourcesEmpty(loading).button);
        Snapshot refreshing = snapshot("Couldn't reach the source.", Collections.singletonList(src("n", true, null, false, 0, 0)), none, none);
        check.same("not while one is refreshing", null, Pages.sourcesEmpty(refreshing));
        check.same("not without an error", null, Pages.sourcesEmpty(snapshot(null, Collections.singletonList(never), none, none)));
        check.same("not when something was read", null, Pages.sourcesEmpty(
            snapshot("x", Collections.singletonList(src("f", false, null, false, 9, 2)), none, none)));
        check.ok("bar: show the spinner while a source refreshes", Pages.anyRefreshing(refreshing));
        check.ok("bar: no spinner when no source is refreshing", !Pages.anyRefreshing(loading));

        check.same("row: refreshing wins over an error", "MUTED:Refreshing…", Pages.sourceRow(src("a", true, "Bad.", false, 0, 0)).toString());
        check.same("row: an error wins over a newer format", "RED:Bad.", Pages.sourceRow(src("a", false, "Bad.", true, 0, 0)).toString());
        check.same("row: a newer format", "RED:Needs a newer Wave", Pages.sourceRow(src("a", false, null, true, 0, 0)).toString());
        check.same("row: the address", "MUTED:example.org/a", Pages.sourceRow(src("a", false, null, false, 0, 0)).toString());
        check.same("header: refreshing", "MUTED:Refreshing…", Pages.sourceHeader(src("a", true, "Bad.", false, 0, 0)).toString());
        check.same("header: an error says it couldn't refresh", "RED:Couldn't refresh: Bad.", Pages.sourceHeader(src("a", false, "Bad.", false, 5, 1)).toString());
        check.same("header: never refreshed", "MUTED:Maker", Pages.sourceHeader(src("a", false, null, false, 0, 0)).toString());
        check.same("header: maintainer and when", "MUTED:Maker (last refreshed 5 minutes ago)",
            Pages.sourceHeader(src("a", false, null, false, System.currentTimeMillis() - 5 * 60000L, 1)).toString());
        Src nameless = new Src("a", "A", "https://example.org/a.git", null, false, null, 0, 0, false, null, false);
        check.same("header: no maintainer, the address", "MUTED:example.org/a", Pages.sourceHeader(nameless).toString());
        check.same("title: all sources", "All Sources", Pages.sourceTitle(null, null));
        check.same("title: a source", "Source a", Pages.sourceTitle("a", src("a", false, null, false, 0, 0)));
        check.same("title: one that went", "Source", Pages.sourceTitle("a", null));
        check.same("one package left out", "1 package can't be read", Pages.unreadableLabel(1));
        check.same("several", "7 packages can't be read", Pages.unreadableLabel(7));
        check.same("alert text", "a: Over 64 KB\nb: summary is required", Pages.unreadableText(Arrays.asList("a: Over 64 KB", "b: summary is required"), Collections.emptyList()));
        check.same("alert text with icons", "a: x\n\nIcons ignored:\nb: y", Pages.unreadableText(Collections.singletonList("a: x"), Collections.singletonList("b: y")));

        check.same("root status: granted", "GREEN:Root access granted", Pages.rootStatus(WaveData.Root.OK).toString());
        check.same("root status: checking", "MUTED:Checking root access…", Pages.rootStatus(WaveData.Root.CHECKING).toString());
        check.same("root status: not granted", "ORANGE:Root access not granted", Pages.rootStatus(WaveData.Root.NONE).toString());
        check.same("root fact: yes", "Yes", Pages.rootText(WaveData.Root.OK));
        check.same("root fact: no", "No", Pages.rootText(WaveData.Root.NONE));
        List<String[]> facts = Pages.phoneFacts(snapshot(WaveData.Root.NONE, null), "XP3800", "8.1.0", "3A.0");
        check.same("facts without a snapshot's own: the phone's", "XP3800|8.1.0|3A.0|No|", join(facts));
        facts = Pages.phoneFacts(snapshot(WaveData.Root.OK, new WaveData.Facts("Sonim XP3800", "8.1.0", "3A.0", "Magisk 24", "1.2 GB free")), "X", "Y", "Z");
        check.same("facts of the snapshot", "Sonim XP3800|8.1.0|3A.0|Magisk 24|1.2 GB free", join(facts));
        check.same("fact labels", "Model,Android,Build,Root,Storage", labels(facts));
    }

    private static String join(List<String[]> rows) {
        StringBuilder b = new StringBuilder();
        for (String[] row : rows) b.append(b.length() == 0 ? "" : "|").append(row[1]);
        return b.toString();
    }

    private static String labels(List<String[]> rows) {
        StringBuilder b = new StringBuilder();
        for (String[] row : rows) b.append(b.length() == 0 ? "" : ",").append(row[0]);
        return b.toString();
    }

    // ---------------------------------------------------------------- Details

    private static void details(Check check) {
        Pkg none = pkg("a", State.NONE), update = pkg("a", State.UPDATE), installed = pkg("a", State.INSTALLED);
        check.same("a plain package has no notes", "[]", Pages.notes(none, detail(none), false, false).toString());

        // A package that needs a newer Wave says so once, and points at Wave's update when there is one.
        Pkg newer = needsNewerWave(none);
        check.same("needs a newer Wave", "[INFO:Needs a newer Wave]", Pages.notes(newer, detail(newer), false, false).toString());
        check.same("and Wave's update is on offer", "[INFO:Update Wave to install this]", Pages.notes(newer, detail(newer), true, false).toString());
        check.same("the reason isn't repeated as a second warning", 1, Pages.notes(newer, detail(newer), true, false).size());
        Pkg other = unfit(none);
        check.same("another reason is the warning", "[WARN:Not compatible with this model]", Pages.notes(other, detail(other), true, false).toString());
        check.same("the warning is red text with an orange icon", Pages.Tone.RED, Pages.notes(other, detail(other), true, false).get(0).textTone);
        check.same("an update that doesn't fit says which version and why, once", "[WARN:Version 2.0: not compatible with this model]",
            Pages.notes(unfit(update), detail(unfit(update)), false, false).toString());
        check.same("an update that needs a newer Wave, Wave's update on offer", "[INFO:Update Wave to get version 2.0]",
            Pages.notes(needsNewerWave(update), detail(needsNewerWave(update)), true, false).toString());
        check.same("an update that needs a newer Wave, none on offer", "[INFO:Version 2.0: needs a newer Wave]",
            Pages.notes(needsNewerWave(update), detail(needsNewerWave(update)), false, false).toString());
        check.same("a mod needs a reboot", "[REBOOT:Requires a reboot]", Pages.notes(module(none), detail(module(none)), false, false).toString());
        check.same("an installed mod too", "[REBOOT:Requires a reboot]", Pages.notes(module(installed), detail(module(installed)), false, false).toString());
        Pkg off = module(pkg("a", State.OFF));
        check.same("a mod the watchdog turned off: that first", "[WARN:Disabled: boot failed, REBOOT:Requires a reboot]",
            Pages.notes(off, detail(off), false, true).toString());
        check.same("a mod turned off by the user or safe mode isn't said to have failed", "[WARN:Disabled, REBOOT:Requires a reboot]",
            Pages.notes(off, detail(off), false, false).toString());
        check.same("waiting to install", "[REBOOT:Starts after a reboot]", Pages.notes(pkg("a", State.PENDING_INSTALL), detail(pkg("a", State.PENDING_INSTALL)), false, false).toString());
        check.same("waiting to be removed", "[REBOOT:Removed after a reboot]", Pages.notes(pkg("a", State.PENDING_REMOVAL), detail(pkg("a", State.PENDING_REMOVAL)), false, false).toString());
        // The page as reported: a waiting mod says it starts after a reboot, not also that it needs one.
        Pkg waitingMod = module(pkg("a", State.PENDING_INSTALL)), leavingMod = module(pkg("a", State.PENDING_REMOVAL));
        Detail untested = detail(waitingMod, "Long.", "Me", 0, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), true);
        check.same("a waiting mod: the reboot once", "[REBOOT:Starts after a reboot, INFO:Not tested on this firmware]",
            Pages.notes(waitingMod, untested, false, false).toString());
        check.same("a mod waiting to be removed: the reboot once", "[REBOOT:Removed after a reboot]",
            Pages.notes(leavingMod, detail(leavingMod), false, false).toString());
        check.same("a waiting mod has no state word to repeat it", null, Pages.stateWord(waitingMod));
        Detail rich = detail(none, "Long.", "Me", 0, Collections.emptyList(), Collections.emptyList(), Arrays.asList("Old Messages", "Older"), true);
        check.same("replacement metadata is hidden but the firmware note remains", "[INFO:Not tested on this firmware]",
            Pages.notes(none, rich, false, false).toString());

        check.same("byline: the author", "An Author", Pages.byline(none, detail(none)));
        check.same("byline: the source when there is no author", "Source", Pages.byline(none, detail(none, "", "", 0, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), false)));
        Pkg kept = kept(installed);
        check.same("byline: a kept package has none", null, Pages.byline(kept, detail(kept, "", "", 0, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), false)));
        check.same("byline: null author and source", null, Pages.byline(new Edit(none) {{ sourceName = null; }}.build(),
            detail(none, null, null, 0, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), false)));

        check.same("state word", "INSTALLED", Pages.stateWord(installed));
        check.same("state word: newer", "INSTALLED", Pages.stateWord(pkg("a", State.NEWER)));
        check.same("state word: none when off (the note says it)", null, Pages.stateWord(pkg("a", State.OFF)));
        check.same("state word: none when pending", null, Pages.stateWord(pkg("a", State.PENDING_INSTALL)));
        check.same("state word: none when pending removal", null, Pages.stateWord(pkg("a", State.PENDING_REMOVAL)));
        check.same("state word: none when not installed", null, Pages.stateWord(none));
        check.same("after: the size to get", "48 KB", Pages.afterText(none, detail(none)));
        check.same("after: no size, the version", "Version 2.0", Pages.afterText(none, detail(none, "", "", 0, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), false)));
        check.same("after: an update's change", "1.0 → 2.0", Pages.afterText(update, detail(update)));
        check.same("after: an update with no installed version", "Version 2.0", Pages.afterText(new Edit(update) {{ installed = null; }}.build(), detail(update)));
        check.same("after: what is installed", "Version 1.0", Pages.afterText(installed, detail(installed)));
        check.same("after: a kept package with no installed version", "Version 2.0", Pages.afterText(new Edit(installed) {{ installed = null; }}.build(), detail(installed)));

        check.same("description", "Describes a", Pages.description(detail(none)));
        check.same("the summary stands in for a missing description", "Summary of a",
            Pages.description(detail(none, "", "", 0, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), false)));
        check.same("a kept package has neither", null, Pages.description(detail(kept, "", "", 0, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), false)));
        check.same("a description without a table is one plain block, line breaks kept", "[text:One.\n\nTwo | three.]",
            Pages.descriptionBlocks("One.\n\nTwo | three.").toString());
        check.same("a table after the text is its own block", "[text:Fast., table:| A | B |\n| --- | ---: |\n| x | 1 ms |]",
            Pages.descriptionBlocks("Fast.\n\n| A | B |\n| --- | ---: |\n| x | 1 ms |").toString());
        check.same("text after a table is plain again", "[table:a | b\n-|-\n1 | 2, text:After.]",
            Pages.descriptionBlocks("a | b\n-|-\n1 | 2\n\nAfter.").toString());
        check.same("a pipe line without a delimiter is not a table", "[text:a | b\nc | d]",
            Pages.descriptionBlocks("a | b\nc | d").toString());
        check.ok("an update puts its changes first", Pages.changesFirst(update) && !Pages.changesFirst(installed));

        check.same("facts of a package", "Version=2.0;Size=48 KB;Source=Source;Section=Section;Author=An Author;Id=a", facts(Pages.facts(none, detail(none))));
        check.same("facts of an update show the change", "Version=1.0 → 2.0;Size=48 KB;Source=Source;Section=Section;Author=An Author;Id=a", facts(Pages.facts(update, detail(update))));
        Detail linked = detail(none, "d", "", 1_500_000, Arrays.asList("Core ≥ 1.0", "Other"), Arrays.asList("Rival"), Collections.emptyList(), false);
        check.same("facts omit dependencies and conflicts", "Version=2.0;Size=1.5 MB;Source=Source;Section=Section;Id=a", facts(Pages.facts(none, linked)));
        check.same("facts of a kept package: no source, section or author", "Version=2.0;Id=a",
            facts(Pages.facts(kept, detail(kept, "", "", 0, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), false))));
        check.same("a kept package with null names", "Version=2.0;Id=a", facts(Pages.facts(new Edit(kept) {{ sourceName = null; section = null; }}.build(),
            detail(kept, null, null, 0, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), false))));
        check.same("at most four versions of What's New", 4, Pages.MAX_CHANGES);
    }

    private static String facts(List<String[]> rows) {
        StringBuilder b = new StringBuilder();
        for (String[] row : rows) b.append(b.length() == 0 ? "" : ";").append(row[0]).append('=').append(row[1]);
        return b.toString();
    }

    // ---------------------------------------------------------------- Confirm and queue

    private static PlanItem item(Pkg p, String reason, WaveData.Action action) {
        return new PlanItem(p, reason, action);
    }

    private static QueueItem step(WaveData.Step step, String text, long bytes, long total, int percent) {
        return new QueueItem(pkg("a", State.NONE), step, percent, bytes, total, text, null);
    }

    private static void planAndQueue(Check check) {
        Pkg a = pkg("a", State.NONE), b = pkg("b", State.UPDATE), c = pkg("c", State.INSTALLED);
        String A = a.name, B = b.name, C = c.name;
        PlanView one = new PlanView(Arrays.asList(item(a, null, WaveData.Action.GET)), 4_107_233, false, null);
        check.same("confirm: one install, its download and what it installs",
            "[Statistics{Downloading=4.1 MB}, Modifications{Install=" + A + "}]", Pages.confirmSections(one).toString());
        check.ok("confirm: an install goes ahead in blue", !Pages.confirmDestroys(one));
        PlanView pulled = new PlanView(Arrays.asList(item(a, null, WaveData.Action.GET), item(b, "Needed by " + A, WaveData.Action.GET),
            item(c, "Replaced by " + A, WaveData.Action.REMOVE)), 0, true, null);
        check.same("confirm: what comes along and goes is listed, the reboot said",
            "[Modifications{Install=" + A + "," + B + "; Remove=" + C + "}]", Pages.confirmSections(pulled).toString());
        check.ok("confirm: replacing is still not only removing", !Pages.confirmDestroys(pulled));
        PlanView all = new PlanView(Arrays.asList(item(b, null, WaveData.Action.UPDATE), item(a, "Needed by " + B, WaveData.Action.GET)), 0, false, null);
        check.same("confirm: updates have their own section, with the change of version",
            "[Modifications{Install=" + A + "}, Update{" + B + "=1.0 \u2192 2.0}]", Pages.confirmSections(all).toString());
        PlanView updates = new PlanView(Arrays.asList(item(b, null, WaveData.Action.UPDATE)), 0, false, null);
        check.same("confirm: only updates, no Modifications", "[Update{" + B + "=1.0 \u2192 2.0}]", Pages.confirmSections(updates).toString());
        PlanView bare = new PlanView(Arrays.asList(item(new Edit(b) {{ installed = null; }}.build(), null, WaveData.Action.UPDATE)), 0, false, null);
        check.same("confirm: an update with no installed version", "[Update{" + B + "=2.0}]", Pages.confirmSections(bare).toString());
        PlanView again = new PlanView(Arrays.asList(item(c, null, WaveData.Action.REINSTALL)), 0, false, null);
        check.same("confirm: a reinstall", "[Modifications{Reinstall=" + C + "}]", Pages.confirmSections(again).toString());
        PlanView remove = new PlanView(Arrays.asList(item(c, null, WaveData.Action.REMOVE)), 0, true, null);
        check.same("confirm: a removal", "[Modifications{Remove=" + C + "}]", Pages.confirmSections(remove).toString());
        check.ok("confirm: only removing is red and starts on Add to Queue", Pages.confirmDestroys(remove));
        check.same("confirm: a reboot is a note over the actions, not a row", "Reboot required", Pages.confirmNote(pulled));
        check.same("confirm: no reboot, no note", null, Pages.confirmNote(one));
        check.ok("confirm: an empty plan is not a removal", !Pages.confirmDestroys(new PlanView(Collections.<PlanItem>emptyList(), 0, false, null)));
        check.same("words: as shown", "Get", Pages.shownWord("GET"));
        check.same("words: each word", "Reboot Now", Pages.shownWord("REBOOT NOW"));
        check.same("words: Reboot Now is left alone", "Reboot Now", Pages.shownWord("Reboot Now"));
        PlanView mixed = new PlanView(Arrays.asList(item(a, null, WaveData.Action.GET), item(c, null, WaveData.Action.REMOVE)), 0, false, null);
        check.same("plan splits installs from removals", 1, mixed.install.size());
        check.same("and removals", 1, mixed.remove.size());

        Pages.QueueLine line = Pages.queueLine(step(WaveData.Step.DONE, null, 0, 0, 0), false);
        check.ok("done: green tick", line.text.equals("Done") && line.tone == Pages.Tone.GREEN && line.right == Pages.Right.TICK);
        check.same("done with a text", "Installed 1.0", Pages.queueLine(step(WaveData.Step.DONE, "Installed 1.0", 0, 0, 0), false).text);
        line = Pages.queueLine(step(WaveData.Step.FAILED, null, 0, 0, 0), true);
        check.ok("failed: red, nothing on the right", line.text.equals("Not installed") && line.tone == Pages.Tone.RED && line.right == Pages.Right.NONE);
        check.same("skipped", "Skipped", Pages.queueLine(step(WaveData.Step.SKIPPED, null, 0, 0, 0), false).text);
        line = Pages.queueLine(step(WaveData.Step.WAITING, null, 0, 0, 0), false);
        check.ok("waiting: dim, spinner", line.text.equals("Waiting") && line.dim && line.right == Pages.Right.SPINNER);
        line = Pages.queueLine(step(WaveData.Step.WAITING, "Downloaded", 0, 4_107_233, -1), false);
        check.ok("downloaded, waiting for its turn", line.text.equals("Downloaded") && line.dim);
        check.same("waiting on a finished queue loses its spinner", Pages.Right.NONE, Pages.queueLine(step(WaveData.Step.WAITING, null, 0, 0, 0), true).right);
        line = Pages.queueLine(step(WaveData.Step.DOWNLOADING, null, 500_000, 4_107_233, 12), false);
        check.same("downloading", "Downloading, 0.5 of 4.1 MB", line.text);
        check.same("with its percent", 12, line.percent);
        check.same("downloading without a known size", "Downloading", Pages.queueLine(step(WaveData.Step.DOWNLOADING, null, 500_000, 0, -1), false).text);
        check.same("checking", "Checking", Pages.queueLine(step(WaveData.Step.CHECKING, null, 0, 0, 0), false).text);
        check.same("installing", "Installing", Pages.queueLine(step(WaveData.Step.INSTALLING, null, 0, 0, 0), false).text);
        check.same("removing", "Removing", Pages.queueLine(step(WaveData.Step.REMOVING, null, 0, 0, 0), false).text);
        check.same("a step's own text wins", "Starting", Pages.queueLine(step(WaveData.Step.INSTALLING, "Starting", 0, 0, 0), false).text);
        check.same("title while working", "Installing", Pages.queueTitle(new QueueView(Collections.emptyList(), false, false), true));
        check.same("title when done", "Done", Pages.queueTitle(new QueueView(Collections.emptyList(), true, false), true));
        check.same("title of a stale finished queue not yet seen", "Installing", Pages.queueTitle(new QueueView(Collections.emptyList(), true, false), false));
        check.same("title with no queue", "Installing", Pages.queueTitle(null, true));
        Pkg weather = new Edit(a) {{ name = "Weather"; }}.build();
        check.same("failure title", "Wave couldn't install Weather", Pages.failureTitle(new QueueItem(weather, WaveData.Step.FAILED, 0, 0, 0, "Installing", "x")));
        check.same("failure title of a removal", "Wave couldn't remove Weather", Pages.failureTitle(new QueueItem(weather, WaveData.Step.FAILED, 0, 0, 0, "Removing the module", "x")));
        check.same("failure message", "Disk full.", Pages.failureMessage(new QueueItem(weather, WaveData.Step.FAILED, 0, 0, 0, null, "Disk full.")));
        QueueItem noNet = new QueueItem(weather, WaveData.Step.FAILED, 0, 0, 0, null, "No connection.");
        QueueItem noNet2 = new QueueItem(a, WaveData.Step.FAILED, 0, 0, 0, null, "No connection.");
        QueueItem full = new QueueItem(a, WaveData.Step.FAILED, 0, 0, 0, null, "Disk full.");
        check.same("no alert while others still install", 0, Pages.failures(new QueueView(Arrays.asList(noNet), false, false)).size());
        check.same("then one for every failure", 2, Pages.failures(new QueueView(Arrays.asList(noNet,
            step(WaveData.Step.DONE, null, 0, 0, 0), full, step(WaveData.Step.SKIPPED, null, 0, 0, 0)), true, false)).size());
        check.same("one failure: as itself", "Wave couldn't install Weather", Pages.failureTitle(Arrays.asList(noNet)));
        check.same("and its message", "No connection.", Pages.failureMessage(Arrays.asList(noNet)));
        check.same("several", "2 changes failed", Pages.failureTitle(Arrays.asList(noNet, full)));
        check.same("a shared reason once", "Weather, " + A + ": No connection.", Pages.failureMessage(Arrays.asList(noNet, noNet2)));
        check.same("else each its own", "Weather: No connection.\n\n" + A + ": Disk full.", Pages.failureMessage(Arrays.asList(noNet, full)));
        check.same("failure without a message", "An unknown error occurred.", Pages.failureMessage(new QueueItem(weather, WaveData.Step.FAILED, 0, 0, 0, null, null)));
    }

    // ---------------------------------------------------------------- Search

    private static void search(Check check) {
        check.same("no query: nothing drawn", Pages.Results.BLANK, Pages.results(null));
        check.same("a query that found nothing", Pages.Results.NONE_FOUND, Pages.results(Collections.emptyList()));
        check.same("a query that found something", Pages.Results.FOUND, Pages.results(Collections.singletonList(pkg("a", State.NONE))));
    }

    // ---------------------------------------------------------------- Snapshot lookups

    private static void snapshots(Check check) {
        Pkg a = pkg("a", State.NONE), b = pkg("b", State.INSTALLED), c = pkg("c", State.UPDATE);
        WaveData.Section apps = new WaveData.Section("applications", "Applications", 2), sys = new WaveData.Section("system", "System", 1);
        java.util.Map<String, List<Pkg>> groups = new java.util.LinkedHashMap<>();
        groups.put("applications", Arrays.asList(a, b));
        groups.put("system", Collections.singletonList(c));
        java.util.Map<String, Detail> details = new java.util.LinkedHashMap<>();
        for (Pkg p : Arrays.asList(a, b, c)) details.put(p.id, detail(p));
        WaveData.Shelf mine = new WaveData.Shelf(Collections.singletonList(b), Arrays.asList(a, b, c), Arrays.asList(apps, sys), groups, details);
        WaveData.Shelf theirs = new WaveData.Shelf(Collections.singletonList(c), Collections.singletonList(c), Collections.singletonList(sys),
            Collections.singletonMap("system", Collections.singletonList(c)), Collections.singletonMap("c", detail(new Edit(c) {{ version = "9.9"; }}.build())));
        WaveData.Shelf all = new WaveData.Shelf(Collections.emptyList(), Arrays.asList(a, b, c), Arrays.asList(apps, sys), groups, details);
        java.util.Map<String, WaveData.Shelf> by = new java.util.LinkedHashMap<>();
        by.put("one", mine);
        by.put("two", theirs);
        Src one = new Src("one", "One", "https://e.org/1", null, true, "", 1, 3, false, null, false);
        Src two = new Src("two", "Two", "https://e.org/2", null, false, "", 1, 1, false, null, false);
        Snapshot s = new Snapshot(WaveData.Root.OK, null, null, Arrays.asList(one, two), all, by, Collections.emptyList(),
            Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), null, null);
        check.same("no featured across all sources", Collections.emptyList(), s.featured(null));
        check.same("featured of the default source", Collections.singletonList(b), s.featured("one"));
        check.same("featured of a source", Collections.singletonList(c), s.featured("two"));
        check.same("featured of an unknown source", Collections.emptyList(), s.featured("nope"));
        check.same("all packages", Arrays.asList(a, b, c), s.packages(null, null));
        check.same("a section across all sources", Arrays.asList(a, b), s.packages(null, "applications"));
        check.same("a source's packages", Collections.singletonList(c), s.packages("two", null));
        check.same("a section the source lacks", Collections.emptyList(), s.packages("two", "applications"));
        check.same("a source that is gone", Collections.emptyList(), s.packages("nope", null));
        check.same("section counts", 2, s.sections(null).get(0).count);
        check.same("section order is the source's", "system", s.sections(null).get(1).folder);
        check.same("a source's sections", 1, s.sections("two").size());
        check.same("detail across sources", b, s.detail("b").pkg);
        check.same("detail in the source it was browsed in", "9.9", s.detail("two", "c").pkg.version);
        check.same("merged detail", "2.0", s.detail("c").pkg.version);
        check.same("detail that isn't there", null, s.detail("two", "a"));
        check.same("detail of an unknown package", null, s.detail("zzz"));
        check.fails("a snapshot's lists can't be changed", () -> s.sources.add(one));
        check.fails("nor a shelf's", () -> mine.packages.add(a));
        check.fails("nor a plan's", () -> new PlanView(Collections.emptyList(), 0, false, null).items.add(null));
        List<Pkg> source = new ArrayList<>(Arrays.asList(a, b));
        WaveData.Shelf copy = new WaveData.Shelf(source, source, Collections.emptyList(), Collections.emptyMap(), Collections.emptyMap());
        source.clear();
        check.same("a shelf keeps its own copy", 2, copy.packages.size());
        Src many = new Src("m", "M", "https://e.org/m", null, false, "", 1, 3, false, null, false, 1000,
            Arrays.asList("x: Over 64 KB"), Collections.emptyList());
        check.same("a source with many unreadable packages counts them all", 1000, many.unreadableCount);
    }
}
