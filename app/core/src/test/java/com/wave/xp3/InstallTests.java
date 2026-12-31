package com.wave.xp3;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.wave.xp3.core.install.Credential;
import com.wave.xp3.core.install.Download;
import com.wave.xp3.core.install.Engine;
import com.wave.xp3.core.install.Plan;
import com.wave.xp3.core.install.Receipts;
import com.wave.xp3.core.install.Verify;
import com.wave.xp3.core.root.Modules;
import com.wave.xp3.core.root.ProcessShell;
import com.wave.xp3.core.root.Scripts;

import com.xp3.common.Check;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The install engine: planning, downloading, checking, receipts, and whole
 * plans run end to end through a fake `su` on a pretend phone (see Sandbox).
 */
final class InstallTests {

    private InstallTests() {}

    static void run(Check check) {
        check.run("Install: plan", () -> plan(check));
        check.run("Install: download", () -> download(check));
        check.run("Install: private source sign-in", () -> signIn(check));
        check.run("Install: verify", () -> verify(check));
        check.run("Install: receipts", () -> receipts(check));
        check.run("Install: packages", () -> packages(check));
        check.run("Install: engine end to end", () -> engine(check));
        check.run("Install: engine failures", () -> failures(check));
        check.run("Install: downloads together, installs in turn", () -> parallel(check));
        check.run("Install: a failed or stopped download among several", () -> parallelFailures(check));
        check.run("Install: downloads together and free space", () -> parallelSpace(check));
        check.run("Install: engine without root", () -> noRoot(check));
        check.run("Install: ids that can't go in a script fail the step", () -> badIds(check));
    }

    // ------------------------------------------------------------------
    // Plan
    // ------------------------------------------------------------------

    static Plan.Package pkg(String id, Plan.Kind kind, String version) {
        return new Plan.Package(id, kind, id.toUpperCase(), version, "https://example.com/" + id, 10, sha("x"));
    }

    private static Map<String, Plan.Package> offer(Plan.Package... packages) {
        Map<String, Plan.Package> out = new LinkedHashMap<>();
        for (Plan.Package p : packages) out.put(p.id, p);
        return out;
    }

    private static Map<String, Plan.Installed> phone(Plan.Installed... installed) {
        Map<String, Plan.Installed> out = new LinkedHashMap<>();
        for (Plan.Installed i : installed) out.put(i.id, i);
        return out;
    }

    private static List<Plan.Request> ask(Object... pairs) {
        List<Plan.Request> out = new ArrayList<>();
        for (int i = 0; i < pairs.length; i += 2) out.add(new Plan.Request((Plan.Op) pairs[i], (String) pairs[i + 1]));
        return out;
    }

    private static String steps(Plan plan) {
        StringBuilder s = new StringBuilder();
        for (Plan.Step step : plan.steps) {
            if (s.length() > 0) s.append(", ");
            s.append(step.op.name().toLowerCase()).append(' ').append(step.id);
        }
        return s.toString();
    }

    private static void plan(Check check) throws Exception {
        final String self = "com.wave.xp3";
        Plan.Package app = pkg("com.a.xp3", Plan.Kind.APK, "1.0");
        Plan.Package lib = pkg("lib", Plan.Kind.MODULE, "2.0");
        Plan.Package base = pkg("base", Plan.Kind.MODULE, "1.0");
        app.depends.add(new Plan.Dep("lib", "1.5"));
        lib.depends.add(new Plan.Dep("base", null));
        Plan.Package wave = pkg(self, Plan.Kind.APK, "0.2.0");
        final Map<String, Plan.Package> offered = offer(app, lib, base, wave);

        Plan p = Plan.make(ask(Plan.Op.INSTALL, self, Plan.Op.INSTALL, "com.a.xp3"), offered, phone(), null, self);
        check.same("deps first, Wave last", "install base, install lib, install com.a.xp3, install com.wave.xp3", steps(p));
        check.same("why", "Needed by LIB", p.steps.get(0).why);
        check.ok("self flagged", p.steps.get(3).self);
        check.ok("reboot", p.needsReboot());

        p = Plan.make(ask(Plan.Op.INSTALL, "com.a.xp3"), offered,
            phone(new Plan.Installed("lib", Plan.Kind.MODULE, "1.6", false),
                new Plan.Installed("base", Plan.Kind.MODULE, "0.1", false)), null, self);
        check.same("satisfied deps skipped", "install com.a.xp3", steps(p));
        check.ok("apk only, no reboot", !p.needsReboot());

        p = Plan.make(ask(Plan.Op.INSTALL, "com.a.xp3"), offered,
            phone(new Plan.Installed("lib", Plan.Kind.MODULE, "1.0", false),
                new Plan.Installed("base", Plan.Kind.MODULE, "1.0", false)), null, self);
        check.same("too old dep updated", "update lib, install com.a.xp3", steps(p));

        p = Plan.make(ask(Plan.Op.INSTALL, "base"), offered,
            phone(new Plan.Installed("base", Plan.Kind.MODULE, "1.0", false)), null, self);
        check.same("asked for the same: reinstall", "reinstall base", steps(p));
        p = Plan.make(ask(Plan.Op.REINSTALL, "base"), offered,
            phone(new Plan.Installed("base", Plan.Kind.MODULE, "1.0", false)), null, self);
        check.same("reinstall", "reinstall base", steps(p));
        p = Plan.make(ask(Plan.Op.INSTALL, "base"), offered,
            phone(new Plan.Installed("base", Plan.Kind.MODULE, "1.0", true)), null, self);
        check.same("pending removal: install again", "install base", steps(p));

        check.fails("newer on phone", "which is newer than", () -> Plan.make(ask(Plan.Op.INSTALL, "base"), offered,
            phone(new Plan.Installed("base", Plan.Kind.MODULE, "3.0", false)), null, self));
        check.fails("unknown", "No source offers nope", () -> Plan.make(ask(Plan.Op.INSTALL, "nope"), offered,
            phone(), null, self));
        check.fails("nothing", "Nothing to do", () -> Plan.make(ask(), offered, phone(), null, self));

        Plan.Package needy = pkg("needy", Plan.Kind.APK, "1.0");
        needy.depends.add(new Plan.Dep("lib", "9.0"));
        check.fails("dep too new for any source", "lib 9.0 or newer",
            () -> Plan.make(ask(Plan.Op.INSTALL, "needy"), offer(needy, lib, base), phone(), null, self));
        Plan.Package orphan = pkg("orphan", Plan.Kind.APK, "1.0");
        orphan.depends.add(new Plan.Dep("ghost", null));
        check.fails("missing dep", "ghost", () -> Plan.make(ask(Plan.Op.INSTALL, "orphan"), offer(orphan),
            phone(), null, self));

        Plan.Package x = pkg("x", Plan.Kind.MODULE, "1");
        Plan.Package y = pkg("y", Plan.Kind.MODULE, "1");
        x.depends.add(new Plan.Dep("y", null));
        y.depends.add(new Plan.Dep("x", null));
        check.fails("cycle", "depends on itself", () -> Plan.make(ask(Plan.Op.INSTALL, "x"), offer(x, y),
            phone(), null, self));

        Plan.Package fighter = pkg("fighter", Plan.Kind.MODULE, "1");
        fighter.conflicts.add("base");
        check.fails("conflict with installed", "alongside BASE", () -> Plan.make(ask(Plan.Op.INSTALL, "fighter"),
            offer(fighter, base), phone(new Plan.Installed("base", Plan.Kind.MODULE, "1.0", false)), null, self));
        check.fails("conflict in plan", "alongside", () -> Plan.make(
            ask(Plan.Op.INSTALL, "fighter", Plan.Op.INSTALL, "base"), offer(fighter, base), phone(), null, self));
        p = Plan.make(ask(Plan.Op.INSTALL, "fighter", Plan.Op.REMOVE, "base"), offer(fighter, base),
            phone(new Plan.Installed("base", Plan.Kind.MODULE, "1.0", false)), null, self);
        check.same("conflict removed in the same plan", "remove base, install fighter", steps(p));
        check.fails("conflict declared by the installed one", "alongside FIGHTER", () -> Plan.make(
            ask(Plan.Op.INSTALL, "base"), offer(fighter, base),
            phone(new Plan.Installed("fighter", Plan.Kind.MODULE, "1", false)), null, self));

        Plan.Package improved = pkg("messages_improved", Plan.Kind.MODULE, "1.2.0");
        improved.replaces.add("messages_argon");
        p = Plan.make(ask(Plan.Op.INSTALL, "messages_improved"), offer(improved),
            phone(new Plan.Installed("messages_argon", Plan.Kind.MODULE, "dev", false)), null, self);
        check.same("replaces, after", "install messages_improved, remove messages_argon", steps(p));
        check.same("replaced why", "Replaced by MESSAGES_IMPROVED", p.steps.get(1).why);
        p = Plan.make(ask(Plan.Op.INSTALL, "messages_improved"), offer(improved), phone(), null, self);
        check.same("replaces nothing installed", "install messages_improved", steps(p));

        check.fails("remove a dependency", "needs LIB", () -> Plan.make(ask(Plan.Op.REMOVE, "lib"), offered,
            phone(new Plan.Installed("lib", Plan.Kind.MODULE, "2.0", false),
                new Plan.Installed("com.a.xp3", Plan.Kind.APK, "1.0", false)), null, self));
        p = Plan.make(ask(Plan.Op.REMOVE, "lib", Plan.Op.REMOVE, "com.a.xp3"), offered,
            phone(new Plan.Installed("lib", Plan.Kind.MODULE, "2.0", false),
                new Plan.Installed("com.a.xp3", Plan.Kind.APK, "1.0", false)), null, self);
        check.same("remove both", "remove lib, remove com.a.xp3", steps(p));
        check.fails("remove self", "Wave can't remove itself", () -> Plan.make(ask(Plan.Op.REMOVE, self), offered,
            phone(new Plan.Installed(self, Plan.Kind.APK, "0.1.0", false)), null, self));
        check.fails("remove missing", "isn't installed", () -> Plan.make(ask(Plan.Op.REMOVE, "lib"), offered,
            phone(), null, self));
        check.fails("remove and install", "remove and install", () -> Plan.make(
            ask(Plan.Op.REMOVE, "base", Plan.Op.INSTALL, "base"), offered,
            phone(new Plan.Installed("base", Plan.Kind.MODULE, "0.5", false)), null, self));

        Plan.Package picky = pkg("picky", Plan.Kind.APK, "1");
        picky.devices.add("XP3800");
        picky.minSdk = 27;
        Plan.Device xp3 = new Plan.Device(27, "XP3plus", "XP3800");
        check.same("compatible", "install picky",
            steps(Plan.make(ask(Plan.Op.INSTALL, "picky"), offer(picky), phone(), xp3, self)));
        check.fails("other phone", "doesn't support this model", () -> Plan.make(ask(Plan.Op.INSTALL, "picky"),
            offer(picky), phone(), new Plan.Device(27, "pixel"), self));
        check.fails("old android", "newer Android", () -> Plan.make(ask(Plan.Op.INSTALL, "picky"),
            offer(picky), phone(), new Plan.Device(26, "XP3800"), self));

        Plan.Package odd = new Plan.Package("odd", Plan.Kind.of("theme"), "Odd", "1", "https://e/x", 1, sha("x"));
        check.fails("unknown type", "type of package", () -> Plan.make(ask(Plan.Op.INSTALL, "odd"), offer(odd),
            phone(), null, self));
        check.fails("kind changed", "different type", () -> Plan.make(ask(Plan.Op.INSTALL, "base"), offered,
            phone(new Plan.Installed("base", Plan.Kind.APK, "0.1", false)), null, self));
    }

