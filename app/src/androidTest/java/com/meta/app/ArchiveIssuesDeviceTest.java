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
            // carrying NO further rollback pointer and KEEPING the failed
            // entry's security state.
            waitFor(() -> archive.find(tgtId) == null && archive.find(prevId) != null,
                15_000, "archive committed the rollback");
            PluginArchive.Entry prevEntry = archive.find(prevId);
            assertNotNull(prevEntry);
            org.junit.Assert.assertNull("Restored version carries no further pointer",
                prevEntry.prevId);
            // The previous version's own approval cannot be verified: it must
            // be "unverified" - recognisably imported, allowed to load, but
            // never inheriting the current version's hash (issue #1 review
            // rounds 5/6).
            assertEquals("Restored imported version carries no verifiable approval",
                "unverified", prevEntry.securityStatus);
            assertTrue("User trust acknowledgement must carry over", prevEntry.trusted);
            assertEquals("Active pointer must be the restored version",
                prevId, activePrefs(context).getString("active_plugin_id", ""));
        } finally {
            cleanup(context, tgtId, prevId, curId);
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
        // Start gate: the two import threads and the host-writer thread all
        // release together into their write phase (review round 4: previously
        // the threads were just started one after another with no guarantee
        // of same-field contention).
        final CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger failures = new AtomicInteger(0);
        // A Set collapses duplicates: size 2 proves two DISTINCT ids survived.
        final Set<String> importedIds = java.util.Collections.synchronizedSet(new HashSet<String>());
        Runnable importer = () -> {
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                String threadTag = Thread.currentThread().getName();
                try (ZipOutputStream zip = new ZipOutputStream(bos)) {
                    zip.putNextEntry(new ZipEntry("meta.json"));
                    zip.write(("{\"version\":2,\"title\":\"MetaApkTestImp" + threadTag
                        + "_" + suffix + "\",\"prompt\":\"\"}").getBytes("UTF-8"));
                    zip.closeEntry();
                    zip.putNextEntry(new ZipEntry("workspace/src/DynamicPlugin.java"));
                    zip.write("class DynamicPlugin {}".getBytes("UTF-8"));
                    zip.closeEntry();
                }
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
        Thread t1 = new Thread(importer, "A");
        Thread t2 = new Thread(importer, "B");
        // A concurrent "host" writer: released by the SAME gate, hammers the
        // shared serialization point while the imports run, then LEAVES a
        // host-write marker entry behind. No cleanup here: the two import ids
        // AND the marker are read back by the external harness after a real
        // process restart (PID change), then deleted through the app UI.
        CountDownLatch writerDone = new CountDownLatch(1);
        AtomicInteger writerFailures = new AtomicInteger(0);
        final String markerId = "plugin_i3hostmark_" + System.currentTimeMillis();
        // Identifiable writes: each import carries its OWN run-unique title,
        // so the probe can tell the two import writes apart from each other
        // and from the host write (issue #3 review round 6).
        final String titleA = "MetaApkTestImpA_" + suffix;
        final String titleB = "MetaApkTestImpB_" + suffix;
        final Thread writer = new Thread(() -> {
            try {
                if (!gate.await(30, TimeUnit.SECONDS)) {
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
        // Deterministic contention AT THE WRITE BOUNDARY (review rounds 5/6):
        // the probe runs INSIDE the archive lock right before the real write
        // and can tell WHICH write it is (the write that introduces a title
        // belongs to that import; the host thread is identified by identity).
        // Import A's write HOLDS the lock until the test releases it, and the
        // designated host-writer thread is started while the lock is held: it
        // must end up BLOCKED inside PluginArchive.addFront. No fixed sleep
        // windows, no "any blocked thread" guesswork.
        final CountDownLatch holderInside = new CountDownLatch(1);
        final CountDownLatch releaseHolder = new CountDownLatch(1);
        final Set<String> observedRoles =
            java.util.Collections.synchronizedSet(new HashSet<String>());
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
        try {
            try {
                t1.start();
                t2.start();
                gate.countDown();
                assertTrue("Import A never reached the archive write boundary",
                    holderInside.await(30, TimeUnit.SECONDS));
                // Import A's write holds the archive lock right now.
                writer.start();
                boolean blockedInAddFront = false;
                long deadline = System.currentTimeMillis() + 15_000;
                while (System.currentTimeMillis() < deadline && !blockedInAddFront) {
                    if (writer.getState() == Thread.State.BLOCKED) {
                        for (StackTraceElement el : writer.getStackTrace()) {
                            if (el.getClassName().contains("PluginArchive")
                                    && "addFront".equals(el.getMethodName())) {
                                blockedInAddFront = true;
                                break;
                            }
                        }
                    }
                    if (!blockedInAddFront) {
                        Thread.sleep(100);
                    }
                }
                assertTrue("The designated host writer must be BLOCKED inside "
                    + "PluginArchive.addFront while import A holds the lock (state="
                    + writer.getState() + ")", blockedInAddFront);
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
            // same boundary.
            assertTrue("Import A write must be observed at the boundary: " + observedRoles,
                observedRoles.contains("importA"));
            assertTrue("Import B write must be observed at the boundary: " + observedRoles,
                observedRoles.contains("importB"));
            assertTrue("Host write must be observed at the boundary: " + observedRoles,
                observedRoles.contains("host"));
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
            assertEquals("Provenance stays imported, but no approval is inherited",
                "unverified", revisedEntry.securityStatus);
            assertTrue("The user acknowledgement must carry over", revisedEntry.trusted);

            // Relaunch: the revised version may load (unverified) and the
            // metadata survives.
            HostActivity relaunched = relaunchHost(host);
            waitForMarker(relaunched, newMarker, 60_000);
            PluginArchive.Entry afterRelaunch = archive.find(newId);
            assertNotNull(afterRelaunch);
            assertEquals("unverified", afterRelaunch.securityStatus);
            assertTrue(afterRelaunch.trusted);
        } finally {
            cleanup(context, newId, oldId);
            deleteCounter(context, lineage, "i1d_old_counter");
            deleteCounter(context, lineage, "i1d_new_counter");
        }
    }

    // ---------- issue #5 seeds: interrupted rollback commit, repaired on the next start ----------

    /**
     * Shared setup for the two fault-injection seeds (issue #5): a real
     * rollback mount whose commit is interrupted at the requested step. A
     * process exit at that point leaves exactly this on-disk state, which the
     * external harness then verifies is repaired on the next start (PID
     * change) BEFORE the orphan sweep.
     */
    private void seedInterruptedRollback(int crashPoint, String tag) throws Exception {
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
        // at the requested step.
        MetaEngine.rollbackCommitCrashPoint = crashPoint;
        try {
            final HostActivity switchHost = host;
            onMain(() -> switchHost.switchToArchived(tgtEntry));
            waitForMarker(host, prevMarker, 60_000);
            waitFor(() -> counterValue(context, tgtLineage, prevCounter) >= 1,
                15_000, "rollback version really mounted");
        } finally {
            MetaEngine.rollbackCommitCrashPoint = 0;
        }

        // Mid-state: the journal is durable, the archive is only partially
        // rewritten and the active pointer still names the PRE-SWITCH app
        // (a switch never persists the candidate before the mount).
        String journal = activePrefs(context).getString("pending_rollback_commit", null);
        assertNotNull("The rollback journal must survive the interruption", journal);
        assertTrue("Journal must name the restored version: " + journal,
            journal.contains(prevId));
        org.junit.Assert.assertNull("The failed current entry is already removed",
            archive.find(tgtId));
        assertEquals("The active pointer must still name the pre-switch app",
            curId, activePrefs(context).getString("active_plugin_id", ""));
        if (crashPoint == MetaEngine.CRASH_AFTER_REMOVE) {
            org.junit.Assert.assertNull("The restored entry must not be listed yet",
                archive.find(prevId));
        } else {
            PluginArchive.Entry partial = archive.find(prevId);
            assertNotNull("The restored entry is already listed", partial);
            assertTrue("Its acknowledgement is not applied yet", !partial.trusted);
        }
        // State left in place for the external harness: force-stop + am start
        // (PID change) must repair it BEFORE the orphan sweep.
    }

    @Test
    public void issue5a_seedCrashAfterRemove() throws Exception {
        seedInterruptedRollback(MetaEngine.CRASH_AFTER_REMOVE, "a");
    }

    @Test
    public void issue5b_seedCrashAfterAddBeforeActive() throws Exception {
        seedInterruptedRollback(MetaEngine.CRASH_AFTER_ADD, "b");
    }
}
