package com.meta.app;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.meta.app.core.CodeCompiler;
import com.meta.app.core.DexTransformer;
import com.meta.app.core.MetaEngine;
import com.meta.app.core.PluginArchive;
import com.meta.app.core.PluginContract;
import com.meta.app.core.SecurityReview;
import com.meta.app.core.SharePackage;
import com.meta.app.core.Workspace;
import com.meta.app.ui.HostActivity;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Device regressions for review issues #1/#2/#3. All three drive the REAL
 * HostActivity: the host is brought up with `am start`, every interaction
 * goes through the main thread, and mounting is verified by the plugin UI
 * actually appearing in the container (a marker TextView), not by polling
 * prefs alone. Each run uses fresh per-run ids so stale state from an
 * earlier crashed run can never make an assertion pass by accident.
 */
@RunWith(AndroidJUnit4.class)
public class ArchiveIssuesDeviceTest {

    // ---------- fixture plumbing ----------

    private static final String FIXTURE_SRC_TEMPLATE = ""
        + "package com.meta.plugin;\n"
        + "import android.content.Context;\n"
        + "import android.view.ViewGroup;\n"
        + "import android.widget.TextView;\n"
        + "import com.meta.app.core.PluginContract;\n"
        + "import com.meta.app.bridge.ApiBridge;\n"
        + "public class DynamicPlugin implements PluginContract {\n"
        + "    public String getTitle() { return \"T:%MARKER%\"; }\n"
        + "    public void onCreate(Context c, ViewGroup container, ApiBridge bridge) {\n"
        + "        TextView tv = new TextView(c);\n"
        + "        tv.setText(\"%MARKER%\");\n"
        + "        container.addView(tv);\n"
        + "        try {\n"
        + "            java.io.FileOutputStream out = new java.io.FileOutputStream(\n"
        + "                new java.io.File(c.getFilesDir(), \"%COUNTER%\"), true);\n"
        + "            out.write((System.currentTimeMillis() + \"\\n\").getBytes(\"UTF-8\"));\n"
        + "            out.close();\n"
        + "        } catch (Exception ignored) {}\n"
        + "%TAIL%"
        + "    }\n"
        + "    public void onDestroy() {}\n"
        + "}\n";

    /**
     * A mounting plugin that records every real onCreate in a counter file -
     * the test reads it to prove actual (re-)mounts happened instead of
     * relying on the marker alone (review round 4).
     */
    private static String okSrc(String marker, String counterFile) {
        return FIXTURE_SRC_TEMPLATE
            .replace("%MARKER%", marker)
            .replace("%COUNTER%", counterFile)
            .replace("%TAIL%", "");
    }

    /** A plugin that renders its marker, counts, then throws: loads but never mounts. */
    private static String boomSrc(String marker, String counterFile) {
        return FIXTURE_SRC_TEMPLATE
            .replace("%MARKER%", marker)
            .replace("%COUNTER%", counterFile)
            .replace("%TAIL%",
                "        throw new RuntimeException(\"fixture boom: " + marker + "\");\n");
    }