    // ------------------------------------------------------------------
    // A file server with ranges, and a way to cut a download short
    // ------------------------------------------------------------------

    static final class Files2 implements AutoCloseable {
        final HttpServer server;
        final Map<String, byte[]> files = Collections.synchronizedMap(new HashMap<String, byte[]>());
        /** Path -> bytes after which the next answer is cut off (once). */
        final Map<String, Integer> cut = Collections.synchronizedMap(new HashMap<String, Integer>());
        final List<String> ranges = Collections.synchronizedList(new ArrayList<String>());
        volatile boolean ignoreRanges;
        /** Answer every request with this status (0: serve normally). */
        volatile int failWith;
        /** After a cut, answer 503 from then on, as a server going down would. */
        volatile boolean failAfterCut;
        /** Called with each request's file name before it is answered; may block. */
        volatile java.util.function.Consumer<String> onRequest = name -> {};
        private final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();

        Files2() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(pool);
            server.createContext("/", this::serve);
            server.start();
        }

        String url(String name) {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/" + name;
        }

        private void serve(HttpExchange ex) throws IOException {
            String name = ex.getRequestURI().getPath().substring(1);
            onRequest.accept(name);
            byte[] body = files.get(name);
            if (body == null) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            String range = ex.getRequestHeaders().getFirst("Range");
            ranges.add(range == null ? "-" : range);
            if (failWith > 0) {
                ex.sendResponseHeaders(failWith, -1);
                ex.close();
                return;
            }
            int from = 0;
            int status = 200;
            if (range != null && !ignoreRanges && range.startsWith("bytes=") && range.endsWith("-")) {
                from = Integer.parseInt(range.substring(6, range.length() - 1));
                if (from >= body.length) {
                    ex.sendResponseHeaders(416, -1);
                    ex.close();
                    return;
                }
                status = 206;
                ex.getResponseHeaders().add("Content-Range",
                    "bytes " + from + "-" + (body.length - 1) + "/" + body.length);
            }
            int length = body.length - from;
            ex.sendResponseHeaders(status, length);
            OutputStream out = ex.getResponseBody();
            Integer stop = cut.remove(name);
            if (stop != null && failAfterCut) failWith = 503;
            try {
                if (stop != null) {
                    out.write(body, from, Math.min(stop, length));
                    out.flush();
                    // Drop the connection mid-body.
                    ex.getHttpContext().getServer();
                    throw new IOException("cut");
                }
                out.write(body, from, length);
            } finally {
                if (stop != null) {
                    // Closing the raw exchange without finishing the body.
                    try {
                        ex.getResponseBody().close();
                    } catch (IOException ignored) {
                        // Expected: the body was short.
                    }
                } else {
                    out.close();
                }
            }
        }

        @Override
        public void close() {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    private static byte[] bytes(int n, int seed) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (i * 31 + seed);
        return b;
    }

    static String sha(String text) {
        return sha(text.getBytes(StandardCharsets.UTF_8));
    }