    /**
     * Line count of a fixture counter file (0 when absent). The plugin runs
     * under a lineage-scoped context, so its getFilesDir() resolves to
     * files/plugin_data/&lt;lineage&gt;/ - the counter lands there, not in the
     * host's filesDir root.
     */
    private static int counterValue(Context context, String lineage, String counterFile)
        throws Exception {
        File counter = new File(
            new File(context.getFilesDir(), "plugin_data/" + lineage), counterFile);
        if (!counter.isFile()) {
            return 0;
        }
        int lines = 0;
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.FileReader(counter))) {
            while (reader.readLine() != null) {
                lines++;
            }
        }
        return lines;
    }

    /** Deletes a fixture counter file under the lineage-scoped data dir. */
    private static void deleteCounter(Context context, String lineage, String counterFile) {
        new File(new File(context.getFilesDir(), "plugin_data/" + lineage), counterFile)
            .delete();
    }

    /**
     * A plugin that leaves a trace in its CONSTRUCTOR and in getTitle() -
     * both run inside PluginLoader.loadPlugin, before any UI attach. The
     * trace lands in java.io.tmpdir, which the plugin can reach without a
     * Context.
     */
    private static String ctorProbeSrc(String marker, String counterFile) {
        return ""
            + "package com.meta.plugin;\n"
            + "import android.content.Context;\n"
            + "import android.view.ViewGroup;\n"
            + "import android.widget.TextView;\n"
            + "import com.meta.app.core.PluginContract;\n"
            + "import com.meta.app.bridge.ApiBridge;\n"
            + "public class DynamicPlugin implements PluginContract {\n"
            + "    private static void touch(String where) {\n"
            + "        try {\n"
            + "            java.io.File dir = new java.io.File(\n"
            + "                System.getProperty(\"java.io.tmpdir\"));\n"
            + "            java.io.FileOutputStream out = new java.io.FileOutputStream(\n"
            + "                new java.io.File(dir, \"" + counterFile + "\"), true);\n"
            + "            out.write((where + \"\\n\").getBytes(\"UTF-8\"));\n"
            + "            out.close();\n"
            + "        } catch (Exception ignored) {}\n"
            + "    }\n"
            + "    public DynamicPlugin() { touch(\"constructor\"); }\n"
            + "    public String getTitle() { touch(\"getTitle\"); return \"T:" + marker + "\"; }\n"
            + "    public void onCreate(Context c, ViewGroup container, ApiBridge bridge) {\n"
            + "        TextView tv = new TextView(c);\n"
            + "        tv.setText(\"" + marker + "\");\n"
            + "        container.addView(tv);\n"
            + "    }\n"
            + "    public void onDestroy() {}\n"
            + "}\n";
    }

    /** How often the constructor-probe fixture has been instantiated. */
    private static int probeTouches(String counterFile) throws Exception {
        File counter = new File(System.getProperty("java.io.tmpdir"), counterFile);
        if (!counter.isFile()) {
            return 0;
        }
        int lines = 0;
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.FileReader(counter))) {
            while (reader.readLine() != null) {
                lines++;
            }
        }
        return lines;
    }

    /** Writes the plugin source into a lineage workspace (no compile). */
    private static void writeWorkspaceSource(Context context, String lineage, String source)
        throws Exception {
        Workspace workspace = Workspace.forLineage(context, lineage);
        File src = new File(workspace.getSrcDir(), "DynamicPlugin.java");
        src.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(src)) {
            out.write(source.getBytes("UTF-8"));
        }
    }

    /** Compiles source into the lineage workspace and dexes it under plugins/<id>/. */
    private static void buildDex(Context context, String pluginId, String lineage, String source)
        throws Exception {
        Workspace workspace = Workspace.forLineage(context, lineage);
        File src = new File(workspace.getSrcDir(), "DynamicPlugin.java");
        src.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(src)) {
            out.write(source.getBytes("UTF-8"));
        }
        CodeCompiler.CompileResult compile =
            new CodeCompiler(context).compileWorkspace(pluginId, workspace.getSrcDir());
        assertTrue("Fixture compile failed: " + compile.errorMessage, compile.success);
        DexTransformer.TransformResult transform =
            new DexTransformer(context).transform(pluginId, compile.classesDir);
        assertTrue("Fixture dex transform failed: " + transform.errorMessage,
            transform.success);
    }

    private static String runSuffix() {
        return Long.toString(System.currentTimeMillis() % 1_000_000L);
    }

    // ---------- active-state prefs (names mirror MetaEngine's) ----------

    private static SharedPreferences activePrefs(Context context) {
        return context.getSharedPreferences("meta_active_plugin", Context.MODE_PRIVATE);
    }

    private static void setActive(Context context, String id, String title, String prompt,
                                  String lineage) {
        activePrefs(context).edit()
            .putString("active_plugin_id", id)
            .putString("active_plugin_title", title)
            .putString("active_plugin_prompt", prompt)
            .putString("active_plugin_lineage", lineage)
            .commit();
    }

    private static void seedFeedback(Context context, String... items) {
        activePrefs(context).edit()
            .putString("active_plugin_feedback", new Gson().toJson(Arrays.asList(items)))
            .commit();
    }

    private static List<String> readFeedback(Context context) {
        String json = activePrefs(context).getString("active_plugin_feedback", null);
        return json == null ? java.util.Collections.<String>emptyList()
            : new Gson().fromJson(json, new TypeToken<List<String>>() {}.getType());
    }

    // ---------- main-thread-safe host helpers (ONE waiting mechanism) ----------

    /**
     * Runs the action on the main thread and waits for it. All monitor
     * queries and UI reads go through here - getActivitiesInStage must be
     * called from the main thread (review round 3).
     */
    private static void onMain(Runnable action) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final Throwable[] failure = new Throwable[1];
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                action.run();
            } catch (Throwable t) {
                failure[0] = t;
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(10, TimeUnit.SECONDS)) {
            throw new AssertionError("Main-thread action timed out");
        }
        if (failure[0] != null) {
            throw new AssertionError("Main-thread action failed", failure[0]);
        }
    }

    /** The resumed HostActivity, queried ON THE MAIN THREAD; null when absent. */
    private static HostActivity resumedHost() throws Exception {
        final AtomicReference<HostActivity> result = new AtomicReference<>();
        onMain(() -> {
            Collection<Activity> activities = ActivityLifecycleMonitorRegistry
                .getInstance()
                .getActivitiesInStage(Stage.RESUMED);
            for (Activity activity : activities) {
                if (activity instanceof HostActivity) {
                    result.set((HostActivity) activity);
                    return;
                }
            }
        });
        return result.get();
    }

    private static HostActivity waitForHost(String what) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            HostActivity host = resumedHost();
            if (host != null) {
                return host;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Host activity never resumed: " + what);
    }

    private static void startHost() {
        InstrumentationRegistry.getInstrumentation().getUiAutomation()
            .executeShellCommand("am start -n com.meta.app/.ui.HostActivity");
    }

    /**
     * Brings the host up, finishing any already-resumed instance first so
     * onCreate (and thus the restore of the test's seeded active state)
     * really runs. The am start of a singleTask activity that is already
     * alive would only deliver onNewIntent and skip the restore entirely.
     * FAILS when the old instance does not actually exit (review round 4).
     */
    private static HostActivity bringUpHost() throws Exception {
        HostActivity existing = resumedHost();
        if (existing != null) {
            onMain(existing::finish);
            long deadline = System.currentTimeMillis() + 20_000;
            while (System.currentTimeMillis() < deadline) {
                if (resumedHost() == null) {
                    break;
                }
                Thread.sleep(250);
            }
            if (resumedHost() != null) {
                throw new AssertionError("Old host instance did not exit after finish()");
            }
        }
        startHost();
        return waitForHost("after am start");
    }

    /**
     * Activity cold-start equivalent: finishes the host and FAILS when the
     * old instance does not exit or the relaunch yields the SAME instance
     * (review round 4: previously any resumed instance satisfied the wait).
     */
    private static HostActivity relaunchHost(HostActivity old) throws Exception {
        onMain(old::finish);
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            HostActivity current = resumedHost();
            if (current == null || current != old) {
                break;
            }
            Thread.sleep(250);
        }
        if (resumedHost() == old) {
            throw new AssertionError("Old host instance did not exit after finish()");
        }
        startHost();
        HostActivity fresh = waitForHost("relaunch after finish");
        if (fresh == old) {
            throw new AssertionError("Relaunch produced the SAME host instance");
        }
        return fresh;
    }

    /** The marker text of the plugin's root view currently in the container; null when none. */
    private static String containerMarker(HostActivity host) throws Exception {
        final String[] marker = new String[1];
        onMain(() -> {
            ViewGroup container = host.getPluginContainer();
            if (container.getChildCount() == 1
                    && container.getChildAt(0) instanceof TextView) {
                marker[0] = ((TextView) container.getChildAt(0)).getText().toString();
            }
        });
        return marker[0];
    }

    /** Waits until the plugin UI really shows the expected marker (a real mount). */
    private static void waitForMarker(HostActivity host, String expected, long timeoutMs)
        throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        String last = null;
        while (System.currentTimeMillis() < deadline) {
            last = containerMarker(host);
            if (expected.equals(last)) {
                return;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Plugin UI never mounted marker '" + expected
            + "', last=" + last);
    }

    private interface BoolCheck {
        boolean check() throws Exception;
    }

    private static void waitFor(BoolCheck check, long timeoutMs, String what) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (check.check()) {
                return;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    /** Whether a thread is currently blocked inside PluginArchive.addFront. */
    private static boolean blockedInAddFront(Thread thread) {
        for (StackTraceElement el : thread.getStackTrace()) {
            if (el.getClassName().contains("PluginArchive")
                    && "addFront".equals(el.getMethodName())) {
                return true;
            }
        }
        return false;
    }

    private static void cleanup(Context context, String... ids) {
        MetaEngine engine = new MetaEngine(context);
        for (String id : ids) {
            engine.deleteArchivedPlugin(id);
        }
        engine.destroy();
        setActive(context, "", "", "", "");
    }

    // ---------- issue #1: prevId + approval survive switch AND cold-start ----------

    @Test
    public void issue1_switchAndRestoreKeepPrevIdAndApproval() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        String suffix = runSuffix();
        String curId = "plugin_i1cur_" + suffix;
        String tgtId = "plugin_i1tgt_" + suffix;
        String prevId = "plugin_i1prev_" + suffix;
        String curLineage = "lineage_i1cur_" + suffix;
        String tgtLineage = "lineage_i1tgt_" + suffix;
        String prevLineage = "lineage_i1prev_" + suffix;
        String curMarker = "I1CUR" + suffix;
        String tgtMarker = "I1TGT" + suffix;
        // The previous VERSION must render a DIFFERENT marker than the current
        // version: only then can a rollback be told apart from a re-mount of
        // the same version (review round 4).
        String prevMarker = "I1PREV" + suffix;
        try {
            buildDex(context, curId, curLineage, okSrc(curMarker, "i1_cur_counter"));
            buildDex(context, tgtId, tgtLineage, okSrc(tgtMarker, "i1_tgt_counter"));
            buildDex(context, prevId, prevLineage, okSrc(prevMarker, "i1_prev_counter"));
            String hash = SecurityReview.collectSources(
                Workspace.forLineage(context, tgtLineage)).sha256;

            archive.addFront(tgtId, "I1Tgt", "p", System.currentTimeMillis(), tgtLineage,
                prevId, "approved:" + hash);
            // Models the import-time acknowledgement: the entry passed the
            // trust notice before it became runnable (issue #4 gate).
            archive.setTrusted(tgtId, true);
            archive.addFront(curId, "I1Cur", "p", System.currentTimeMillis(), curLineage);
            setActive(context, curId, "I1Cur", "p", curLineage);
            PluginArchive.Entry target = archive.find(tgtId);
            assertNotNull(target);

            HostActivity host = bringUpHost();
            // The restore of the current app really mounts its UI.
            waitForMarker(host, curMarker, 60_000);

            // SWITCH through the real host path (on the main thread).
            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(target));
            waitForMarker(host, tgtMarker, 60_000);
            waitFor(() -> counterValue(context, tgtLineage, "i1_tgt_counter") >= 1,
                15_000, "target version really mounted (counter)");
            waitFor(() -> tgtId.equals(
                    activePrefs(context).getString("active_plugin_id", "")),
                15_000, "persisted active becomes " + tgtId);

            PluginArchive.Entry afterSwitch = archive.find(tgtId);
            assertNotNull(afterSwitch);
            assertEquals("prevId must survive the post-mount re-front",
                prevId, afterSwitch.prevId);
            assertEquals("approval must survive the post-mount re-front",
                "approved:" + hash, afterSwitch.securityStatus);
            assertTrue("Rollback dex must remain on disk",
                new File(context.getFilesDir(),
                    "plugins/" + prevId + "/dex/classes.dex").isFile());

            // COLD-START phase: relaunch the activity (strict: old instance
            // must exit, the new instance must differ); the restore path
            // re-fronts the entry again and must STILL keep both fields.
            // The entry is deliberately kept until these assertions pass.
            HostActivity relaunched = relaunchHost(host);
            waitForMarker(relaunched, tgtMarker, 60_000);
            waitFor(() -> counterValue(context, tgtLineage, "i1_tgt_counter") >= 2,
                15_000, "target really re-mounted after the relaunch");
            waitFor(() -> {
                PluginArchive.Entry e = archive.find(tgtId);
                return e != null && prevId.equals(e.prevId)
                    && ("approved:" + hash).equals(e.securityStatus);
            }, 15_000, "prevId/approval preserved after the relaunch restore");
            assertEquals("Active pointer after relaunch",
                tgtId, activePrefs(context).getString("active_plugin_id", ""));
            // The rollback dex must still be there AFTER the restart too
            // (review round 4: previously only checked before).
            assertTrue("Rollback dex must remain after the relaunch",
                new File(context.getFilesDir(),
                    "plugins/" + prevId + "/dex/classes.dex").isFile());
        } finally {
            cleanup(context, tgtId, prevId, curId);
            deleteCounter(context, curLineage, "i1_cur_counter");
            deleteCounter(context, tgtLineage, "i1_tgt_counter");
            deleteCounter(context, prevLineage, "i1_prev_counter");
        }
    }

    // ---------- issue #2b: rollback SUCCESS commits only after the mount ----------

    /**
     * The automatic rollback (current version fails to LOAD -> previous
     * version) with a WORKING previous version: the deferred archive commit
     * (drop the failed current, write the restored version as current,
     * keeping the security state) must apply after the mount succeeds - the
     * UI must show the DIFFERENT version marker of the previous version.
     */
    @Test
    public void issue2b_rollbackSuccessCommitsOnMount() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        String suffix = runSuffix();
        String curId = "plugin_i2bcur_" + suffix;
        String tgtId = "plugin_i2btgt_" + suffix;
        String prevId = "plugin_i2bprev_" + suffix;
        String curLineage = "lineage_i2bcur_" + suffix;
        String tgtLineage = "lineage_i2btgt_" + suffix;
        String prevLineage = "lineage_i2bprev_" + suffix;
        String curMarker = "I2BCUR" + suffix;
        String tgtMarker = "I2BTGT" + suffix;
        String prevMarker = "I2BPREV" + suffix;
        try {
            buildDex(context, curId, curLineage, okSrc(curMarker, "i2b_cur_counter"));
            buildDex(context, tgtId, tgtLineage, okSrc(tgtMarker, "i2b_tgt_counter"));
            buildDex(context, prevId, prevLineage, okSrc(prevMarker, "i2b_prev_counter"));
            String hash = SecurityReview.collectSources(
                Workspace.forLineage(context, tgtLineage)).sha256;
            String prevHash = SecurityReview.collectSources(
                Workspace.forLineage(context, prevLineage)).sha256;
            // The previous version carries its OWN review record: it passed
            // the review, it ran, and a newer build superseded it (so its
            // sources are gone and its hash can no longer be re-verified).
            new com.meta.app.core.VersionReviews(context)
                .put(prevId, "approved:" + prevHash, true, true);
            // Corrupt the CURRENT version: delete its dex so the switch
            // load-fails and rolls back to the previous version.
            File tgtDex = new File(context.getFilesDir(),
                "plugins/" + tgtId + "/dex/classes.dex");
            assertTrue("tgt dex must exist before corruption", tgtDex.isFile());
            assertTrue("tgt dex deletion failed", tgtDex.delete());

            archive.addFront(tgtId, "I2BTgt", "p", System.currentTimeMillis(), tgtLineage,
                prevId, "approved:" + hash);
            archive.setTrusted(tgtId, true);
            archive.addFront(curId, "I2BCur", "p", System.currentTimeMillis(), curLineage);
            setActive(context, curId, "I2BCur", "p", curLineage);
            PluginArchive.Entry tgtEntry = archive.find(tgtId);
            assertNotNull(tgtEntry);

            HostActivity host = bringUpHost();
            waitForMarker(host, curMarker, 60_000);

            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(tgtEntry));

            // The rollback must mount the PREVIOUS version (DIFFERENT marker
            // than the current version would have shown). It mounts under the
            // ENTRY's lineage (the rollback version inherits it), so the
            // counter lands in plugin_data/<tgtLineage>/.
            waitForMarker(host, prevMarker, 60_000);
            waitFor(() -> counterValue(context, tgtLineage, "i2b_prev_counter") >= 1,
                15_000, "previous version really mounted");

            // The deferred commit applied after the mount: the failed current
            // entry is dropped and the restored version is the entry now,
            // carrying NO further rollback pointer and ITS OWN review state.
            waitFor(() -> archive.find(tgtId) == null && archive.find(prevId) != null,
                15_000, "archive committed the rollback");
            PluginArchive.Entry prevEntry = archive.find(prevId);
            assertNotNull(prevEntry);
            org.junit.Assert.assertNull("Restored version carries no further pointer",
                prevEntry.prevId);
            // It was approved in the past for its OWN sources, which are gone:
            // the load is recorded as HISTORICAL, never as a re-verified
            // approval (issue #1 review round 9).
            assertEquals("Restored version is recorded as historically approved",
                "approved-historical", prevEntry.securityStatus);
            assertTrue("User trust acknowledgement must carry over", prevEntry.trusted);
            assertEquals("Active pointer must be the restored version",
                prevId, activePrefs(context).getString("active_plugin_id", ""));
        } finally {
            cleanup(context, tgtId, prevId, curId);
            new com.meta.app.core.VersionReviews(context).remove(prevId);
            deleteCounter(context, curLineage, "i2b_cur_counter");
            deleteCounter(context, tgtLineage, "i2b_tgt_counter");
            deleteCounter(context, tgtLineage, "i2b_prev_counter");
        }
    }

    // ---------- issue #2c: rollback whose OLD version also fails to mount ----------

    /**
     * The automatic rollback (current version fails to LOAD -> previous
     * version) must not touch the archive until the previous version really
     * MOUNTS. Here the previous version loads but throws in onCreate: the
     * archive must stay untouched - the failed current entry keeps its
     * prevId and the broken rollback version is NOT listed as the current
     * entry (issue #2 review round 4; previously the remove+rewrite ran
     * before the mount and survived the failure).
     */
    @Test
    public void issue2c_rollbackMountFailureKeepsArchive() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        String suffix = runSuffix();
        String curId = "plugin_i2ccur_" + suffix;
        String tgtId = "plugin_i2ctgt_" + suffix;
        String prevId = "plugin_i2cprev_" + suffix;
        String curLineage = "lineage_i2ccur_" + suffix;
        String tgtLineage = "lineage_i2ctgt_" + suffix;
        String prevLineage = "lineage_i2cprev_" + suffix;
        String curMarker = "I2CCUR" + suffix;
        String prevCounter = "i2c_prev_counter";
        try {
            buildDex(context, curId, curLineage, okSrc(curMarker, "i2c_cur_counter"));
            // tgt gets NO dex at all -> its load fails -> automatic rollback
            // to prevId, whose dex loads but throws in onCreate.
            buildDex(context, prevId, prevLineage,
                boomSrc("I2CPREV" + suffix, prevCounter));
            archive.addFront(tgtId, "I2CTgt", "p", System.currentTimeMillis(), tgtLineage,
                prevId);
            archive.addFront(curId, "I2CCur", "p", System.currentTimeMillis(), curLineage);
            setActive(context, curId, "I2CCur", "p", curLineage);
            PluginArchive.Entry tgtEntry = archive.find(tgtId);
            assertNotNull(tgtEntry);

            HostActivity host = bringUpHost();
            waitForMarker(host, curMarker, 60_000);

            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(tgtEntry));

            // The rollback version really mounted once and failed; the host
            // then re-mounts the pre-switch foreground (cur). The rollback
            // version mounts under the ENTRY's lineage (tgtLineage).
            waitFor(() -> counterValue(context, tgtLineage, prevCounter) >= 1,
                30_000, "rollback version really mounted (and failed)");
            waitForMarker(host, curMarker, 60_000);

            // The DEFERRED archive commit must not have happened.
            PluginArchive.Entry after = archive.find(tgtId);
            assertNotNull("Failed current entry must stay listed", after);
            assertEquals("prevId must survive the failed rollback", prevId, after.prevId);
            org.junit.Assert.assertNull("Rollback version must not become an entry",
                archive.find(prevId));
            assertEquals("Active pointer must stay on the pre-switch app",
                curId, activePrefs(context).getString("active_plugin_id", ""));
        } finally {
            cleanup(context, tgtId, prevId, curId);
            deleteCounter(context, curLineage, "i2c_cur_counter");
            deleteCounter(context, tgtLineage, prevCounter);
        }
    }

    // ---------- issue #2: failed mount rolls back to a WORKING previous app ----------

    @Test
    public void issue2_failedMountRollsBackAndKeepsFeedback() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        String suffix = runSuffix();
        String oldId = "plugin_i2old_" + suffix;
        String candId = "plugin_i2cand_" + suffix;
        String goodId = "plugin_i2good_" + suffix;
        String oldLineage = "lineage_i2old_" + suffix;
        String candLineage = "lineage_i2cand_" + suffix;
        String goodLineage = "lineage_i2good_" + suffix;
        String oldMarker = "I2OLD" + suffix;
        String candMarker = "I2CAND" + suffix;
        String goodMarker = "I2GOOD" + suffix;
        String seed = "seed-feedback-" + suffix;
        String oldCounter = "i2_old_counter";
        String candCounter = "i2_cand_counter";
        String goodCounter = "i2_good_counter";
        try {
            buildDex(context, oldId, oldLineage, okSrc(oldMarker, oldCounter));
            buildDex(context, candId, candLineage, boomSrc(candMarker, candCounter));
            buildDex(context, goodId, goodLineage, okSrc(goodMarker, goodCounter));
            archive.addFront(oldId, "I2Old", "p", System.currentTimeMillis(), oldLineage);
            archive.addFront(candId, "I2Cand", "p", System.currentTimeMillis(), candLineage);
            archive.addFront(goodId, "I2Good", "p", System.currentTimeMillis(), goodLineage);
            setActive(context, oldId, "I2Old", "p", oldLineage);
            seedFeedback(context, seed);
            PluginArchive.Entry candEntry = archive.find(candId);
            PluginArchive.Entry goodEntry = archive.find(goodId);
            assertNotNull(candEntry);
            assertNotNull(goodEntry);

            HostActivity host = bringUpHost();
            waitForMarker(host, oldMarker, 60_000);
            waitFor(() -> counterValue(context, oldLineage, oldCounter) == 1,
                15_000, "old app mounted exactly once at start");

            // Switch to the candidate that fails inside onCreate. The old
            // marker alone cannot prove the rollback (it was already on
            // screen); the COUNTERS can: the candidate must have really
            // executed onCreate (==1) and the old app must have been
            // re-created by the rollback (==2) (review round 4).
            final HostActivity firstHost = host;
            onMain(() -> firstHost.switchToArchived(candEntry));
            waitFor(() -> counterValue(context, candLineage, candCounter) == 1
                    && counterValue(context, oldLineage, oldCounter) == 2,
                30_000, "candidate failed AND old app re-mounted");
            waitForMarker(host, oldMarker, 60_000);

            // The failed candidate must NOT have been persisted as active.
            assertEquals("Active pointer must stay on the old app",
                oldId, activePrefs(context).getString("active_plugin_id", ""));
            // The old app's accumulated feedback must survive the failed switch.
            assertTrue("Feedback history must survive the failed switch",
                readFeedback(context).contains(seed));

            // Activity cold-start equivalent (strict: old instance exits, new
            // instance differs): the relaunch must still restore the ORIGINAL
            // app, not the failed candidate.
            HostActivity relaunched = relaunchHost(host);
            waitForMarker(relaunched, oldMarker, 60_000);
            waitFor(() -> counterValue(context, oldLineage, oldCounter) == 3,
                15_000, "original app re-mounted after the relaunch");

            // The host must not be stuck busy: another switch must work.
            final HostActivity secondHost = relaunched;
            onMain(() -> secondHost.switchToArchived(goodEntry));
            waitForMarker(relaunched, goodMarker, 60_000);
            waitFor(() -> counterValue(context, goodLineage, goodCounter) == 1,
                15_000, "second switch really mounted the good app");
        } finally {
            cleanup(context, candId, goodId, oldId);
            deleteCounter(context, oldLineage, oldCounter);
            deleteCounter(context, candLineage, candCounter);
            deleteCounter(context, goodLineage, goodCounter);
        }
    }

    // ---------- issue #3: parallel imports + concurrent host writes ----------

    @Test
    public void issue3_parallelImportsBothSurvive() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        String suffix = runSuffix();
        // Idempotency: drop residue from previous runs by THIS fixture's
        // unique naming only (never generic titles that could hit the user's
        // own archives - review round 5). The external harness deletes this
        // run's entries after read-back.
        MetaEngine cleaner = new MetaEngine(context);
        for (PluginArchive.Entry stale : archive.list()) {
            if (stale.id != null && (stale.id.startsWith("plugin_i3hostmark_")
                    || (stale.title != null && stale.title.startsWith("MetaApkTestImp")))) {
                cleaner.deleteArchivedPlugin(stale.id);
            }
        }
        cleaner.destroy();
        int before = archive.list().size();
        // Two gates: import A is released first and its write HOLDS the
        // archive lock; import B and the host writer are released only while
        // A holds it, so their write attempts provably arrive DURING the hold
        // (issue #3 review round 7).
        final CountDownLatch gateA = new CountDownLatch(1);
        final CountDownLatch gateB = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger failures = new AtomicInteger(0);
        // A Set collapses duplicates: size 2 proves two DISTINCT ids survived.
        final Set<String> importedIds =
            java.util.Collections.synchronizedSet(new HashSet<String>());
        final String markerId = "plugin_i3hostmark_" + System.currentTimeMillis();
        // Identifiable writes: each import carries its OWN run-unique title.
        final String titleA = "MetaApkTestImpA_" + suffix;
        final String titleB = "MetaApkTestImpB_" + suffix;
        java.util.function.Function<String, Runnable> importerFor = tag -> () -> {
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try (ZipOutputStream zip = new ZipOutputStream(bos)) {
                    zip.putNextEntry(new ZipEntry("meta.json"));
                    zip.write(("{\"version\":2,\"title\":\"MetaApkTestImp" + tag
                        + "_" + suffix + "\",\"prompt\":\"\"}").getBytes("UTF-8"));
                    zip.closeEntry();
                    zip.putNextEntry(new ZipEntry("workspace/src/DynamicPlugin.java"));
                    zip.write("class DynamicPlugin {}".getBytes("UTF-8"));
                    zip.closeEntry();
                }
                CountDownLatch gate = "A".equals(tag) ? gateA : gateB;
                if (!gate.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("gate timeout");
                }
                SharePackage.importInto(context, new ByteArrayInputStream(bos.toByteArray()),
                    new SharePackage.ImportCallback() {
                        @Override public void onImported(PluginArchive.Entry entry) {
                            importedIds.add(entry.id);
                            done.countDown();
                        }
                        @Override public void onError(String message) {
                            failures.incrementAndGet();
                            done.countDown();
                        }
                    });
            } catch (Exception e) {
                failures.incrementAndGet();
                done.countDown();
            }
        };
        Thread t1 = new Thread(importerFor.apply("A"), "import-A");
        Thread t2 = new Thread(importerFor.apply("B"), "import-B");
        // A concurrent "host" writer: released while import A holds the lock,
        // hammers the shared serialization point, then LEAVES a host-write
        // marker entry behind for the external harness.
        CountDownLatch writerDone = new CountDownLatch(1);
        AtomicInteger writerFailures = new AtomicInteger(0);
        final Thread writer = new Thread(() -> {
            try {
                if (!gateB.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("gate timeout");
                }
                PluginArchive w = new PluginArchive(context);
                for (int i = 0; i < 40; i++) {
                    w.addFront(markerId, "HostWriteMarker", "p",
                        System.currentTimeMillis(), "lineage_i3hostmark");
                }
            } catch (Exception e) {
                writerFailures.incrementAndGet();
            } finally {
                writerDone.countDown();
            }
        }, "host-writer");
        // Deterministic contention AT THE WRITE BOUNDARY: the probe runs
        // INSIDE the archive lock right before the real write, identifies the
        // write (the write that introduces a title belongs to that import; the
        // host thread by identity) and records thread -> role.
        final CountDownLatch holderInside = new CountDownLatch(1);
        final CountDownLatch releaseHolder = new CountDownLatch(1);
        final Set<String> observedRoles =
            java.util.Collections.synchronizedSet(new HashSet<String>());
        final java.util.Map<Thread, String> roles =
            new java.util.concurrent.ConcurrentHashMap<>();
        final java.util.concurrent.atomic.AtomicBoolean seenA =
            new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean seenB =
            new java.util.concurrent.atomic.AtomicBoolean();
        PluginArchive.lockProbe = (thread, entries) -> {
            String role;
            if (thread == writer) {
                role = "host";
            } else {
                boolean hasA = false;
                boolean hasB = false;
                for (PluginArchive.Entry e : entries) {
                    if (titleA.equals(e.title)) {
                        hasA = true;
                    } else if (titleB.equals(e.title)) {
                        hasB = true;
                    }
                }
                if (hasA && seenA.compareAndSet(false, true)) {
                    role = "importA";
                } else if (hasB && seenB.compareAndSet(false, true)) {
                    role = "importB";
                } else {
                    role = "other";
                }
            }
            if ("other".equals(role)) {
                return;
            }
            roles.put(thread, role);
            observedRoles.add(role);
            if ("importA".equals(role) && holderInside.getCount() > 0) {
                holderInside.countDown();
                try {
                    releaseHolder.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    // the hold just ends earlier
                }
            }
        };
        final Thread[] bThread = new Thread[1];
        try {
            try {
                t1.start();
                gateA.countDown();
                assertTrue("Import A never reached the archive write boundary",
                    holderInside.await(30, TimeUnit.SECONDS));
                // Import A's write holds the archive lock right now: release
                // import B and the host writer INTO the hold.
                t2.start();
                writer.start();
                gateB.countDown();
                boolean hostBlocked = false;
                boolean bBlocked = false;
                long deadline = System.currentTimeMillis() + 20_000;
                while (System.currentTimeMillis() < deadline && !(hostBlocked && bBlocked)) {
                    if (!hostBlocked && writer.getState() == Thread.State.BLOCKED
                            && blockedInAddFront(writer)) {
                        hostBlocked = true;
                    }
                    if (!bBlocked) {
                        for (Thread th : Thread.getAllStackTraces().keySet()) {
                            if ("ShareImport".equals(th.getName())
                                    && th.getState() == Thread.State.BLOCKED
                                    && blockedInAddFront(th)) {
                                bThread[0] = th;
                                bBlocked = true;
                                break;
                            }
                        }
                    }
                    if (!(hostBlocked && bBlocked)) {
                        Thread.sleep(100);
                    }
                }
                assertTrue("The designated host writer must be BLOCKED inside "
                    + "PluginArchive.addFront while import A holds the lock (state="
                    + writer.getState() + ")", hostBlocked);
                assertTrue("Import B's write thread must arrive DURING the hold and "
                    + "be BLOCKED inside PluginArchive.addFront", bBlocked);
            } finally {
                // Never leave the archive lock held.
                releaseHolder.countDown();
            }
            // The probe stays installed until BOTH imports and the host writer
            // have finished, so their writes are each observed at the boundary.
            assertTrue("Host writer did not finish", writerDone.await(90, TimeUnit.SECONDS));
            assertTrue("Imports did not finish", done.await(90, TimeUnit.SECONDS));
            assertEquals("Both imports must succeed", 0, failures.get());
            assertEquals("Host writer must not fail", 0, writerFailures.get());
            assertEquals("Two distinct ids must be imported", 2, importedIds.size());
            // Two IDENTIFIABLE import writes plus the host write crossed the
            // same boundary, and the thread that was blocked during the hold
            // is the one that wrote import B.
            assertTrue("Import A write must be observed at the boundary: " + observedRoles,
                observedRoles.contains("importA"));
            assertTrue("Import B write must be observed at the boundary: " + observedRoles,
                observedRoles.contains("importB"));
            assertTrue("Host write must be observed at the boundary: " + observedRoles,
                observedRoles.contains("host"));
            assertNotNull("Import B's write thread must have been identified", bThread[0]);
            assertEquals("The thread blocked during the hold is import B's writer",
                "importB", roles.get(bThread[0]));
        } finally {
            PluginArchive.lockProbe = null;
        }

        // Both specific ids AND the host-write marker must be present in a
        // FRESH archive instance (all writes serialized through one lock).
        PluginArchive fresh = new PluginArchive(context);
        assertEquals(before + 3, fresh.list().size());
        for (String id : importedIds) {
            assertNotNull("Imported id must survive: " + id, fresh.find(id));
        }
        assertNotNull("Host-write marker must survive", fresh.find(markerId));
        // DELIBERATELY no cleanup: the external device harness (shell) reads
        // the same ids back after am force-stop + am start with a different
        // PID and then deletes them through the real archive UI.
    }

    // ---------- external-harness seed: PID-change cold start + version-differentiated rollback ----------

    /**
     * Seeds state for the EXTERNAL device harness and leaves it in place:
     * active = tgt (approved hash + prevId chain, dex then REMOVED). On the
     * next cold start (harness: force-stop + am start, PID must change) the
     * restore path must roll back to prev, whose marker differs from tgt's -
     * only a real rollback to the OLD VERSION can produce it. No cleanup here.
     */
    @Test
    public void issue12_seedForExternalHarness() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        // Idempotency: drop seed residue from previous runs first, so the
        // archive accumulates no stale triples.
        MetaEngine cleaner = new MetaEngine(context);
        for (PluginArchive.Entry stale : archive.list()) {
            if (stale.id != null && stale.id.startsWith("plugin_i12")) {
                cleaner.deleteArchivedPlugin(stale.id);
            }
        }
        cleaner.destroy();
        String suffix = runSuffix();
        String curId = "plugin_i12cur_" + suffix;
        String tgtId = "plugin_i12tgt_" + suffix;
        String prevId = "plugin_i12prev_" + suffix;
        String curLineage = "lineage_i12cur_" + suffix;
        String tgtLineage = "lineage_i12tgt_" + suffix;
        String prevLineage = "lineage_i12prev_" + suffix;
        String curMarker = "I12CUR" + suffix;
        String tgtMarker = "I12TGT" + suffix;
        String prevMarker = "I12PREV" + suffix;
        buildDex(context, curId, curLineage, okSrc(curMarker, "i12_cur_counter"));
        buildDex(context, tgtId, tgtLineage, okSrc(tgtMarker, "i12_tgt_counter"));
        buildDex(context, prevId, prevLineage, okSrc(prevMarker, "i12_prev_counter"));
        String hash = SecurityReview.collectSources(
            Workspace.forLineage(context, tgtLineage)).sha256;
        String prevHash = SecurityReview.collectSources(
            Workspace.forLineage(context, prevLineage)).sha256;
        // The previous version carries its OWN record (passed review, ran,
        // superseded by the current build).
        new com.meta.app.core.VersionReviews(context)
            .put(prevId, "approved:" + prevHash, true, true);
        archive.addFront(tgtId, "I12Tgt", "p", System.currentTimeMillis(), tgtLineage,
            prevId, "approved:" + hash);
        archive.setTrusted(tgtId, true);
        archive.addFront(curId, "I12Cur", "p", System.currentTimeMillis(), curLineage);
        setActive(context, curId, "I12Cur", "p", curLineage);
        PluginArchive.Entry tgt = archive.find(tgtId);
        assertNotNull(tgt);

        HostActivity host = bringUpHost();
        waitForMarker(host, curMarker, 60_000);
        final HostActivity switchHost = host;
        onMain(() -> switchHost.switchToArchived(tgt));
        waitForMarker(host, tgtMarker, 60_000);
        waitFor(() -> tgtId.equals(
                activePrefs(context).getString("active_plugin_id", "")),
            15_000, "persisted active = " + tgtId);

        // Corrupt the CURRENT version: delete its dex. The next cold start
        // must roll back to the previous version (different marker).
        File tgtDex = new File(context.getFilesDir(),
            "plugins/" + tgtId + "/dex/classes.dex");
        assertTrue("tgt dex must exist before corruption", tgtDex.isFile());
        assertTrue("tgt dex deletion failed", tgtDex.delete());
        // State left in place for the external harness; no cleanup here.
    }

    // ---------- external-harness seed: the ORIGINAL #2 chain under a PID change ----------

    /**
     * Seeds the ORIGINAL issue #2 chain for the external harness: switching to
     * a candidate that fails in onCreate rolls the previous foreground app
     * back (counters prove both); the persisted active stays the previous
     * app. The harness then force-stops/restarts (PID change) and must see
     * the PREVIOUS app restore. No cleanup here.
     */
    @Test
    public void issue12b_seedForegroundRollbackForHarness() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        MetaEngine cleaner = new MetaEngine(context);
        for (PluginArchive.Entry stale : archive.list()) {
            if (stale.id != null && stale.id.startsWith("plugin_i12b")) {
                cleaner.deleteArchivedPlugin(stale.id);
            }
        }
        cleaner.destroy();
        String suffix = runSuffix();
        String curId = "plugin_i12bcur_" + suffix;
        String candId = "plugin_i12bcand_" + suffix;
        String curLineage = "lineage_i12bcur_" + suffix;
        String candLineage = "lineage_i12bcand_" + suffix;
        String curMarker = "I12BCUR" + suffix;
        buildDex(context, curId, curLineage, okSrc(curMarker, "i12b_cur_counter"));
        buildDex(context, candId, candLineage,
            boomSrc("I12BCAND" + suffix, "i12b_cand_counter"));
        archive.addFront(candId, "I12BCand", "p", System.currentTimeMillis(), candLineage);
        archive.addFront(curId, "I12BCur", "p", System.currentTimeMillis(), curLineage);
        setActive(context, curId, "I12BCur", "p", curLineage);
        PluginArchive.Entry candEntry = archive.find(candId);
        assertNotNull(candEntry);

        HostActivity host = bringUpHost();
        waitForMarker(host, curMarker, 60_000);
        final HostActivity switchHost = host;
        onMain(() -> switchHost.switchToArchived(candEntry));
        // Candidate fails in onCreate; the previous foreground is re-mounted.
        waitFor(() -> counterValue(context, candLineage, "i12b_cand_counter") == 1
                && counterValue(context, curLineage, "i12b_cur_counter") == 2,
            30_000, "candidate failed and previous foreground re-mounted");
        waitForMarker(host, curMarker, 60_000);
        // State left in place: persisted active = cur; the harness verifies a
        // PID change still restores cur. No cleanup here.
    }

    // ---------- issue #1d: an in-session revision of an IMPORTED app keeps provenance + ack ----------

    /**
     * A feedback revision of an imported app must keep the import provenance
     * and the user's acknowledgement, while the approval does NOT transfer -
     * it was bound to the replaced version's sources (issue #1 review round
     * 6). The revised build is delivered through the real host attach path
     * and the state must survive a relaunch. The LLM round itself is
     * substituted by a locally compiled revision because the device model
     * gateway is unreachable; the code path under test is the exact
     * replaceInPlace branch of markPluginActive.
     */
    @Test
    public void issue1d_revisionKeepsImportProvenance() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        String suffix = runSuffix();
        String oldId = "plugin_i1dold_" + suffix;
        String newId = "plugin_i1dnew_" + suffix;
        String lineage = "lineage_i1d_" + suffix;
        String oldMarker = "I1DOLD" + suffix;
        String newMarker = "I1DNEW" + suffix;
        try {
            buildDex(context, oldId, lineage, okSrc(oldMarker, "i1d_old_counter"));
            String hash = SecurityReview.collectSources(
                Workspace.forLineage(context, lineage)).sha256;
            // An imported app that passed its review and was acknowledged.
            archive.addFront(oldId, "I1DOld", "p", System.currentTimeMillis(), lineage,
                null, "approved:" + hash);
            archive.setTrusted(oldId, true);
            setActive(context, oldId, "I1DOld", "p", lineage);

            HostActivity host = bringUpHost();
            waitForMarker(host, oldMarker, 60_000);

            // The revision overwrites the workspace sources and builds a NEW
            // id - exactly what a feedback session delivers.
            buildDex(context, newId, lineage, okSrc(newMarker, "i1d_new_counter"));
            com.meta.app.core.PluginLoader.LoadResult built =
                new com.meta.app.core.PluginLoader(context).loadPlugin(newId,
                    new File(context.getFilesDir(),
                        "plugins/" + newId + "/dex/classes.dex"));
            assertTrue("Revised build must load: " + built.errorMessage, built.success);

            final HostActivity deliverHost = host;
            final PluginContract revised = built.plugin;
            onMain(() -> deliverHost.deliverRevisionForTest(revised, newId, lineage, oldId));
            waitForMarker(host, newMarker, 60_000);
            waitFor(() -> newId.equals(
                    activePrefs(context).getString("active_plugin_id", "")),
                15_000, "persisted active becomes " + newId);

            PluginArchive.Entry revisedEntry = archive.find(newId);
            assertNotNull("The revision must replace the entry in place", revisedEntry);
            org.junit.Assert.assertNull("The replaced version stays only as hidden rollback",
                archive.find(oldId));
            assertEquals("The revision keeps the replaced version as rollback pointer",
                oldId, revisedEntry.prevId);
            // The new build has NO approval of its own: merely having been
            // mounted does not satisfy the mandatory review promise, so it is
            // registered "pending" (issue #1 review round 7).
            assertEquals("A fresh revision carries no approval of its own",
                "pending", revisedEntry.securityStatus);
            assertTrue("The user acknowledgement must carry over", revisedEntry.trusted);
            com.meta.app.core.VersionReviews reviews =
                new com.meta.app.core.VersionReviews(context);
            com.meta.app.core.VersionReviews.Record oldRecord = reviews.get(oldId);
            assertNotNull("The replaced version keeps its own record", oldRecord);
            // Its sources were replaced by the promoted revision, so its
            // approval can no longer be re-verified: it is recorded as
            // HISTORICAL - never as a current approval (issue #1 round 9/10).
            assertEquals("The replaced version is recorded as historically approved",
                "approved-historical", oldRecord.status);
            assertTrue("The replaced version is marked superseded", oldRecord.superseded);

            // Relaunch: the revised build must NOT be loaded from disk - it
            // goes through the mandatory review first (the device gateway is
            // unreachable, so the review fails and nothing mounts).
            HostActivity relaunched = relaunchHost(host);
            long deadline = System.currentTimeMillis() + 25_000;
            while (System.currentTimeMillis() < deadline) {
                if (newMarker.equals(containerMarker(relaunched))) {
                    throw new AssertionError("The unapproved revision must not be "
                        + "loaded from disk on a cold start");
                }
                Thread.sleep(500);
            }
            PluginArchive.Entry afterRelaunch = archive.find(newId);
            assertNotNull(afterRelaunch);
            assertEquals("pending", afterRelaunch.securityStatus);
            assertTrue(afterRelaunch.trusted);
        } finally {
            cleanup(context, newId, oldId);
            new com.meta.app.core.VersionReviews(context).remove(oldId);
            new com.meta.app.core.VersionReviews(context).remove(newId);
            deleteCounter(context, lineage, "i1d_old_counter");
            deleteCounter(context, lineage, "i1d_new_counter");
        }
    }

    // ---------- issue #5 seeds: interrupted / failed rollback commit, repaired on the next start ----------

    private static final int MODE_CRASH_AFTER_JOURNAL = 1;
    private static final int MODE_CRASH_AFTER_ARCHIVE = 2;
    private static final int MODE_JOURNAL_WRITE_FAILS = 3;
    private static final int MODE_ARCHIVE_WRITE_FAILS = 4;
    private static final int MODE_ACTIVE_WRITE_FAILS = 5;

    /**
     * Shared setup for the fault-injection seeds (issue #5): a real rollback
     * mount whose commit is interrupted at a crash point or hits a failed
     * write. The on-disk state is exactly what a process exit / write failure
     * at that point leaves; the external harness then verifies the next start
     * (PID change) repairs it BEFORE the orphan sweep.
     */
    private void seedRollbackCommit(int mode, String tag) throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        MetaEngine cleaner = new MetaEngine(context);
        for (PluginArchive.Entry stale : archive.list()) {
            if (stale.id != null && stale.id.startsWith("plugin_i5")) {
                cleaner.deleteArchivedPlugin(stale.id);
            }
        }
        cleaner.destroy();
        String suffix = runSuffix();
        String curId = "plugin_i5cur_" + tag + suffix;
        String tgtId = "plugin_i5tgt_" + tag + suffix;
        String prevId = "plugin_i5prev_" + tag + suffix;
        String curLineage = "lineage_i5cur_" + tag + suffix;
        String tgtLineage = "lineage_i5tgt_" + tag + suffix;
        String prevLineage = "lineage_i5prev_" + tag + suffix;
        String curMarker = "I5CUR" + tag + suffix;
        String prevMarker = "I5PREV" + tag + suffix;
        String prevCounter = "i5_prev_counter_" + tag;
        buildDex(context, curId, curLineage, okSrc(curMarker, "i5_cur_counter_" + tag));
        buildDex(context, tgtId, tgtLineage,
            okSrc("I5TGT" + tag + suffix, "i5_tgt_counter_" + tag));
        buildDex(context, prevId, prevLineage, okSrc(prevMarker, prevCounter));
        String hash = SecurityReview.collectSources(
            Workspace.forLineage(context, tgtLineage)).sha256;
        String prevHash = SecurityReview.collectSources(
            Workspace.forLineage(context, prevLineage)).sha256;
        // The rollback version carries its OWN review record (passed review,
        // ran, superseded) - it is authorized to load on its own merits.
        new com.meta.app.core.VersionReviews(context)
            .put(prevId, "approved:" + prevHash, true, true);
        // Break the CURRENT version: no dex -> its load fails -> rollback.
        File tgtDex = new File(context.getFilesDir(),
            "plugins/" + tgtId + "/dex/classes.dex");
        assertTrue("tgt dex must exist before corruption", tgtDex.isFile());
        assertTrue("tgt dex deletion failed", tgtDex.delete());
        archive.addFront(tgtId, "I5Tgt", "p", System.currentTimeMillis(), tgtLineage,
            prevId, "approved:" + hash);
        archive.setTrusted(tgtId, true);
        archive.addFront(curId, "I5Cur", "p", System.currentTimeMillis(), curLineage);
        setActive(context, curId, "I5Cur", "p", curLineage);
        PluginArchive.Entry tgtEntry = archive.find(tgtId);
        assertNotNull(tgtEntry);

        HostActivity host = bringUpHost();
        waitForMarker(host, curMarker, 60_000);

        // The rollback version really mounts; the commit is then interrupted
        // or hits the injected write failure.
        MetaEngine.rollbackCommitCrashPoint =
            mode == MODE_CRASH_AFTER_JOURNAL ? MetaEngine.CRASH_AFTER_JOURNAL
                : mode == MODE_CRASH_AFTER_ARCHIVE ? MetaEngine.CRASH_AFTER_ARCHIVE : 0;
        MetaEngine.failJournalWriteForTest = mode == MODE_JOURNAL_WRITE_FAILS;
        PluginArchive.failCommitRollbackForTest = mode == MODE_ARCHIVE_WRITE_FAILS;
        MetaEngine.failActiveWriteForTest = mode == MODE_ACTIVE_WRITE_FAILS;
        try {
            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(tgtEntry));
            waitForMarker(host, prevMarker, 60_000);
            waitFor(() -> counterValue(context, tgtLineage, prevCounter) >= 1,
                15_000, "rollback version really mounted");
        } finally {
            MetaEngine.rollbackCommitCrashPoint = 0;
            MetaEngine.failJournalWriteForTest = false;
            PluginArchive.failCommitRollbackForTest = false;
            MetaEngine.failActiveWriteForTest = false;
        }

        // Mid-state per mode (the active pointer never names the candidate
        // before the commit: a switch persists nothing before the mount).
        String journal = activePrefs(context).getString("pending_rollback_commit", null);
        PluginArchive.Entry tgtAfter = archive.find(tgtId);
        PluginArchive.Entry prevAfter = archive.find(prevId);
        assertEquals("The active pointer must still name the pre-switch app",
            curId, activePrefs(context).getString("active_plugin_id", ""));
        if (mode == MODE_JOURNAL_WRITE_FAILS) {
            org.junit.Assert.assertNull("No journal may exist", journal);
            assertNotNull("The original entry must be untouched", tgtAfter);
            assertEquals(prevId, tgtAfter.prevId);
            org.junit.Assert.assertNull("The restored version must not be listed", prevAfter);
        } else if (mode == MODE_CRASH_AFTER_JOURNAL || mode == MODE_ARCHIVE_WRITE_FAILS) {
            assertNotNull("The journal must survive", journal);
            assertTrue("Journal must name the restored version: " + journal,
                journal.contains(prevId));
            assertNotNull("The original entry must be untouched", tgtAfter);
            assertEquals(prevId, tgtAfter.prevId);
            org.junit.Assert.assertNull("The restored version must not be listed yet", prevAfter);
        } else {
            // Crash / failure after the atomic archive write, before active.
            assertNotNull("The journal must survive", journal);
            org.junit.Assert.assertNull("The failed entry is already removed", tgtAfter);
            assertNotNull("The restored entry is already listed", prevAfter);
            assertEquals("It is recorded as historically approved",
                "approved-historical", prevAfter.securityStatus);
            assertTrue("Its acknowledgement is applied with the atomic write",
                prevAfter.trusted);
        }
        // State left in place for the external harness: force-stop + am start
        // (PID change) must repair it BEFORE the orphan sweep.
    }

    @Test
    public void issue5a_seedCrashAfterJournal() throws Exception {
        seedRollbackCommit(MODE_CRASH_AFTER_JOURNAL, "a");
    }

    @Test
    public void issue5b_seedCrashAfterArchive() throws Exception {
        seedRollbackCommit(MODE_CRASH_AFTER_ARCHIVE, "b");
    }

    @Test
    public void issue5c_seedJournalWriteFails() throws Exception {
        seedRollbackCommit(MODE_JOURNAL_WRITE_FAILS, "c");
    }

    @Test
    public void issue5d_seedArchiveWriteFails() throws Exception {
        seedRollbackCommit(MODE_ARCHIVE_WRITE_FAILS, "d");
    }

    @Test
    public void issue5e_seedActiveWriteFails() throws Exception {
        seedRollbackCommit(MODE_ACTIVE_WRITE_FAILS, "e");
    }

    // ---------- issue #1e: a rollback version without an approval of its own is refused ----------

    /**
     * "Current version approved, rollback version with no verifiable approval
     * of its own" (issue #1 review round 7): the hidden previous version has
     * NO review record, so it must not be authorized by the current entry's
     * status. The fallback is refused, nothing of the rollback version runs
     * and the persisted state stays untouched.
     */
    @Test
    public void issue1e_rollbackWithoutOwnApprovalIsRefused() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        String suffix = runSuffix();
        String curId = "plugin_i1ecur_" + suffix;
        String tgtId = "plugin_i1etgt_" + suffix;
        String prevId = "plugin_i1eprev_" + suffix;
        String curLineage = "lineage_i1ecur_" + suffix;
        String tgtLineage = "lineage_i1etgt_" + suffix;
        String prevLineage = "lineage_i1eprev_" + suffix;
        String curMarker = "I1ECUR" + suffix;
        String prevMarker = "I1EPREV" + suffix;
        String prevCounter = "i1e_prev_counter";
        try {
            buildDex(context, curId, curLineage, okSrc(curMarker, "i1e_cur_counter"));
            buildDex(context, tgtId, tgtLineage,
                okSrc("I1ETGT" + suffix, "i1e_tgt_counter"));
            buildDex(context, prevId, prevLineage, okSrc(prevMarker, prevCounter));
            String hash = SecurityReview.collectSources(
                Workspace.forLineage(context, tgtLineage)).sha256;
            // NO version record for prevId: this build has no approval of its
            // own and may not borrow the current entry's.
            new com.meta.app.core.VersionReviews(context).remove(prevId);
            File tgtDex = new File(context.getFilesDir(),
                "plugins/" + tgtId + "/dex/classes.dex");
            assertTrue("tgt dex must exist before corruption", tgtDex.isFile());
            assertTrue("tgt dex deletion failed", tgtDex.delete());
            archive.addFront(tgtId, "I1ETgt", "p", System.currentTimeMillis(), tgtLineage,
                prevId, "approved:" + hash);
            archive.setTrusted(tgtId, true);
            archive.addFront(curId, "I1ECur", "p", System.currentTimeMillis(), curLineage);
            setActive(context, curId, "I1ECur", "p", curLineage);
            PluginArchive.Entry tgtEntry = archive.find(tgtId);
            assertNotNull(tgtEntry);

            HostActivity host = bringUpHost();
            waitForMarker(host, curMarker, 60_000);
            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(tgtEntry));
            // Give the failed switch time to settle.
            Thread.sleep(8_000);

            assertEquals("The rollback version must never run",
                0, counterValue(context, tgtLineage, prevCounter));
            assertEquals("The pre-switch app stays mounted",
                curMarker, containerMarker(host));
            PluginArchive.Entry after = archive.find(tgtId);
            assertNotNull("The failed entry must stay listed", after);
            assertEquals("Its rollback pointer must survive", prevId, after.prevId);
            org.junit.Assert.assertNull("The rollback version must not become an entry",
                archive.find(prevId));
            assertEquals("Active pointer must stay on the pre-switch app",
                curId, activePrefs(context).getString("active_plugin_id", ""));
        } finally {
            cleanup(context, tgtId, prevId, curId);
            deleteCounter(context, curLineage, "i1e_cur_counter");
            deleteCounter(context, tgtLineage, "i1e_tgt_counter");
            deleteCounter(context, tgtLineage, prevCounter);
        }
    }

    // ---------- issue #1f: no instantiation before the FIRST review, on either build path ----------

    /**
     * Imported code that has not passed its first model review must never be
     * INSTANTIATED - PluginLoader.loadPlugin runs the constructor and
     * getTitle() before any UI attach, so gating only the attach is too late
     * (issue #1 review round 8). Both build paths are covered: a fresh build
     * and a compile-cache hit (the cache is primed while the app is still
     * local, then the app is flipped to imported+pending). After an approval
     * the normal path loads again.
     */
    @Test
    public void issue1f_noInstantiationBeforeFirstReview() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        MetaEngine engine = new MetaEngine(context);
        String suffix = runSuffix();
        String entry1 = "plugin_i1f1_" + suffix;
        String lineage1 = "lineage_i1f1_" + suffix;
        String counter1 = "i1f_probe1_" + suffix;
        String entry2 = "plugin_i1f2_" + suffix;
        String lineage2 = "lineage_i1f2_" + suffix;
        String counter2 = "i1f_probe2_" + suffix;
        try {
            // --- fresh build path: imported, never reviewed ---
            writeWorkspaceSource(context, lineage1, ctorProbeSrc("I1F1" + suffix, counter1));
            archive.addFront(entry1, "I1FOne", "p", System.currentTimeMillis(), lineage1,
                null, "pending");
            String err1 = engine.buildWorkspaceForTest(lineage1);
            assertNotNull("The fresh build must be refused before instantiation", err1);
            assertTrue("The refusal must point at the review: " + err1,
                err1.contains("review"));
            assertEquals("Nothing may be instantiated", 0, probeTouches(counter1));

            // --- compile-cache hit path: prime while local, then flip ---
            writeWorkspaceSource(context, lineage2, ctorProbeSrc("I1F2" + suffix, counter2));
            archive.addFront(entry2, "I1FTwo", "p", System.currentTimeMillis(), lineage2);
            String priming = engine.buildWorkspaceForTest(lineage2);
            org.junit.Assert.assertNull("The priming build must succeed: " + priming, priming);
            int afterPriming = probeTouches(counter2);
            assertTrue("The priming build instantiates (constructor + getTitle)",
                afterPriming >= 2);
            archive.setSecurityStatus(entry2, "pending");
            String err2 = engine.buildWorkspaceForTest(lineage2);
            assertNotNull("The cache-hit build must be refused as well", err2);
            assertEquals("No new instantiation on the cache-hit path",
                afterPriming, probeTouches(counter2));

            // --- after the approval the normal path loads again ---
            String hash = SecurityReview.collectSources(
                Workspace.forLineage(context, lineage2)).sha256;
            archive.setSecurityStatus(entry2, "approved:" + hash);
            String afterApproval = engine.buildWorkspaceForTest(lineage2);
            org.junit.Assert.assertNull("After the approval the build loads: " + afterApproval,
                afterApproval);
            assertTrue("The approved build instantiates again",
                probeTouches(counter2) > afterPriming);
        } finally {
            engine.destroy();
            cleanup(context, entry1, entry2);
            new File(System.getProperty("java.io.tmpdir"), counter1).delete();
            new File(System.getProperty("java.io.tmpdir"), counter2).delete();
        }
    }

    // ---------- issue #5f/g: a stale journal must not overwrite a later successful operation ----------

    private static final int STALE_ACTIVE_WRITE_FAILS = 1;
    private static final int STALE_ARCHIVE_WRITE_FAILS = 2;

    /**
     * A rollback commit that failed leaves a journal behind; the host is not
     * told and the user can still switch to another app. That later SUCCESSFUL
     * operation must not be overwritten by the old journal on the next start
     * (issue #5 review round 8): the persisted transaction sequence tells the
     * replay that the journal has been superseded.
     */
    private void seedStaleJournalThenSwitch(int mode, String tag) throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        MetaEngine cleaner = new MetaEngine(context);
        for (PluginArchive.Entry stale : archive.list()) {
            if (stale.id != null && stale.id.startsWith("plugin_i5")) {
                cleaner.deleteArchivedPlugin(stale.id);
            }
        }
        cleaner.destroy();
        String suffix = runSuffix();
        String curId = "plugin_i5fcur_" + tag + suffix;
        String tgtId = "plugin_i5ftgt_" + tag + suffix;
        String prevId = "plugin_i5fprev_" + tag + suffix;
        String goodId = "plugin_i5fgood_" + tag + suffix;
        String curLineage = "lineage_i5fcur_" + tag + suffix;
        String tgtLineage = "lineage_i5ftgt_" + tag + suffix;
        String prevLineage = "lineage_i5fprev_" + tag + suffix;
        String goodLineage = "lineage_i5fgood_" + tag + suffix;
        String curMarker = "I5FCUR" + tag + suffix;
        String prevMarker = "I5FPREV" + tag + suffix;
        String goodMarker = "I5FGOOD" + tag + suffix;
        String prevCounter = "i5f_prev_counter_" + tag;
        buildDex(context, curId, curLineage, okSrc(curMarker, "i5f_cur_counter_" + tag));
        buildDex(context, tgtId, tgtLineage,
            okSrc("I5FTGT" + tag + suffix, "i5f_tgt_counter_" + tag));
        buildDex(context, prevId, prevLineage, okSrc(prevMarker, prevCounter));
        buildDex(context, goodId, goodLineage, okSrc(goodMarker, "i5f_good_counter_" + tag));
        String hash = SecurityReview.collectSources(
            Workspace.forLineage(context, tgtLineage)).sha256;
        String prevHash = SecurityReview.collectSources(
            Workspace.forLineage(context, prevLineage)).sha256;
        new com.meta.app.core.VersionReviews(context)
            .put(prevId, "approved:" + prevHash, true, true);
        File tgtDex = new File(context.getFilesDir(),
            "plugins/" + tgtId + "/dex/classes.dex");
        assertTrue("tgt dex must exist before corruption", tgtDex.isFile());
        assertTrue("tgt dex deletion failed", tgtDex.delete());
        archive.addFront(tgtId, "I5FTgt", "p", System.currentTimeMillis(), tgtLineage,
            prevId, "approved:" + hash);
        archive.setTrusted(tgtId, true);
        archive.addFront(goodId, "I5FGood", "p", System.currentTimeMillis(), goodLineage);
        archive.addFront(curId, "I5FCur", "p", System.currentTimeMillis(), curLineage);
        setActive(context, curId, "I5FCur", "p", curLineage);
        PluginArchive.Entry tgtEntry = archive.find(tgtId);
        PluginArchive.Entry goodEntry = archive.find(goodId);
        assertNotNull(tgtEntry);
        assertNotNull(goodEntry);

        HostActivity host = bringUpHost();
        waitForMarker(host, curMarker, 60_000);

        // 1. The rollback commit fails on the injected write -> journal kept.
        MetaEngine.failActiveWriteForTest = mode == STALE_ACTIVE_WRITE_FAILS;
        PluginArchive.failCommitRollbackForTest = mode == STALE_ARCHIVE_WRITE_FAILS;
        try {
            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(tgtEntry));
            waitForMarker(host, prevMarker, 60_000);
            waitFor(() -> counterValue(context, tgtLineage, prevCounter) >= 1,
                15_000, "rollback version really mounted");
        } finally {
            MetaEngine.failActiveWriteForTest = false;
            PluginArchive.failCommitRollbackForTest = false;
        }
        assertNotNull("The unfinished journal must be on disk",
            activePrefs(context).getString("pending_rollback_commit", null));

        // 2. WITHOUT a restart the user switches to another app - and it
        //    SUCCEEDS, which supersedes the journal.
        final HostActivity secondHost = host;
        onMain(() -> secondHost.switchToArchived(goodEntry));
        waitForMarker(host, goodMarker, 60_000);
        waitFor(() -> goodId.equals(
                activePrefs(context).getString("active_plugin_id", "")),
            15_000, "the later switch is persisted");
        assertNotNull("The stale journal is still on disk (nobody cleared it)",
            activePrefs(context).getString("pending_rollback_commit", null));
        // State left in place for the external harness: after a PID change the
        // stale journal must NOT roll the active pointer back.
    }

    @Test
    public void issue5f_seedStaleJournalAfterActiveWriteFails() throws Exception {
        seedStaleJournalThenSwitch(STALE_ACTIVE_WRITE_FAILS, "f");
    }

    @Test
    public void issue5g_seedStaleJournalAfterArchiveWriteFails() throws Exception {
        seedStaleJournalThenSwitch(STALE_ARCHIVE_WRITE_FAILS, "g");
    }

    // ---------- issue #1g: an unapproved REVISION is not instantiated, old approval or not ----------

    /**
     * "Old version approved, current revision not approved" (issue #1 review
     * round 9): a historical approval of another revision does not authorize
     * this build. Both build paths must refuse before the constructor and
     * getTitle() run; only an approval of the CURRENT sources lets the build
     * instantiate.
     */
    @Test
    public void issue1g_revisionNotApprovedIsNotInstantiated() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        com.meta.app.core.VersionReviews reviews = new com.meta.app.core.VersionReviews(context);
        MetaEngine engine = new MetaEngine(context);
        String suffix = runSuffix();
        String entry1 = "plugin_i1g1_" + suffix;
        String old1 = "plugin_i1gold1_" + suffix;
        String lineage1 = "lineage_i1g1_" + suffix;
        String counter1 = "i1g_probe1_" + suffix;
        String entry2 = "plugin_i1g2_" + suffix;
        String old2 = "plugin_i1gold2_" + suffix;
        String lineage2 = "lineage_i1g2_" + suffix;
        String counter2 = "i1g_probe2_" + suffix;
        try {
            // --- fresh build path: an OLD version is approved, the current
            //     sources are not ---
            writeWorkspaceSource(context, lineage1, ctorProbeSrc("I1G1OLD" + suffix, counter1));
            String hashOld1 = SecurityReview.collectSources(
                Workspace.forLineage(context, lineage1)).sha256;
            // The revision overwrites the workspace sources.
            writeWorkspaceSource(context, lineage1, ctorProbeSrc("I1G1NEW" + suffix, counter1));
            archive.addFront(entry1, "I1GOne", "p", System.currentTimeMillis(), lineage1,
                old1, "approved:" + hashOld1);
            reviews.put(old1, "approved:" + hashOld1, true, true);
            String err1 = engine.buildWorkspaceForTest(lineage1);
            assertNotNull("A revision without its own approval must not be built", err1);
            assertTrue("The refusal must point at the review: " + err1,
                err1.contains("review"));
            assertEquals("Nothing may be instantiated", 0, probeTouches(counter1));

            // --- compile-cache hit path: prime while approved, then revoke ---
            writeWorkspaceSource(context, lineage2, ctorProbeSrc("I1G2NEW" + suffix, counter2));
            String hashNew2 = SecurityReview.collectSources(
                Workspace.forLineage(context, lineage2)).sha256;
            String hashOld2 = "0000000000000000000000000000000000000000000000000000000000000000";
            archive.addFront(entry2, "I1GTwo", "p", System.currentTimeMillis(), lineage2,
                old2, "approved:" + hashNew2);
            reviews.put(old2, "approved:" + hashOld2, true, true);
            String primed = engine.buildWorkspaceForTest(lineage2);
            org.junit.Assert.assertNull("The approved build must succeed: " + primed, primed);
            int afterPriming = probeTouches(counter2);
            assertTrue("The priming build instantiates", afterPriming >= 2);
            // Revoke the approval of the CURRENT sources; the old version stays
            // approved - that must not authorize this build.
            archive.setSecurityStatus(entry2, "pending");
            String err2 = engine.buildWorkspaceForTest(lineage2);
            assertNotNull("The cache-hit build of unapproved sources must be refused", err2);
            assertEquals("No new instantiation on the cache-hit path",
                afterPriming, probeTouches(counter2));
            // Re-approve the current sources: the normal path loads again.
            archive.setSecurityStatus(entry2, "approved:" + hashNew2);
            String reapproved = engine.buildWorkspaceForTest(lineage2);
            org.junit.Assert.assertNull("After re-approval the build loads: " + reapproved,
                reapproved);
            assertTrue("The re-approved build instantiates again",
                probeTouches(counter2) > afterPriming);
        } finally {
            engine.destroy();
            cleanup(context, entry1, entry2, old1, old2);
            reviews.remove(old1);
            reviews.remove(old2);
            new File(System.getProperty("java.io.tmpdir"), counter1).delete();
            new File(System.getProperty("java.io.tmpdir"), counter2).delete();
        }
    }

    // ---------- issue #5h: deleting an UNRELATED entry must not supersede a pending journal ----------

    /**
     * A rollback whose archive write succeeded but whose ACTIVE write failed
     * still needs its active repair. Deleting an unrelated, non-foreground
     * archive entry must not make that repair disappear on the next start
     * (issue #5 review round 9): only a successful active-pointer write
     * supersedes a journal.
     */
    @Test
    public void issue5h_seedUnrelatedDeleteKeepsJournal() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        // Created BEFORE the journal exists, so its constructor cannot replay it.
        MetaEngine deleter = new MetaEngine(context);
        MetaEngine cleaner = new MetaEngine(context);
        for (PluginArchive.Entry stale : archive.list()) {
            if (stale.id != null && stale.id.startsWith("plugin_i5")) {
                cleaner.deleteArchivedPlugin(stale.id);
            }
        }
        cleaner.destroy();
        String suffix = runSuffix();
        String curId = "plugin_i5hcur_" + suffix;
        String tgtId = "plugin_i5htgt_" + suffix;
        String prevId = "plugin_i5hprev_" + suffix;
        String otherId = "plugin_i5hother_" + suffix;
        String curLineage = "lineage_i5hcur_" + suffix;
        String tgtLineage = "lineage_i5htgt_" + suffix;
        String prevLineage = "lineage_i5hprev_" + suffix;
        String otherLineage = "lineage_i5hother_" + suffix;
        String curMarker = "I5HCUR" + suffix;
        String prevMarker = "I5HPREV" + suffix;
        String prevCounter = "i5h_prev_counter";
        buildDex(context, curId, curLineage, okSrc(curMarker, "i5h_cur_counter"));
        buildDex(context, tgtId, tgtLineage, okSrc("I5HTGT" + suffix, "i5h_tgt_counter"));
        buildDex(context, prevId, prevLineage, okSrc(prevMarker, prevCounter));
        buildDex(context, otherId, otherLineage, okSrc("I5HOTHER" + suffix, "i5h_other_counter"));
        String hash = SecurityReview.collectSources(
            Workspace.forLineage(context, tgtLineage)).sha256;
        String prevHash = SecurityReview.collectSources(
            Workspace.forLineage(context, prevLineage)).sha256;
        new com.meta.app.core.VersionReviews(context)
            .put(prevId, "approved:" + prevHash, true, true);
        File tgtDex = new File(context.getFilesDir(),
            "plugins/" + tgtId + "/dex/classes.dex");
        assertTrue("tgt dex must exist before corruption", tgtDex.isFile());
        assertTrue("tgt dex deletion failed", tgtDex.delete());
        archive.addFront(tgtId, "I5HTgt", "p", System.currentTimeMillis(), tgtLineage,
            prevId, "approved:" + hash);
        archive.setTrusted(tgtId, true);
        archive.addFront(otherId, "I5HOther", "p", System.currentTimeMillis(), otherLineage);
        archive.addFront(curId, "I5HCur", "p", System.currentTimeMillis(), curLineage);
        setActive(context, curId, "I5HCur", "p", curLineage);
        PluginArchive.Entry tgtEntry = archive.find(tgtId);
        assertNotNull(tgtEntry);

        HostActivity host = bringUpHost();
        waitForMarker(host, curMarker, 60_000);

        // 1. The rollback mounts; only the ACTIVE write fails -> journal kept,
        //    the archive is already committed.
        MetaEngine.failActiveWriteForTest = true;
        try {
            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(tgtEntry));
            waitForMarker(host, prevMarker, 60_000);
            waitFor(() -> counterValue(context, tgtLineage, prevCounter) >= 1,
                15_000, "rollback version really mounted");
        } finally {
            MetaEngine.failActiveWriteForTest = false;
        }
        assertNotNull("The journal must be on disk",
            activePrefs(context).getString("pending_rollback_commit", null));

        // 2. Delete an UNRELATED, non-foreground entry: the journal must stay
        //    valid (it is not superseded by an archive-only edit).
        deleter.deleteArchivedPlugin(otherId);
        assertNotNull("The journal must survive an unrelated delete",
            activePrefs(context).getString("pending_rollback_commit", null));
        org.junit.Assert.assertNull("The unrelated entry is gone", archive.find(otherId));
        deleter.destroy();
        // State left in place: after a PID change the replay must still
        // complete the rollback's ACTIVE repair.
    }

    // ---------- issue #5i: deleting one entry must not break another that references the same build ----------

    /**
     * Two entries referencing the same build (a double reference left by an
     * unfinished rollback): deleting the broken entry must NOT clean the
     * build's files or review record while another entry still references it,
     * and that entry must still load (issue #5 review round 9).
     */
    @Test
    public void issue5i_referenceAwareDeleteKeepsSharedBuild() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        String suffix = runSuffix();
        String brokenId = "plugin_i5ibroken_" + suffix;
        String sharedId = "plugin_i5ishared_" + suffix;
        String lineage = "lineage_i5i_" + suffix;
        String sharedMarker = "I5ISHARED" + suffix;
        try {
            buildDex(context, sharedId, lineage, okSrc(sharedMarker, "i5i_shared_counter"));
            // The broken entry references the shared build as its hidden
            // rollback; the shared build is ALSO a visible entry.
            archive.addFront(sharedId, "I5IShared", "p", System.currentTimeMillis(), lineage);
            archive.addFront(brokenId, "I5IBroken", "p", System.currentTimeMillis(), lineage,
                sharedId);
            setActive(context, sharedId, "I5IShared", "p", lineage);

            HostActivity host = bringUpHost();
            waitForMarker(host, sharedMarker, 60_000);

            MetaEngine engine = new MetaEngine(context);
            engine.deleteArchivedPlugin(brokenId);
            engine.destroy();

            org.junit.Assert.assertNull("The broken entry is gone", archive.find(brokenId));
            assertNotNull("The shared build stays listed", archive.find(sharedId));
            assertTrue("Its files must survive the other entry's deletion",
                new File(context.getFilesDir(),
                    "plugins/" + sharedId + "/dex/classes.dex").isFile());

            // The surviving entry must still load after a relaunch.
            HostActivity relaunched = relaunchHost(host);
            waitForMarker(relaunched, sharedMarker, 60_000);
        } finally {
            cleanup(context, brokenId, sharedId);
            deleteCounter(context, lineage, "i5i_shared_counter");
        }
    }

    // ---------- issue #1h: the real open entry never damages the persisted version ----------

    /**
     * The real "open -> review passes -> compile" entry (issue #1 review
     * round 10): the pending revision is reviewed and built as a CANDIDATE
     * under its own id, so a failed compile leaves the persisted version's
     * DEX and its own approval record untouched and it still opens - also
     * after a relaunch. A successful candidate is promoted and the old
     * version stays as its hidden rollback.
     */
    @Test
    public void issue1h_failedCandidateLeavesPersistedVersionIntact() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        com.meta.app.core.VersionReviews reviews = new com.meta.app.core.VersionReviews(context);
        String suffix = runSuffix();
        String aId = "plugin_i1ha_" + suffix;
        String lineage = "lineage_i1h_" + suffix;
        String aMarker = "I1HA" + suffix;
        String bMarker = "I1HB" + suffix;
        File aDex = new File(context.getFilesDir(), "plugins/" + aId + "/dex/classes.dex");
        try {
            buildDex(context, aId, lineage, okSrc(aMarker, "i1h_a_counter"));
            String hashA = SecurityReview.collectSources(
                Workspace.forLineage(context, lineage)).sha256;
            archive.addFront(aId, "I1HA", "p", System.currentTimeMillis(), lineage,
                null, "approved:" + hashA);
            archive.setTrusted(aId, true);
            reviews.put(aId, "approved:" + hashA, true, false);
            setActive(context, aId, "I1HA", "p", lineage);

            HostActivity host = bringUpHost();
            waitForMarker(host, aMarker, 60_000);

            // A pending revision replaces the workspace sources - with code
            // that does NOT compile.
            writeWorkspaceSource(context, lineage,
                "package com.meta.plugin;\npublic class DynamicPlugin { this is not java }\n");
            SecurityReview.autoApproveForTest = true;
            try {
                PluginArchive.Entry entryA = archive.find(aId);
                assertNotNull(entryA);
                final HostActivity openHost = host;
                onMain(() -> openHost.switchToArchived(entryA));
                // The candidate compile fails, so the persisted version is
                // loaded instead and the app still opens.
                waitForMarker(host, aMarker, 60_000);
            } finally {
                SecurityReview.autoApproveForTest = false;
            }

            assertTrue("A's DEX must survive the failed candidate",
                aDex.isFile());
            com.meta.app.core.VersionReviews.Record recordA = reviews.get(aId);
            assertNotNull("A's own approval record must survive", recordA);
            assertEquals("A's approval must NOT be rewritten by the candidate chain",
                "approved:" + hashA, recordA.status);
            PluginArchive.Entry entryAfter = archive.find(aId);
            assertNotNull("A must still be the entry", entryAfter);
            assertEquals("A's entry status must not be rewritten",
                "approved:" + hashA, entryAfter.securityStatus);

            // Still usable after a relaunch (the gate routes to the review
            // again, the candidate fails again, A is loaded again).
            HostActivity relaunched = relaunchHost(host);
            SecurityReview.autoApproveForTest = true;
            try {
                waitForMarker(relaunched, aMarker, 60_000);
            } finally {
                SecurityReview.autoApproveForTest = false;
            }

            // --- normal success: a compilable revision is promoted ---
            writeWorkspaceSource(context, lineage, okSrc(bMarker, "i1h_b_counter"));
            SecurityReview.autoApproveForTest = true;
            try {
                PluginArchive.Entry entryA = archive.find(aId);
                final HostActivity openHost = relaunched;
                onMain(() -> openHost.switchToArchived(entryA));
                waitForMarker(openHost, bMarker, 60_000);
            } finally {
                SecurityReview.autoApproveForTest = false;
            }
            // B is promoted: the entry's current id is the candidate and A is
            // its hidden rollback.
            PluginArchive.Entry promoted = null;
            for (PluginArchive.Entry e : archive.list()) {
                if (aId.equals(e.prevId)) {
                    promoted = e;
                    break;
                }
            }
            assertNotNull("The candidate must be promoted with A as rollback", promoted);
            org.junit.Assert.assertNull("A is no longer the entry's current id",
                archive.find(aId));
            assertTrue("A's DEX must stay as the hidden rollback", aDex.isFile());
            com.meta.app.core.VersionReviews.Record recordAfter = reviews.get(aId);
            assertNotNull(recordAfter);
            assertTrue("A is marked superseded", recordAfter.superseded);
        } finally {
            SecurityReview.autoApproveForTest = false;
            PluginArchive.Entry promoted = null;
            for (PluginArchive.Entry e : archive.list()) {
                if (aId.equals(e.prevId)) {
                    promoted = e;
                    break;
                }
            }
            cleanup(context, aId, promoted != null ? promoted.id : aId);
            reviews.remove(aId);
            deleteCounter(context, lineage, "i1h_a_counter");
            deleteCounter(context, lineage, "i1h_b_counter");
        }
    }

    // ---------- issue #5j: deleting the VISIBLE shared build keeps the rollback alive ----------

    /**
     * The reverse reference case (issue #5 review round 10): A's prevId points
     * at B while B is ALSO a visible entry. Deleting B's visible entry must
     * keep B's files and its own review record - A must still be able to roll
     * back to B after a PID change.
     */
    @Test
    public void issue5j_deleteVisibleSharedBuildKeepsRollback() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        String suffix = runSuffix();
        String aId = "plugin_i5ja_" + suffix;
        String bId = "plugin_i5jb_" + suffix;
        String lineage = "lineage_i5j_" + suffix;
        String bMarker = "I5JB" + suffix;
        try {
            buildDex(context, bId, lineage, okSrc(bMarker, "i5j_b_counter"));
            // B is a visible entry AND A's hidden rollback; A has no dex.
            archive.addFront(bId, "I5JB", "p", System.currentTimeMillis(), lineage);
            archive.addFront(aId, "I5JA", "p", System.currentTimeMillis(), lineage, bId);
            setActive(context, aId, "I5JA", "p", lineage);

            MetaEngine engine = new MetaEngine(context);
            engine.deleteArchivedPlugin(bId);
            engine.destroy();

            org.junit.Assert.assertNull("B's visible entry is gone", archive.find(bId));
            assertTrue("B's files must survive while A references them",
                new File(context.getFilesDir(),
                    "plugins/" + bId + "/dex/classes.dex").isFile());
            PluginArchive.Entry aEntry = archive.find(aId);
            assertNotNull("A must still reference B", aEntry);
            assertEquals(bId, aEntry.prevId);
            // The archive writes go through apply(); give the asynchronous
            // flush time to reach disk before instrumentation tears the
            // process down (the harness reads the on-disk state).
            Thread.sleep(2500);
            // State left for the external harness: after a PID change A (no
            // dex) must roll back to B.
        } finally {
            // Nothing to clean here: the harness verifies the rollback first.
        }
    }

    // ---------- issue #1i: a candidate that fails to MOUNT restores the persisted version ----------

    /**
     * A reviewed candidate that compiles and instantiates but throws in
     * onCreate must return the host to the approved persisted version A -
     * directly, without starting the same review again (issue #1 review round
     * 11). Entered from a DIFFERENT foreground, and proven by A's mount
     * counter: it must have been mounted a second time.
     */
    @Test
    public void issue1i_failedCandidateMountRestoresPersistedVersion() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        com.meta.app.core.VersionReviews reviews = new com.meta.app.core.VersionReviews(context);
        String suffix = runSuffix();
        String aId = "plugin_i1ia_" + suffix;
        String goodId = "plugin_i1igood_" + suffix;
        String lineage = "lineage_i1i_" + suffix;
        String goodLineage = "lineage_i1igood_" + suffix;
        String aMarker = "I1IA" + suffix;
        String bMarker = "I1IB" + suffix;
        String goodMarker = "I1IGOOD" + suffix;
        String aCounter = "i1i_a_counter";
        String bCounter = "i1i_b_counter";
        File aDex = new File(context.getFilesDir(), "plugins/" + aId + "/dex/classes.dex");
        try {
            buildDex(context, aId, lineage, okSrc(aMarker, aCounter));
            buildDex(context, goodId, goodLineage, okSrc(goodMarker, "i1i_good_counter"));
            String hashA = SecurityReview.collectSources(
                Workspace.forLineage(context, lineage)).sha256;
            archive.addFront(goodId, "I1IGood", "p", System.currentTimeMillis(), goodLineage);
            archive.addFront(aId, "I1IA", "p", System.currentTimeMillis(), lineage,
                null, "approved:" + hashA);
            archive.setTrusted(aId, true);
            reviews.put(aId, "approved:" + hashA, true, false);
            setActive(context, aId, "I1IA", "p", lineage);

            HostActivity host = bringUpHost();
            waitForMarker(host, aMarker, 60_000);
            waitFor(() -> counterValue(context, lineage, aCounter) == 1,
                15_000, "A mounted once at the start");

            // A different foreground: switching away first proves the
            // candidate failure does not rely on A already being mounted.
            PluginArchive.Entry goodEntry = archive.find(goodId);
            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(goodEntry));
            waitForMarker(host, goodMarker, 60_000);

            // The pending revision compiles and instantiates but throws in
            // onCreate.
            writeWorkspaceSource(context, lineage, boomSrc(bMarker, bCounter));
            SecurityReview.autoApproveForTest = true;
            try {
                PluginArchive.Entry entryA = archive.find(aId);
                final HostActivity openHost = host;
                onMain(() -> openHost.switchToArchived(entryA));
                // The candidate really ran and failed; the host then re-mounts
                // the approved A directly.
                waitFor(() -> counterValue(context, lineage, bCounter) == 1,
                    30_000, "candidate mounted once and failed");
                waitForMarker(host, aMarker, 60_000);
                waitFor(() -> counterValue(context, lineage, aCounter) == 2,
                    30_000, "A was really re-mounted after the failed candidate");
            } finally {
                SecurityReview.autoApproveForTest = false;
            }
            // No review loop: the candidate must not be mounted again.
            Thread.sleep(3000);
            assertEquals("The candidate must not be retried in a loop",
                1, counterValue(context, lineage, bCounter));
            assertTrue("A's DEX must be intact", aDex.isFile());
            com.meta.app.core.VersionReviews.Record recordA = reviews.get(aId);
            assertNotNull(recordA);
            assertEquals("A's approval must not be rewritten",
                "approved:" + hashA, recordA.status);
            assertEquals("The active pointer must be A again",
                aId, activePrefs(context).getString("active_plugin_id", ""));
        } finally {
            SecurityReview.autoApproveForTest = false;
            cleanup(context, aId, goodId);
            reviews.remove(aId);
            deleteCounter(context, lineage, aCounter);
            deleteCounter(context, lineage, bCounter);
            deleteCounter(context, goodLineage, "i1i_good_counter");
        }
    }

    // ---------- issue #5k: deleting an entry that SHARES the rollback build keeps the journal ----------

    /**
     * A and C both reference B; A already mounted the rollback to B and the
     * archive is committed, but the ACTIVE write failed - the journal still
     * needs its active repair. Deleting the non-foreground C (whose prevId is
     * the SAME build B) must NOT drop that journal (issue #5 review round 11).
     */
    @Test
    public void issue5k_seedDeleteSharedRollbackKeepsJournal() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        // Created BEFORE the journal exists, so its constructor cannot replay it.
        MetaEngine deleter = new MetaEngine(context);
        MetaEngine cleaner = new MetaEngine(context);
        for (PluginArchive.Entry stale : archive.list()) {
            if (stale.id != null && stale.id.startsWith("plugin_i5")) {
                cleaner.deleteArchivedPlugin(stale.id);
            }
        }
        cleaner.destroy();
        String suffix = runSuffix();
        String curId = "plugin_i5kcur_" + suffix;
        String aId = "plugin_i5ka_" + suffix;
        String bId = "plugin_i5kb_" + suffix;
        String cId = "plugin_i5kc_" + suffix;
        String curLineage = "lineage_i5kcur_" + suffix;
        String aLineage = "lineage_i5ka_" + suffix;
        String bLineage = "lineage_i5kb_" + suffix;
        String cLineage = "lineage_i5kc_" + suffix;
        String curMarker = "I5KCUR" + suffix;
        String bMarker = "I5KB" + suffix;
        String bCounter = "i5k_b_counter";
        buildDex(context, curId, curLineage, okSrc(curMarker, "i5k_cur_counter"));
        buildDex(context, bId, bLineage, okSrc(bMarker, bCounter));
        // A and C both point at B as their hidden rollback; A has no dex.
        archive.addFront(bId, "I5KB", "p", System.currentTimeMillis(), bLineage);
        archive.addFront(aId, "I5KA", "p", System.currentTimeMillis(), aLineage, bId);
        archive.addFront(cId, "I5KC", "p", System.currentTimeMillis(), cLineage, bId);
        archive.addFront(curId, "I5KCur", "p", System.currentTimeMillis(), curLineage);
        setActive(context, curId, "I5KCur", "p", curLineage);
        PluginArchive.Entry aEntry = archive.find(aId);
        PluginArchive.Entry cEntry = archive.find(cId);
        assertNotNull(aEntry);
        assertNotNull(cEntry);

        HostActivity host = bringUpHost();
        waitForMarker(host, curMarker, 60_000);

        // 1. A's rollback mounts (archive committed) but the ACTIVE write
        //    fails -> the journal still needs its active repair.
        MetaEngine.failActiveWriteForTest = true;
        try {
            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(aEntry));
            waitForMarker(host, bMarker, 60_000);
            waitFor(() -> counterValue(context, aLineage, bCounter) >= 1,
                15_000, "rollback build really mounted");
        } finally {
            MetaEngine.failActiveWriteForTest = false;
        }
        assertNotNull("The journal must be on disk",
            activePrefs(context).getString("pending_rollback_commit", null));

        // 2. Delete the non-foreground C, which SHARES the rollback build B.
        deleter.deleteArchivedPlugin(cId);
        assertNotNull("The journal must survive a delete that only shares prevId",
            activePrefs(context).getString("pending_rollback_commit", null));
        org.junit.Assert.assertNull("C is gone", archive.find(cId));
        assertTrue("B's files must survive (still referenced)",
            new File(context.getFilesDir(),
                "plugins/" + bId + "/dex/classes.dex").isFile());
        deleter.destroy();
        // The archive write goes through apply(): let it reach disk before the
        // harness reads the on-disk state.
        Thread.sleep(2500);
        // State left for the external harness: after a PID change the active
        // repair must still complete to B.
    }

    // ---------- issue #1j: A also fails to mount -> terminal, no second review ----------

    /**
     * When the reviewed candidate B fails to mount AND the automatic recovery
     * of the approved A also fails, the recovery is the TERMINAL phase of the
     * same switch: the failure is reported and B must NOT be executed again
     * (issue #1 review round 12). Proven by the review count and B's mount
     * counter.
     */
    @Test
    public void issue1j_bothCandidateAndRecoveryFailIsTerminal() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        com.meta.app.core.VersionReviews reviews = new com.meta.app.core.VersionReviews(context);
        String suffix = runSuffix();
        String aId = "plugin_i1ja_" + suffix;
        String goodId = "plugin_i1jgood_" + suffix;
        String lineage = "lineage_i1j_" + suffix;
        String goodLineage = "lineage_i1jgood_" + suffix;
        String aMarker = "I1JA" + suffix;
        String bMarker = "I1JB" + suffix;
        String goodMarker = "I1JGOOD" + suffix;
        String aCounter = "i1j_a_counter";
        String bCounter = "i1j_b_counter";
        try {
            // A itself fails to MOUNT (it loads and instantiates fine).
            buildDex(context, aId, lineage, boomSrc(aMarker, aCounter));
            buildDex(context, goodId, goodLineage, okSrc(goodMarker, "i1j_good_counter"));
            String hashA = SecurityReview.collectSources(
                Workspace.forLineage(context, lineage)).sha256;
            archive.addFront(goodId, "I1JGood", "p", System.currentTimeMillis(), goodLineage);
            archive.addFront(aId, "I1JA", "p", System.currentTimeMillis(), lineage,
                null, "approved:" + hashA);
            archive.setTrusted(aId, true);
            reviews.put(aId, "approved:" + hashA, true, false);
            setActive(context, goodId, "I1JGood", "p", goodLineage);

            HostActivity host = bringUpHost();
            waitForMarker(host, goodMarker, 60_000);

            // The pending revision B also fails to mount.
            writeWorkspaceSource(context, lineage, boomSrc(bMarker, bCounter));
            SecurityReview.autoApproveCallsForTest.set(0);
            SecurityReview.autoApproveForTest = true;
            try {
                PluginArchive.Entry entryA = archive.find(aId);
                final HostActivity openHost = host;
                onMain(() -> openHost.switchToArchived(entryA));
                // B mounts once and fails; the recovery mounts A once and fails.
                waitFor(() -> counterValue(context, lineage, bCounter) == 1
                        && counterValue(context, lineage, aCounter) == 1,
                    30_000, "candidate and recovery both mounted once");
                // Terminal: nothing may be re-opened.
                Thread.sleep(4000);
            } finally {
                SecurityReview.autoApproveForTest = false;
            }
            assertEquals("B must not be executed a second time",
                1, counterValue(context, lineage, bCounter));
            assertEquals("A's recovery must not be retried either",
                1, counterValue(context, lineage, aCounter));
            assertEquals("No second review of the same sources",
                1, SecurityReview.autoApproveCallsForTest.get());
            assertTrue("A's DEX must be intact", new File(context.getFilesDir(),
                "plugins/" + aId + "/dex/classes.dex").isFile());
            com.meta.app.core.VersionReviews.Record recordA = reviews.get(aId);
            assertNotNull(recordA);
            assertEquals("A's approval must not be rewritten",
                "approved:" + hashA, recordA.status);
        } finally {
            SecurityReview.autoApproveForTest = false;
            cleanup(context, aId, goodId);
            reviews.remove(aId);
            deleteCounter(context, lineage, aCounter);
            deleteCounter(context, lineage, bCounter);
            deleteCounter(context, goodLineage, "i1j_good_counter");
        }
    }

    // ---------- issue #5l: a deleted restore target is never re-registered ----------

    /**
     * The boundary where the restore target's files are already gone while the
     * old journal is still visible (a process exit between the file cleanup and
     * the journal cancellation): the replay must refuse to register a hollow
     * shell and must not point the active pointer at it (issue #5 review round
     * 12). The seed leaves exactly that state for the harness.
     */
    @Test
    public void issue5l_seedDeletedRestoreTargetBoundary() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        MetaEngine cleaner = new MetaEngine(context);
        for (PluginArchive.Entry stale : archive.list()) {
            if (stale.id != null && stale.id.startsWith("plugin_i5")) {
                cleaner.deleteArchivedPlugin(stale.id);
            }
        }
        cleaner.destroy();
        String suffix = runSuffix();
        String curId = "plugin_i5lcur_" + suffix;
        String aId = "plugin_i5la_" + suffix;
        String bId = "plugin_i5lb_" + suffix;
        String curLineage = "lineage_i5lcur_" + suffix;
        String aLineage = "lineage_i5la_" + suffix;
        String bLineage = "lineage_i5lb_" + suffix;
        String curMarker = "I5LCUR" + suffix;
        String bMarker = "I5LB" + suffix;
        String bCounter = "i5l_b_counter";
        buildDex(context, curId, curLineage, okSrc(curMarker, "i5l_cur_counter"));
        buildDex(context, bId, bLineage, okSrc(bMarker, bCounter));
        archive.addFront(bId, "I5LB", "p", System.currentTimeMillis(), bLineage);
        archive.addFront(aId, "I5LA", "p", System.currentTimeMillis(), aLineage, bId);
        archive.addFront(curId, "I5LCur", "p", System.currentTimeMillis(), curLineage);
        setActive(context, curId, "I5LCur", "p", curLineage);
        PluginArchive.Entry aEntry = archive.find(aId);
        assertNotNull(aEntry);

        HostActivity host = bringUpHost();
        waitForMarker(host, curMarker, 60_000);

        // 1. A's rollback mounts (archive committed) but the ACTIVE write
        //    fails -> the journal still needs its active repair.
        MetaEngine.failActiveWriteForTest = true;
        try {
            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(aEntry));
            waitForMarker(host, bMarker, 60_000);
            waitFor(() -> counterValue(context, aLineage, bCounter) >= 1,
                15_000, "rollback build really mounted");
        } finally {
            MetaEngine.failActiveWriteForTest = false;
        }
        assertNotNull("The journal must be on disk",
            activePrefs(context).getString("pending_rollback_commit", null));

        // 2. The BOUNDARY: the restore target's entry AND files are already
        //    gone while the old journal is still visible (the process died
        //    between the file cleanup and the journal cancellation).
        archive.delete(bId);
        File bDir = new File(context.getFilesDir(), "plugins/" + bId);
        deleteRecursivelyForTest(bDir);
        org.junit.Assert.assertFalse("B's files must be gone", new File(context.getFilesDir(),
            "plugins/" + bId + "/dex/classes.dex").isFile());
        org.junit.Assert.assertNull("B's entry must be gone", archive.find(bId));
        assertNotNull("The stale journal must still be visible",
            activePrefs(context).getString("pending_rollback_commit", null));
        Thread.sleep(2000);
        // State left for the external harness: after a PID change B must NOT
        // be re-registered and the active pointer must not name it.
    }

    /** Test helper: recursive delete without touching production code. */
    private static void deleteRecursivelyForTest(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursivelyForTest(child);
                }
            }
        }
        file.delete();
    }

    // ---------- issue #5m: a deletion whose journal cancellation cannot be persisted is ABORTED ----------

    /**
     * The real delete entry with a failing journal cancellation: the whole
     * deletion must be aborted - entry, files, workspace/data and the active
     * pointer stay exactly as they are - so the old journal can never
     * resurrect the build over deleted data (issue #5 review round 13). The
     * seed leaves the state for the harness to verify after a PID change.
     */
    @Test
    public void issue5m_seedDeleteAbortedWhenJournalCannotBeCancelled() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        // Created BEFORE the journal exists, so its constructor cannot replay it.
        MetaEngine deleter = new MetaEngine(context);
        MetaEngine cleaner = new MetaEngine(context);
        for (PluginArchive.Entry stale : archive.list()) {
            if (stale.id != null && stale.id.startsWith("plugin_i5")) {
                cleaner.deleteArchivedPlugin(stale.id);
            }
        }
        cleaner.destroy();
        String suffix = runSuffix();
        String curId = "plugin_i5mcur_" + suffix;
        String aId = "plugin_i5ma_" + suffix;
        String bId = "plugin_i5mb_" + suffix;
        String curLineage = "lineage_i5mcur_" + suffix;
        String aLineage = "lineage_i5ma_" + suffix;
        String bLineage = "lineage_i5mb_" + suffix;
        String curMarker = "I5MCUR" + suffix;
        String bMarker = "I5MB" + suffix;
        String bCounter = "i5m_b_counter";
        buildDex(context, curId, curLineage, okSrc(curMarker, "i5m_cur_counter"));
        buildDex(context, bId, bLineage, okSrc(bMarker, bCounter));
        archive.addFront(bId, "I5MB", "p", System.currentTimeMillis(), bLineage);
        archive.addFront(aId, "I5MA", "p", System.currentTimeMillis(), aLineage, bId);
        archive.addFront(curId, "I5MCur", "p", System.currentTimeMillis(), curLineage);
        setActive(context, curId, "I5MCur", "p", curLineage);
        PluginArchive.Entry aEntry = archive.find(aId);
        assertNotNull(aEntry);

        HostActivity host = bringUpHost();
        waitForMarker(host, curMarker, 60_000);

        // 1. The rollback mounts (archive committed: B is the entry now) but
        //    the ACTIVE write fails -> the journal still needs its repair.
        MetaEngine.failActiveWriteForTest = true;
        try {
            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(aEntry));
            waitForMarker(host, bMarker, 60_000);
            waitFor(() -> counterValue(context, aLineage, bCounter) >= 1,
                15_000, "rollback build really mounted");
        } finally {
            MetaEngine.failActiveWriteForTest = false;
        }
        assertNotNull("The journal must be on disk",
            activePrefs(context).getString("pending_rollback_commit", null));

        // 2. A data marker for the entry's (last) lineage.
        File marker = new File(new File(context.getFilesDir(),
            "plugin_data/" + aLineage), "i5m_data_marker");
        marker.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(marker)) {
            out.write("marker".getBytes("UTF-8"));
        }

        // 3. The REAL delete entry with a failing journal cancellation.
        boolean deleted;
        MetaEngine.failJournalClearForTest = true;
        try {
            deleted = deleter.deleteArchivedPlugin(bId);
        } finally {
            MetaEngine.failJournalClearForTest = false;
        }
        org.junit.Assert.assertFalse("The deletion must be aborted", deleted);
        assertNotNull("B's entry must survive", archive.find(bId));
        assertTrue("B's DEX must survive", new File(context.getFilesDir(),
            "plugins/" + bId + "/dex/classes.dex").isFile());
        assertTrue("The data marker must survive", marker.isFile());
        assertNotNull("The journal must survive",
            activePrefs(context).getString("pending_rollback_commit", null));
        assertEquals("The active pointer must be untouched",
            curId, activePrefs(context).getString("active_plugin_id", ""));
        deleter.destroy();
        // The archive write goes through apply(): let it reach disk.
        Thread.sleep(2500);
        // State left for the external harness: after a PID change the journal
        // must still repair the active pointer, with B and its data intact.
    }
}