    static String sha(byte[] data) {
        try {
            StringBuilder s = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) s.append(String.format("%02x", b & 0xff));
            return s.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** A host that may want a sign-in, may send elsewhere, and notes what each request carried. */
    static final class Host implements AutoCloseable {
        final HttpServer server;
        final Map<String, byte[]> files = Collections.synchronizedMap(new HashMap<String, byte[]>());
        /** Path -> the Authorization it needs (else 401). */
        final Map<String, String> needs = Collections.synchronizedMap(new HashMap<String, String>());
        /** Path -> where it redirects (302). */
        final Map<String, String> moved = Collections.synchronizedMap(new HashMap<String, String>());
        /** "path Authorization Accept" per request ("-" for none). */
        final List<String> seen = Collections.synchronizedList(new ArrayList<String>());
        volatile int refuseWith = 401;

        Host() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::serve);
            server.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void serve(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            String accept = ex.getRequestHeaders().getFirst("Accept");
            seen.add(path + " " + (auth == null ? "-" : auth) + " " + (accept == null || accept.contains("*/*") ? "-" : accept));
            String need = needs.get(path);
            if (need != null && !need.equals(auth)) {
                ex.sendResponseHeaders(refuseWith, -1);
                ex.close();
                return;
            }
            String to = moved.get(path);
            if (to != null) {
                ex.getResponseHeaders().add("Location", to);
                ex.sendResponseHeaders(302, -1);
                ex.close();
                return;
            }
            byte[] body = files.get(path);
            if (body == null) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static void signIn(Check check) throws Exception {
        // Where a source's sign-in goes, and where it never does.
        check.same("no sign-in in a public address", null, Credential.of("https://github.com/thooton/wave"));
        check.same("nor in a broken one", null, Credential.of("not an address"));
        Credential gh = Credential.of("https://thooton:ghp_SECRET@github.com/thooton/Wave_Private_Packages.git");
        check.ok("named by its host only", !gh.toString().contains("SECRET") && gh.toString().contains("github.com"));
        check.same("GitHub asset of its repository: Bearer and the binary",
            "[Authorization, Bearer ghp_SECRET, Accept, application/octet-stream]",
            Arrays.toString(gh.headersFor("https://api.github.com/repos/thooton/wave_private_packages/releases/assets/123")));
        check.same("another repository's asset gets nothing", null,
            gh.headersFor("https://api.github.com/repos/thooton/other/releases/assets/123"));
        check.same("another API call gets nothing", null,
            gh.headersFor("https://api.github.com/repos/thooton/wave_private_packages/contents/x"));
        check.same("an asset address with a query gets nothing", null,
            gh.headersFor("https://api.github.com/repos/thooton/wave_private_packages/releases/assets/1?x=1"));
        check.same("GitHub's CDN gets nothing", null,
            gh.headersFor("https://objects.githubusercontent.com/github-production-release-asset/1?X-Amz-Signature=s"));
        check.same("a look-alike host gets nothing", null,
            gh.headersFor("https://api.github.com.evil.test/repos/thooton/wave_private_packages/releases/assets/1"));
        check.same("plain http to the same host gets nothing", null,
            gh.headersFor("http://github.com/thooton/wave_private_packages/releases/download/v1/a.apk"));
        check.same("the source's own host: Basic, as Git", "[Authorization, Basic dGhvb3RvbjpnaHBfU0VDUkVU]",
            Arrays.toString(gh.headersFor("https://GitHub.com:443/thooton/wave_private_packages/releases/download/v1/a.apk")));
        check.same("a token alone is the user name", "[Authorization, Bearer ghp_ALONE, Accept, application/octet-stream]",
            Arrays.toString(Credential.of("https://ghp_ALONE@github.com/thooton/p").headersFor(
                "https://api.github.com/repos/thooton/p/releases/assets/9")));
        Credential self = Credential.of("https://u:t@git.example.org/team/apps");
        check.same("another port is another host", null, self.headersFor("https://git.example.org:8443/team/apps/a.apk"));
        check.same("another host gets nothing", null, self.headersFor("https://cdn.example.org/team/apps/a.apk"));
        check.same("not GitHub: no API rule", null, self.headersFor("https://api.github.com/repos/team/apps/releases/assets/1"));

        Download.backoffMs = 10;
        File dir = Files.createTempDirectory("wave-sign-in").toFile();
        try (Host source = new Host(); Host cdn = new Host()) {
            final byte[] data = bytes(5000, 3);
            String basic = "Basic " + java.util.Base64.getEncoder().encodeToString("alice:s3cret".getBytes(StandardCharsets.UTF_8));
            Credential alice = Credential.of(source.base().replace("http://", "http://alice:s3cret@") + "/team/apps");
            final File to = new File(dir, "a.apk");

            // The source's own host wants it, and gets it.
            source.files.put("/files/a.apk", data);
            source.needs.put("/files/a.apk", basic);
            Download.fetch(source.base() + "/files/a.apk", data.length, sha(data), to, null, null, alice);
            check.ok("signed in and saved", Arrays.equals(data, Files.readAllBytes(to.toPath())));
            check.same("sent once, to the source", "[/files/a.apk " + basic + " -]", source.seen.toString());

            // It sends the download on to another host: that hop goes without it.
            to.delete();
            source.seen.clear();
            source.moved.put("/files/b.apk", cdn.base() + "/blob/b?sig=1");
            source.needs.put("/files/b.apk", basic);
            cdn.files.put("/blob/b", data);
            Download.fetch(source.base() + "/files/b.apk", data.length, sha(data), to, null, null, alice);
            check.ok("followed the redirect", Arrays.equals(data, Files.readAllBytes(to.toPath())));
            check.same("the source got the sign-in", "[/files/b.apk " + basic + " -]", source.seen.toString());
            check.same("the other host didn't", "[/blob/b - -]", cdn.seen.toString());

            // Refusals say what to do.
            to.delete();
            check.fails("no sign-in", "This source needs a sign-in",
                () -> Download.fetch(source.base() + "/files/a.apk", data.length, sha(data), to, null, null, null));
            Credential wrong = Credential.of(source.base().replace("http://", "http://alice:old@") + "/team/apps");
            check.fails("a wrong token", "didn't accept the sign-in",
                () -> Download.fetch(source.base() + "/files/a.apk", data.length, sha(data), to, null, null, wrong));
            source.refuseWith = 403;
            check.fails("403 is the same", "didn't accept the sign-in",
                () -> Download.fetch(source.base() + "/files/a.apk", data.length, sha(data), to, null, null, wrong));
            cdn.needs.put("/blob/c", "Basic x");
            check.fails("another host wanting one", "signs in only to the host of the source",
                () -> Download.fetch(cdn.base() + "/blob/c", data.length, sha(data), to, null, null, alice));
            check.ok("no part left", !new File(dir, "a.apk.part").exists());

            // A manifest can't carry one, and redirects can't leave https or go on forever.
            check.fails("sign-in in a manifest's address", "contains a sign-in",
                () -> Download.fetch("https://bob:pw@example.com/a.apk", data.length, sha(data), to, null, null, null));
            source.moved.put("/files/plain", "http://example.com/a.apk");
            check.fails("redirect off https", "without https",
                () -> Download.fetch(source.base() + "/files/plain", data.length, sha(data), to, null, null, null));
            source.moved.put("/files/loop", "/files/loop");
            check.fails("redirect loop", "too many redirects",
                () -> Download.fetch(source.base() + "/files/loop", data.length, sha(data), to, null, null, null));

            // Through the engine: signed in, and the token is nowhere it keeps.
            source.needs.clear();
            source.moved.clear();
            source.refuseWith = 401;
            byte[] apk = apk("com.p.xp3", "1", 1);
            source.files.put("/files/p.apk", apk);
            source.needs.put("/files/p.apk", basic);
            Plan.Package p = new Plan.Package("com.p.xp3", Plan.Kind.APK, "P", "1", source.base() + "/files/p.apk",
                apk.length, sha(apk));
            p.source = source.base() + "/team/apps";
            p.credential = alice;
            try (Sandbox box = new Sandbox()) {
                FakePlatform platform = new FakePlatform(new File(box.root, "cache/downloads"));
                File receiptsFile = new File(box.root, "r.json");
                ProcessShell none = new ProcessShell(Arrays.asList(new File(box.root, "no-su").getPath()), null);
                Engine e = new Engine(Plan.make(ask(Plan.Op.INSTALL, "com.p.xp3"), offer(p), phone(), null, "com.wave.xp3"),
                    none, platform, Receipts.load(receiptsFile), null, null, "com.wave.xp3")
                    .apps(new Engine.Apps() {
                        @Override
                        public com.wave.xp3.core.root.PmResult install(File file, String pkg, boolean self) {
                            return com.wave.xp3.core.root.PmResult.success();
                        }

                        @Override
                        public com.wave.xp3.core.root.PmResult uninstall(String pkg) {
                            return com.wave.xp3.core.root.PmResult.success();
                        }
                    });
                e.run();
                check.ok("installed from a private source: " + e.items(), e.succeeded());
                String kept = new String(Files.readAllBytes(receiptsFile.toPath()), StandardCharsets.UTF_8);
                check.ok("receipt names the source: " + kept, kept.contains("/team/apps"));
                check.ok("receipt has no sign-in", !kept.contains("s3cret") && !kept.contains("alice") && !kept.contains("Basic"));
                check.ok("nor does what the queue shows", !String.valueOf(e.items()).contains("s3cret"));
            }
        }
    }

    private static void download(Check check) throws Exception {
        Download.backoffMs = 10;
        File dir = Files.createTempDirectory("wave-download").toFile();
        try (Files2 server = new Files2()) {
            final byte[] data = bytes(300000, 7);
            server.files.put("a.zip", data);
            final File to = new File(dir, "a.zip");
            final File part = new File(dir, "a.zip.part");
            final long[] seen = {-1, -1};
            Download.fetch(server.url("a.zip"), data.length, sha(data), to, (done, total) -> {
                seen[0] = done;
                seen[1] = total;
            }, null);
            check.ok("saved", Arrays.equals(data, Files.readAllBytes(to.toPath())));
            check.same("progress end", (long) data.length, seen[0]);
            check.same("progress total", (long) data.length, seen[1]);
            check.ok("no part", !part.exists());

            // Cut off half way: the same call resumes from what arrived.
            to.delete();
            server.cut.put("a.zip", 120000);
            server.ranges.clear();
            Download.fetch(server.url("a.zip"), data.length, sha(data), to, null, null);
            check.ok("resumed whole", Arrays.equals(data, Files.readAllBytes(to.toPath())));
            check.same("asked for the rest", "[-, bytes=120000-]", server.ranges.toString());

            // Cut, and the server goes down: it fails, keeping what arrived;
            // the next call asks only for the rest.
            to.delete();
            server.cut.put("a.zip", 120000);
            server.failAfterCut = true;
            server.ranges.clear();
            check.fails("server down", "503", () -> Download.fetch(server.url("a.zip"), data.length, sha(data), to,
                null, null));
            check.same("part kept", 120000L, part.length());
            check.ok("nothing saved", !to.exists());
            server.failAfterCut = false;
            server.failWith = 0;
            server.ranges.clear();
            Download.fetch(server.url("a.zip"), data.length, sha(data), to, null, null);
            check.ok("resumed later", Arrays.equals(data, Files.readAllBytes(to.toPath())));
            check.same("only the rest", "[bytes=120000-]", server.ranges.toString());

            // A server that ignores ranges: starts again, in the same call.
            to.delete();
            server.cut.put("a.zip", 1000);
            server.ignoreRanges = true;
            server.ranges.clear();
            Download.fetch(server.url("a.zip"), data.length, sha(data), to, null, null);
            check.ok("restarted whole", Arrays.equals(data, Files.readAllBytes(to.toPath())));
            check.same("asked, then took it all", "[-, bytes=1000-, -]", server.ranges.toString());
            server.ignoreRanges = false;

            // A server failing from the start: one try, nothing kept.
            to.delete();
            server.failWith = 500;
            server.ranges.clear();
            check.fails("server error", "500", () -> Download.fetch(server.url("a.zip"), data.length, sha(data), to,
                null, null));
            check.same("no retry without progress", 1, server.ranges.size());
            check.ok("server error leaves nothing", !to.exists() && part.length() == 0);
            server.failWith = 0;

            to.delete();
            check.fails("wrong hash", "checksum is different", () -> Download.fetch(server.url("a.zip"), data.length,
                sha("other"), to, null, null));
            check.ok("wrong hash leaves nothing", !to.exists() && !part.exists());
            check.fails("wrong size", "size", () -> Download.fetch(server.url("a.zip"), data.length - 1,
                sha(data), to, null, null));
            check.ok("wrong size leaves nothing", !to.exists() && !part.exists());
            check.fails("missing", "missing", () -> Download.fetch(server.url("nope.zip"), 10, sha("x"), to,
                null, null));
            check.fails("http elsewhere", "https", () -> Download.fetch("http://example.com/a", 10, sha("x"), to,
                null, null));
            check.fails("bad sha", "SHA-256", () -> Download.fetch(server.url("a.zip"), 10, "nothex", to, null, null));
            check.fails("stopped", "Stopped", () -> Download.fetch(server.url("a.zip"), data.length, sha(data), to,
                null, () -> true));
            check.ok("stopped leaves nothing", !to.exists() && !part.exists());
            check.fails("too big", "size", () -> Download.fetch(server.url("a.zip"), 4L << 30, sha(data), to,
                null, null));
            File refused = new File(dir, "refused");
            check.fails("no network", () -> Download.fetch("http://127.0.0.1:1/x", 10, sha("x"), refused, null, null));
            check.ok("no network leaves nothing", !refused.exists() && !new File(dir, "refused.part").exists());
        } finally {
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }

    // ------------------------------------------------------------------

    static File moduleZip(File dir, String id, String version) throws IOException {
        File zip = new File(dir, id + "-" + version + ".zip");
        writeModuleZip(zip, "id=" + id + "\nname=" + id + "\nversion=" + version + "\nversionCode=1\nauthor=t\n");
        return zip;
    }

    static void writeModuleZip(File zip, String prop) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            if (prop != null) {
                out.putNextEntry(new ZipEntry("module.prop"));
                out.write(prop.getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
            out.putNextEntry(new ZipEntry("system/app/X/X.apk"));
            out.write(new byte[] {1, 2, 3});
            out.closeEntry();
        }
    }

    private static void verify(Check check) throws Exception {
        File dir = Files.createTempDirectory("wave-verify").toFile();
        try {
            File zip = moduleZip(dir, "m1", "1.2.0");
            check.same("module ok", null, Verify.module(zip, "m1", "1.2.0"));
            check.same("module version parts", null, Verify.module(zip, "m1", "1.2"));
            check.same("module other id", "The download is module m1. Wave expected module m2.", Verify.module(zip, "m2", "1.2.0"));
            check.ok("module other version", Verify.module(zip, "m1", "1.3").contains("version 1.2.0"));
            File noProp = new File(dir, "noprop.zip");
            writeModuleZip(noProp, null);
            check.same("no module.prop", "The download isn't a module.", Verify.module(noProp, "m1", "1"));
            File notZip = new File(dir, "not.zip");
            Sandbox.write(notZip, "hello");
            check.same("not a zip", "The download isn't a module.", Verify.module(notZip, "m1", "1"));
            File badId = new File(dir, "badid.zip");
            writeModuleZip(badId, "id=../x\nversion=1\n");
            check.same("bad id", "The module doesn't have a valid id.", Verify.module(badId, "../x", "1"));

            check.same("apk ok new", null, Verify.apk("com.a", "1.0", "com.a", "1.0", 3, -1, null, false));
            check.same("apk ok update", null, Verify.apk("com.a", "1.1", "com.a", "1.1", 4, 3, "1.0", true));
            check.same("apk unreadable", "The download isn't a readable app.",
                Verify.apk("com.a", "1.0", null, null, 0, -1, null, false));
            check.same("apk other package", "The download is app com.b. Wave expected app com.a.",
                Verify.apk("com.a", "1.0", "com.b", "1.0", 3, -1, null, false));
            check.ok("apk other version", Verify.apk("com.a", "1.0", "com.a", "0.9", 3, -1, null, false)
                .contains("0.9"));
            check.same("apk other key", "The installed app has a different signing key.",
                Verify.apk("com.a", "1.0", "com.a", "1.0", 3, 2, "0.9", false));
            check.ok("apk older code", Verify.apk("com.a", "1.0", "com.a", "1.0", 2, 3, "1.0", true)
                .contains("older"));
        } finally {
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }

    private static void receipts(Check check) throws Exception {
        File dir = Files.createTempDirectory("wave-receipts").toFile();
        try {
            File file = new File(dir, "receipts.json");
            Receipts r = Receipts.load(file);
            check.same("empty", 0, r.all().size());
            r.record(new Receipts.Receipt("m1", Plan.Kind.MODULE, "1.0", "https://src", sha("a"), 1000));
            r.record(new Receipts.Receipt("com.a", Plan.Kind.APK, "2.0", null, null, 2000));
            Receipts again = Receipts.load(file);
            check.same("kept", 2, again.all().size());
            check.same("kind", Plan.Kind.MODULE, again.get("m1").kind);
            check.same("source", "https://src", again.get("m1").source);
            check.same("time", 2000L, again.get("com.a").time);
            again.forget("m1");
            check.same("forgot", null, Receipts.load(file).get("m1"));
            Sandbox.write(file, "{not json");
            check.same("garbage is empty", 0, Receipts.load(file).all().size());
            Sandbox.write(file, "{\"schema\":1,\"packages\":{\"a\":{\"type\":\"apk\"},\"b\":{\"type\":\"module\","
                + "\"version\":\"1\"},\"c\":5}}");
            check.same("bad entries skipped", 1, Receipts.load(file).all().size());
        } finally {
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }

    private static void packages(Check check) throws Exception {
        String json = "{\"id\": \"messages_improved\", \"type\": \"module\", \"name\": \"Messages\","
            + " \"summary\": \"s\", \"version\": \"1.2.0\", \"download\": {\"url\": \"https://e.com/m.zip\","
            + " \"size\": 5, \"sha256\": \"" + sha("x") + "\"}, \"requires\": {\"device\": [\"XP3800\"], \"sdk\": 27},"
            + " \"depends\": [\"base\", {\"id\": \"lib\", \"min\": \"1.0\"}], \"conflicts\": [\"c\"],"
            + " \"replaces\": [\"messages_argon\"]}";
        Plan.Package p = com.wave.xp3.core.install.Packages.of(
            com.wave.xp3.core.sources.PackageManifest.parse(json.getBytes(StandardCharsets.UTF_8)));
        check.same("kind", Plan.Kind.MODULE, p.kind);
        check.same("url", "https://e.com/m.zip", p.url);
        check.same("deps", 2, p.depends.size());
        check.same("any version", null, p.depends.get(0).min);
        check.same("min", "1.0", p.depends.get(1).min);
        check.same("replaces", "messages_argon", p.replaces.get(0));
        check.same("sdk", 27, p.minSdk);
        check.same("device", "XP3800", p.devices.get(0));

        com.wave.xp3.core.install.Packages.PlanFile f = com.wave.xp3.core.install.Packages.planFile(
            "{\"source\": \"debug\", \"requests\": [{\"op\": \"install\", \"id\": \"a\"},"
            + " {\"op\": \"remove\", \"id\": \"b\"}], \"packages\": [{\"id\": \"a\", \"type\": \"module\","
            + " \"version\": \"1\", \"download\": {\"url\": \"http://127.0.0.1:8000/a.zip\", \"size\": 9,"
            + " \"sha256\": \"" + sha("y") + "\"}, \"depends\": [{\"id\": \"z\"}]}]}");
        check.same("plan source", "debug", f.source);
        check.same("plan requests", 2, f.requests.size());
        check.same("plan remove", Plan.Op.REMOVE, f.requests.get(1).op);
        check.same("plan size", 9L, f.packages.get("a").size);
        check.same("plan dep", "z", f.packages.get("a").depends.get(0).id);
        check.fails("plan bad op", () -> com.wave.xp3.core.install.Packages.planFile(
            "{\"requests\": [{\"op\": \"explode\", \"id\": \"a\"}]}"));
    }

    // ------------------------------------------------------------------
    // The engine, end to end
    // ------------------------------------------------------------------

    /**
     * The platform's view of APKs, faked: a test APK is the text
     * "APK <package> <version> <code>", and the phone's copies are a map.
     */
    static final class FakePlatform implements Engine.Platform {
        final File downloads;
        final Map<String, long[]> phoneCodes = new HashMap<>();
        boolean otherKey;
        /** Free space, when a test sets it. */
        java.util.function.LongSupplier space;

        FakePlatform(File downloads) {
            this.downloads = downloads;
            downloads.mkdirs();
        }

        @Override
        public File downloads() {
            if (space == null) return downloads;
            return new File(downloads.getPath()) {
                @Override
                public long getUsableSpace() {
                    return space.getAsLong();
                }
            };
        }

        @Override
        public Engine.Apk read(File apk, String packageName) {
            try {
                String[] parts = new String(Files.readAllBytes(apk.toPath()), StandardCharsets.UTF_8).split(" ");
                if (parts.length != 4 || !parts[0].equals("APK")) return new Engine.Apk(null, null, 0, -1, null, false);
                long[] phone = phoneCodes.get(parts[1]);
                return new Engine.Apk(parts[1], parts[2], Long.parseLong(parts[3]),
                    phone == null ? -1 : phone[0], phone == null ? null : "old", !otherKey);
            } catch (IOException e) {
                return new Engine.Apk(null, null, 0, -1, null, false);
            }
        }

        @Override
        public String selfActivity() {
            return ".MainActivity";
        }
    }

    static byte[] apk(String pkg, String version, int code) {
        return ("APK " + pkg + " " + version + " " + code).getBytes(StandardCharsets.UTF_8);
    }

    static Plan.Package serve(Files2 server, String id, Plan.Kind kind, String version, byte[] data) {
        String name = id + "-" + version + (kind == Plan.Kind.APK ? ".apk" : ".zip");
        server.files.put(name, data);
        return new Plan.Package(id, kind, id, version, server.url(name), data.length, sha(data));
    }

    private static void engine(Check check) throws Exception {
        try (Sandbox box = new Sandbox(); Files2 server = new Files2()) {
            File zip = moduleZip(box.root, "lib", "2.0");
            Plan.Package lib = serve(server, "lib", Plan.Kind.MODULE, "2.0", Files.readAllBytes(zip.toPath()));
            lib.replaces.add("old_mod");
            Plan.Package app = serve(server, "com.a.xp3", Plan.Kind.APK, "1.0", apk("com.a.xp3", "1.0", 3));
            app.depends.add(new Plan.Dep("lib", null));
            lib.source = "https://example.com/other";
            Plan.Package wave = serve(server, "com.wave.xp3", Plan.Kind.APK, "0.2.0", apk("com.wave.xp3", "0.2.0", 2));
            Plan.Package gone = pkg("com.gone.xp3", Plan.Kind.APK, "1");

            // The phone: an old module the new one replaces, an app to remove.
            box.file("modules/old_mod").mkdirs();
            Sandbox.write(box.file("modules/old_mod/module.prop"), "id=old_mod\nversion=dev\n");

            Plan plan = Plan.make(ask(Plan.Op.INSTALL, "com.wave.xp3", Plan.Op.INSTALL, "com.a.xp3",
                Plan.Op.REMOVE, "com.gone.xp3"), offer(lib, app, wave, gone),
                phone(new Plan.Installed("old_mod", Plan.Kind.MODULE, "dev", false),
                    new Plan.Installed("com.gone.xp3", Plan.Kind.APK, "1", false),
                    new Plan.Installed("com.wave.xp3", Plan.Kind.APK, "0.1.0", false)), null, "com.wave.xp3");
            check.same("the plan", "remove com.gone.xp3, install lib, remove old_mod, install com.a.xp3, "
                + "update com.wave.xp3", steps(plan));

            FakePlatform platform = new FakePlatform(new File(box.root, "cache/downloads"));
            platform.phoneCodes.put("com.wave.xp3", new long[] {1});
            File receiptsFile = new File(box.root, "files/receipts.json");
            Receipts receipts = Receipts.load(receiptsFile);
            receipts.record(new Receipts.Receipt("old_mod", Plan.Kind.MODULE, "dev", null, null, 1));
            final List<String> seen = Collections.synchronizedList(new ArrayList<String>());
            ProcessShell shell = new ProcessShell(box.su(), box.env());
            Engine engine = new Engine(plan, shell, platform, receipts, e -> {
                for (Engine.Item i : e.items()) {
                    String s = i.step.id + ":" + i.phase;
                    if (seen.isEmpty() || !seen.get(seen.size() - 1).equals(s)) seen.add(s);
                }
            }, "https://example.com/source", "com.wave.xp3");
            engine.run();
            shell.close();

            check.ok("finished", engine.finished());
            check.ok("all done: " + engine.items(), engine.succeeded());
            check.ok("reboot needed", engine.rebootNeeded());
            check.ok("self updating", engine.selfUpdating());
            check.ok("watchdog note", engine.watchdogNote() != null);
            check.ok("watchdog installed", box.file("post-fs-data.d/wave-watchdog.sh").canExecute()
                && box.file("service.d/wave-watchdog.sh").canExecute());
            check.ok("module waiting", box.file("modules_update/lib/module.prop").isFile());
            check.same("module under watch", "lib\n", box.read("wave/pending"));
            check.ok("replaced flagged", box.file("modules/old_mod/remove").isFile());
            String calls = box.calls();
            check.ok("uninstall", calls.contains("pm uninstall com.gone.xp3"));
            check.ok("streamed install", calls.contains("pm install -r -S " + app.size)
                && calls.contains("pm got " + app.size + " bytes"));
            check.ok("compiled", calls.contains("cmd package compile -m speed com.a.xp3"));
            check.ok("in order", calls.indexOf("pm uninstall") < calls.indexOf("magisk --install-module")
                && calls.indexOf("magisk --install-module") < calls.indexOf("pm install -r -S " + app.size));
            check.ok("downloads cleaned", platform.downloads.listFiles().length == 0);
            check.ok("progress seen", seen.contains("com.a.xp3:DOWNLOADING") && seen.contains("lib:INSTALLING"));

            Receipts after = Receipts.load(receiptsFile);
            check.same("app receipt", "1.0", after.get("com.a.xp3").version);
            check.same("app source", "https://example.com/source", after.get("com.a.xp3").source);
            check.same("module receipt", Plan.Kind.MODULE, after.get("lib").kind);
            check.same("package's own source", "https://example.com/other", after.get("lib").source);
            check.same("replaced forgotten", null, after.get("old_mod"));
            check.same("Wave's own receipt, noted before it was stopped", "0.2.0", after.get("com.wave.xp3").version);
            String compiled = calls.substring(calls.indexOf("cmd package compile -m speed com.a.xp3"));
            check.ok("noted before compiling", compiled.substring(0, compiled.indexOf('\n', compiled.indexOf("receipts then")))
                .contains("com.a.xp3"));

            // Wave's own update ran detached; it finishes and starts Wave again.
            File result = box.file("wave/self-update");
            for (int i = 0; i < 100 && !result.isFile(); i++) Thread.sleep(50);
            ProcessShell later = new ProcessShell(box.su(), box.env());
            String said = later.run(Scripts.selfUpdateResult(), 5000).output;
            check.same("self update result", "Success", said.trim());
            check.ok("result read once", later.run(Scripts.selfUpdateResult(), 5000).output.isEmpty());
            check.ok("relaunched", box.calls().contains("am start -n com.wave.xp3/.MainActivity"));
            check.ok("copy removed", !new File(box.tmp, "wave-self-update.apk").exists());
            check.same("modules as the phone shows them", "[lib 2.0 PENDING_INSTALL, old_mod dev PENDING_REMOVAL]",
                Modules.parse(later.run(Scripts.listModules(), 5000).output).toString());
            later.close();
        }
    }

    private static Engine runOne(Sandbox box, FakePlatform platform, Plan.Package p) throws Exception {
        Plan plan = Plan.make(ask(Plan.Op.INSTALL, p.id), offer(p), phone(), null, "com.wave.xp3");
        ProcessShell shell = new ProcessShell(box.su(), box.env());
        Engine engine = new Engine(plan, shell, platform, Receipts.load(new File(box.root, "r.json")), null, null,
            "com.wave.xp3");
        engine.run();
        shell.close();
        return engine;
    }

    /** A module id too long for a shell word fails its step instead of ending the engine's thread. */
    private static void badIds(Check check) throws Exception {
        try (Sandbox box = new Sandbox()) {
            StringBuilder id = new StringBuilder("m");
            for (int i = 0; i < 80; i++) id.append('x');
            Plan plan = Plan.make(ask(Plan.Op.REMOVE, id.toString()), offer(),
                phone(new Plan.Installed(id.toString(), Plan.Kind.MODULE, "1", false)), null, "com.wave.xp3");
            FakePlatform platform = new FakePlatform(new File(box.root, "cache/downloads"));
            ProcessShell shell = new ProcessShell(box.su(), box.env());
            Engine e = new Engine(plan, shell, platform, Receipts.load(new File(box.root, "r.json")), null, "src",
                "com.wave.xp3");
            e.run();
            shell.close();
            check.ok("finished", e.finished());
            check.ok("the step failed: " + e.items(), !e.succeeded() && e.items().get(0).phase == Engine.Phase.FAILED);
            check.ok("nothing was run", !box.calls().contains("rm -rf"));
        }
    }

    // ------------------------------------------------------------------
    // Several downloads at once
    // ------------------------------------------------------------------

    /** Several app updates, a stand-in for Installer, and a log of what happened in order. */
    private static final class Several implements AutoCloseable, Engine.Apps {
        final Sandbox box = new Sandbox();
        final Files2 server = new Files2();
        final FakePlatform platform;
        final List<String> log = Collections.synchronizedList(new ArrayList<String>());
        final Map<String, Plan.Package> offered = new LinkedHashMap<>();
        final Map<String, Plan.Installed> phone = new LinkedHashMap<>();
        final List<Plan.Request> asked = new ArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger installing = new java.util.concurrent.atomic.AtomicInteger();
        volatile boolean overlapped;
        Engine engine;

        Several(int apps) throws Exception {
            platform = new FakePlatform(new File(box.root, "cache/downloads"));
            for (int i = 1; i <= apps; i++) {
                String id = "com.p" + i + ".xp3";
                offered.put(id, serve(server, id, Plan.Kind.APK, "2", apk(id, "2", 2)));
                phone.put(id, new Plan.Installed(id, Plan.Kind.APK, "1", false));
                asked.add(new Plan.Request(Plan.Op.INSTALL, id));
            }
        }

        /** "com.p3.xp3-2.apk" and "com.p3.xp3" are both "p3". */
        static String shortName(String name) {
            return name.split("\\.")[1];
        }

        Engine make(Engine.Listener listener) throws Exception {
            engine = new Engine(Plan.make(asked, offered, phone, null, "com.wave.xp3"),
                new ProcessShell(Arrays.asList(new File(box.root, "no-su").getPath()), null), platform,
                Receipts.load(new File(box.root, "r.json")), listener, "src", "com.wave.xp3").apps(this);
            return engine;
        }

        String phases() {
            StringBuilder s = new StringBuilder();
            for (Engine.Item i : engine.items()) s.append(s.length() > 0 ? " " : "").append(i.phase);
            return s.toString();
        }

        List<String> logged(String verb) {
            List<String> out = new ArrayList<>();
            synchronized (log) {
                for (String line : log) if (line.startsWith(verb)) out.add(line.substring(verb.length() + 1));
            }
            return out;
        }

        @Override
        public com.wave.xp3.core.root.PmResult install(File apk, String pkg, boolean self) {
            if (installing.incrementAndGet() > 1) overlapped = true;
            for (Engine.Item i : engine.items()) if (i.phase == Engine.Phase.DOWNLOADING) overlapped = true;
            log.add("install " + shortName(pkg) + (apk.isFile() ? "" : " without a file"));
            installing.decrementAndGet();
            return com.wave.xp3.core.root.PmResult.success();
        }

        @Override
        public com.wave.xp3.core.root.PmResult uninstall(String pkg) {
            log.add("remove " + shortName(pkg));
            phone.remove(pkg);
            return com.wave.xp3.core.root.PmResult.success();
        }

        @Override
        public void close() throws Exception {
            server.close();
            box.close();
        }
    }

    private static void await(java.util.concurrent.CountDownLatch latch) {
        try {
            latch.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void parallel(Check check) throws Exception {
        try (Several s = new Several(5)) {
            // The first three requests are answered only once all three are here, and in the opposite order.
            final java.util.concurrent.CountDownLatch three = new java.util.concurrent.CountDownLatch(3);
            final java.util.concurrent.CountDownLatch[] answered = {new java.util.concurrent.CountDownLatch(1),
                new java.util.concurrent.CountDownLatch(1)};
            final boolean[] together = {false};
            final int[] most = {0};
            final List<String> said = Collections.synchronizedList(new ArrayList<String>());
            s.server.onRequest = name -> {
                String p = Several.shortName(name);
                s.log.add("get " + p);
                three.countDown();
                await(three);
                if (three.getCount() == 0) together[0] = true;
                if (p.equals("p1")) await(answered[0]);
            };
            s.make(engine -> {
                int now = 0;
                for (Engine.Item i : engine.items()) {
                    if (i.phase == Engine.Phase.DOWNLOADING) now++;
                    if (i.phase == Engine.Phase.WAITING && "Downloaded".equals(i.message)) {
                        said.add(i.step.id);
                        // p1's download ends after every other: the installs still start with it.
                        if (i.step.id.contains("p5")) answered[0].countDown();
                    }
                }
                most[0] = Math.max(most[0], now);
            }).run();
            check.ok("all done: " + s.engine.items(), s.engine.succeeded());
            check.ok("three requests were open together", together[0]);
            check.same("three at a time at most", 3, most[0]);
            check.same("each fetched once", 5, s.logged("get").size());
            check.same("installed in the plan's order", "[p1, p2, p3, p4, p5]", s.logged("install").toString());
            check.same("after every download", "[install p1, install p2, install p3, install p4, install p5]",
                s.log.subList(5, 10).toString());
            check.ok("one install at a time, none during a download", !s.overlapped);
            check.ok("a finished download says it waits", said.contains("com.p5.xp3"));
            check.same("no message left over", null, s.engine.items().get(4).message);
            check.ok("nothing left", s.platform.downloads.listFiles().length == 0);
        }

        // Android emptied the cache between the downloads and an install: fetched again in its turn.
        try (Several s = new Several(3)) {
            s.server.onRequest = name -> s.log.add("get " + Several.shortName(name));
            s.make(engine -> {
                if (engine.items().get(0).phase != Engine.Phase.INSTALLING) return;
                for (File f : s.platform.downloads.listFiles()) if (f.getName().contains("p2")) f.delete();
            }).run();
            check.ok("done all the same: " + s.engine.items(), s.engine.succeeded());
            check.same("in order, with its file", "[p1, p2, p3]", s.logged("install").toString());
            check.same("only that one again", 4, s.logged("get").size());
        }
    }

    private static void parallelFailures(Check check) throws Exception {
        // p3 fails while p4 downloads: p1 and p2 install, p4 is cancelled and p5, p6 never asked for.
        try (Several s = new Several(6)) {
            s.server.files.put("com.p3.xp3-2.apk", apk("com.p3.xp3", "2", 9));
            // Big enough to still be arriving when p3 fails.
            byte[] big = bytes(3000000, 4);
            s.offered.put("com.p4.xp3", serve(s.server, "com.p4.xp3", Plan.Kind.APK, "2", big));
            final java.util.concurrent.CountDownLatch failed = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch fourth = new java.util.concurrent.CountDownLatch(1);
            s.server.onRequest = name -> {
                String p = Several.shortName(name);
                s.log.add("get " + p);
                if (p.equals("p3")) await(fourth);
                if (p.equals("p4")) {
                    fourth.countDown();
                    await(failed);
                }
                // Holds a thread of the pool, so p5 is still waiting for one.
                if (p.equals("p2")) await(failed);
            };
            s.make(engine -> {
                if (engine.items().get(2).phase == Engine.Phase.FAILED) failed.countDown();
            }).run();
            check.same("before it installed, after it skipped", "DONE DONE FAILED SKIPPED SKIPPED SKIPPED", s.phases());
            check.same("only those installed", "[p1, p2]", s.logged("install").toString());
            check.ok("it says why", s.engine.items().get(2).message.contains("checksum is different"));
            for (int i = 3; i < 6; i++) {
                check.same("the skipped say why", "Wave skipped this change because com.p3.xp3 failed.",
                    s.engine.items().get(i).message);
                check.same("no percent left", -1, s.engine.items().get(i).percent);
            }
            check.ok("nothing after it is fetched: " + s.logged("get"), !s.logged("get").contains("p5") && !s.logged("get").contains("p6"));
            check.same("no receipt for them", 2, Receipts.load(new File(s.box.root, "r.json")).all().size());
            check.ok("nothing left", s.platform.downloads.listFiles().length == 0);
        }

        // Two fail, the later one first: both say so, and nothing from the first on installs.
        try (Several s = new Several(4)) {
            s.server.files.remove("com.p2.xp3-2.apk");
            s.server.files.remove("com.p3.xp3-2.apk");
            final java.util.concurrent.CountDownLatch third = new java.util.concurrent.CountDownLatch(1);
            s.server.onRequest = name -> {
                if (name.contains("p2")) await(third);
            };
            s.make(engine -> {
                if (engine.items().get(2).phase == Engine.Phase.FAILED) third.countDown();
            }).run();
            check.same("both failed", "DONE FAILED FAILED SKIPPED", s.phases());
            check.same("only the first installed", "[p1]", s.logged("install").toString());
        }

        // Stopped with one downloaded and two on their way: none installs, and stopping isn't a failure.
        try (Several s = new Several(4)) {
            final java.util.concurrent.CountDownLatch stopped = new java.util.concurrent.CountDownLatch(1);
            s.server.onRequest = name -> {
                if (!name.contains("p1")) await(stopped);
            };
            s.make(engine -> {
                if ("Downloaded".equals(engine.items().get(0).message)) {
                    engine.stop();
                    stopped.countDown();
                }
            }).run();
            check.same("nothing done", "SKIPPED SKIPPED SKIPPED SKIPPED", s.phases());
            check.same("nothing installed", "[]", s.logged("install").toString());
            for (Engine.Item i : s.engine.items()) check.same("says stopped", "Stopped.", i.message);
            check.ok("not a success", s.engine.finished() && !s.engine.succeeded());
            check.ok("nothing left", s.platform.downloads.listFiles().length == 0);
        }
    }

    private static void parallelSpace(Check check) throws Exception {
        // Room to download and install two of these together, not three.
        try (Several s = new Several(5)) {
            final long[] free = {0};
            for (Plan.Package p : s.offered.values()) free[0] = Math.max(free[0], p.size * 6);
            free[0] += 4L * 1024 * 1024;
            s.platform.space = () -> free[0];
            s.server.onRequest = name -> s.log.add("get " + Several.shortName(name));
            s.make(null).run();
            check.ok("all done: " + s.engine.items(), s.engine.succeeded());
            List<String> rounds = new ArrayList<>();
            for (int[] r : new int[][] {{0, 2}, {4, 6}}) {
                List<String> gets = new ArrayList<>(s.log.subList(r[0], r[1]));
                Collections.sort(gets);
                rounds.addAll(gets);
            }
            check.same("two by two", "[get p1, get p2, get p3, get p4]", rounds.toString());
            check.same("each round installs before the next", "[install p1, install p2, install p3, install p4, get p5, install p5]",
                Arrays.asList(s.log.get(2), s.log.get(3), s.log.get(6), s.log.get(7), s.log.get(8), s.log.get(9)).toString());
        }
        // Hardly any: one at a time, as many as there are, and Download's own check has the last word.
        try (Several s = new Several(3)) {
            s.platform.space = () -> 1L;
            s.server.onRequest = name -> s.log.add("get " + Several.shortName(name));
            s.make(null).run();
            check.same("in turn", "[get p1, install p1, get p2, install p2, get p3, install p3]", s.log.toString());
        }
        // A removal that makes room comes before the download that needs it.
        try (Several s = new Several(2)) {
            s.phone.put("com.old.xp3", new Plan.Installed("com.old.xp3", Plan.Kind.APK, "1", false));
            s.asked.add(0, new Plan.Request(Plan.Op.REMOVE, "com.old.xp3"));
            s.server.onRequest = name -> s.log.add("get " + Several.shortName(name));
            s.make(null).run();
            check.same("removed first", "remove old", s.log.get(0));
            check.same("then installed", "[p1, p2]", s.logged("install").toString());
        }
    }

    /** Apps through a stand-in for Installer, and no `su` at all. */
    private static void noRoot(Check check) throws Exception {
        try (Sandbox box = new Sandbox(); Files2 server = new Files2()) {
            FakePlatform platform = new FakePlatform(new File(box.root, "cache/downloads"));
            Plan.Package a = serve(server, "com.a.xp3", Plan.Kind.APK, "1", apk("com.a.xp3", "1", 1));
            Plan.Package b = pkg("com.b.xp3", Plan.Kind.APK, "1");
            Plan plan = Plan.make(ask(Plan.Op.REMOVE, "com.b.xp3", Plan.Op.INSTALL, "com.a.xp3"), offer(a, b),
                phone(new Plan.Installed("com.b.xp3", Plan.Kind.APK, "1", false)), null, "com.wave.xp3");
            final List<String> did = new ArrayList<>();
            ProcessShell none = new ProcessShell(Arrays.asList(new File(box.root, "no-su").getPath()), null);
            File receiptsFile = new File(box.root, "r.json");
            Engine e = new Engine(plan, none, platform, Receipts.load(receiptsFile), null, "src", "com.wave.xp3")
                .apps(new Engine.Apps() {
                    @Override
                    public com.wave.xp3.core.root.PmResult install(File apk, String pkg, boolean self) {
                        did.add("install " + pkg + " " + apk.isFile() + " " + self);
                        return com.wave.xp3.core.root.PmResult.success();
                    }

                    @Override
                    public com.wave.xp3.core.root.PmResult uninstall(String pkg) {
                        did.add("uninstall " + pkg);
                        return com.wave.xp3.core.root.PmResult.success();
                    }
                });
            e.run();
            check.ok("done: " + e.items(), e.succeeded());
            check.same("through the stand-in", "[uninstall com.b.xp3, install com.a.xp3 true false]", did.toString());
            check.same("receipt", "1", Receipts.load(receiptsFile).get("com.a.xp3").version);
            check.ok("nothing left", platform.downloads.listFiles().length == 0);

            Plan.Package m = serve(server, "mod_a", Plan.Kind.MODULE, "1.0",
                Files.readAllBytes(moduleZip(box.root, "mod_a", "1.0").toPath()));
            Engine e2 = new Engine(Plan.make(ask(Plan.Op.INSTALL, "mod_a"), offer(m), phone(), null, "com.wave.xp3"),
                none, platform, Receipts.load(receiptsFile), null, null, "com.wave.xp3")
                .apps(new Engine.Apps() {
                    @Override
                    public com.wave.xp3.core.root.PmResult install(File apk, String pkg, boolean self) {
                        return com.wave.xp3.core.root.PmResult.failure("X", "Refused.");
                    }

                    @Override
                    public com.wave.xp3.core.root.PmResult uninstall(String pkg) {
                        return com.wave.xp3.core.root.PmResult.failure("X", "Refused.");
                    }
                });
            e2.run();
            check.ok("modules still need root", e2.items().get(0).phase == Engine.Phase.FAILED
                && e2.items().get(0).message.contains("root access"));
        }
    }

    private static void failures(Check check) throws Exception {
        try (Sandbox box = new Sandbox(); Files2 server = new Files2()) {
            FakePlatform platform = new FakePlatform(new File(box.root, "cache/downloads"));

            Plan.Package wrongHash = serve(server, "com.h.xp3", Plan.Kind.APK, "1", apk("com.h.xp3", "1", 1));
            server.files.put("com.h.xp3-1.apk", apk("com.h.xp3", "1", 9));
            Engine e = runOne(box, platform, wrongHash);
            check.same("wrong hash fails", Engine.Phase.FAILED, e.items().get(0).phase);
            check.ok("wrong hash says so", e.items().get(0).message.contains("checksum is different"));

            Plan.Package wrongName = serve(server, "com.n.xp3", Plan.Kind.APK, "1", apk("com.other.xp3", "1", 1));
            e = runOne(box, platform, wrongName);
            check.same("wrong package", "The download is app com.other.xp3. Wave expected app com.n.xp3.", e.items().get(0).message);

            Plan.Package cut = serve(server, "com.c.xp3", Plan.Kind.APK, "1", bytes(200000, 3));
            server.cut.put("com.c.xp3-1.apk", 5000);
            server.failAfterCut = true;
            e = runOne(box, platform, cut);
            check.same("network lost fails", Engine.Phase.FAILED, e.items().get(0).phase);
            check.ok("network lost says so", e.items().get(0).message.contains("503"));
            server.failAfterCut = false;
            server.failWith = 0;

            Plan.Package full = serve(server, "com.f.xp3", Plan.Kind.APK, "1", apk("com.f.xp3", "1", 1));
            box.flag("pm-fail", "INSTALL_FAILED_INSUFFICIENT_STORAGE");
            e = runOne(box, platform, full);
            check.same("no space", "Not enough space.", e.items().get(0).message);
            new File(box.root, "pm-fail").delete();

            platform.phoneCodes.put("com.k.xp3", new long[] {1});
            platform.otherKey = true;
            Plan.Package key = serve(server, "com.k.xp3", Plan.Kind.APK, "1", apk("com.k.xp3", "1", 2));
            e = runOne(box, platform, key);
            check.same("other key", "The installed app has a different signing key.", e.items().get(0).message);
            platform.otherKey = false;

            File zip = moduleZip(box.root, "mod_a", "1.0");
            Plan.Package wrongModule = serve(server, "mod_b", Plan.Kind.MODULE, "1.0", Files.readAllBytes(zip.toPath()));
            e = runOne(box, platform, wrongModule);
            check.same("wrong module", "The download is module mod_a. Wave expected module mod_b.", e.items().get(0).message);

            check.ok("nothing installed by failures", !box.calls().contains("pm install")
                || box.calls().split("pm install").length == 2);
            check.ok("nothing left behind", platform.downloads.listFiles().length == 0);
            check.ok("no module installed", !box.file("modules_update").exists());

            box.flag("no-magisk");
            Plan.Package mod = serve(server, "mod_a", Plan.Kind.MODULE, "1.0", Files.readAllBytes(zip.toPath()));
            e = runOne(box, platform, mod);
            check.ok("no magisk", e.items().get(0).message.contains("Magisk isn't installed"));
            new File(box.root, "no-magisk").delete();

            // Two steps; the first fails, the second is not attempted.
            Plan.Package dep = serve(server, "mod_dep", Plan.Kind.MODULE, "1.0", "not a zip".getBytes("UTF-8"));
            Plan.Package user = serve(server, "com.u.xp3", Plan.Kind.APK, "1", apk("com.u.xp3", "1", 1));
            user.depends.add(new Plan.Dep("mod_dep", null));
            Plan plan = Plan.make(ask(Plan.Op.INSTALL, "com.u.xp3"), offer(dep, user), phone(), null, "com.wave.xp3");
            ProcessShell shell = new ProcessShell(box.su(), box.env());
            e = new Engine(plan, shell, platform, Receipts.load(new File(box.root, "r.json")), null, null,
                "com.wave.xp3");
            e.run();
            check.same("first fails", Engine.Phase.FAILED, e.items().get(0).phase);
            check.same("rest skipped", Engine.Phase.SKIPPED, e.items().get(1).phase);
            check.ok("skip says why", e.items().get(1).message.contains("mod_dep failed"));

            Engine stopped = new Engine(plan, shell, platform, Receipts.load(new File(box.root, "r.json")), null,
                null, "com.wave.xp3");
            stopped.stop();
            stopped.run();
            check.ok("stopped", stopped.items().get(1).phase == Engine.Phase.SKIPPED
                && "Stopped.".equals(stopped.items().get(1).message));
            shell.close();

            // Wave's own update can't start: its receipt goes back to what it was.
            Receipts selfReceipts = Receipts.load(new File(box.root, "self.json"));
            selfReceipts.record(new Receipts.Receipt("com.wave.xp3", Plan.Kind.APK, "0.1.0", "old", null, 1));
            Plan.Package me = serve(server, "com.wave.xp3", Plan.Kind.APK, "0.9", apk("com.wave.xp3", "0.9", 9));
            box.tmp.delete();
            Sandbox.write(box.tmp, "not a folder");
            ProcessShell selfShell = new ProcessShell(box.su(), box.env());
            Engine self = new Engine(Plan.make(ask(Plan.Op.INSTALL, "com.wave.xp3"), offer(me),
                phone(new Plan.Installed("com.wave.xp3", Plan.Kind.APK, "0.1.0", false)), null, "com.wave.xp3"),
                selfShell, platform, selfReceipts, null, "new", "com.wave.xp3");
            self.run();
            selfShell.close();
            check.same("self update fails", Engine.Phase.FAILED, self.items().get(0).phase);
            check.ok("not updating", !self.selfUpdating());
            check.same("receipt put back", "0.1.0", Receipts.load(new File(box.root, "self.json")).get("com.wave.xp3").version);
            box.tmp.delete();
            box.tmp.mkdirs();

            // The receipts can't be written: the install still counts.
            File locked = new File(box.root, "locked");
            locked.mkdirs();
            Receipts lockedReceipts = Receipts.load(new File(locked, "r.json"));
            locked.setWritable(false);
            Plan.Package ok = serve(server, "com.ok.xp3", Plan.Kind.APK, "1", apk("com.ok.xp3", "1", 1));
            ProcessShell okShell = new ProcessShell(box.su(), box.env());
            Engine noted = new Engine(Plan.make(ask(Plan.Op.INSTALL, "com.ok.xp3"), offer(ok), phone(), null,
                "com.wave.xp3"), okShell, platform, lockedReceipts, null, null, "com.wave.xp3");
            noted.run();
            okShell.close();
            locked.setWritable(true);
            check.same("installed though not noted", Engine.Phase.DONE, noted.items().get(0).phase);
            check.ok("says it couldn't record it", noted.items().get(0).message.contains("couldn't record"));

            box.flag("deny");
            e = runOne(box, platform, user.depends.isEmpty() ? user : full);
            check.same("no root fails", Engine.Phase.FAILED, e.items().get(0).phase);
            check.ok("no root says what to do", e.items().get(0).message.contains("Magisk"));
            check.same("no receipts from failures", 0, Receipts.load(new File(box.root, "r.json")).all().size());
        }
    }
}
