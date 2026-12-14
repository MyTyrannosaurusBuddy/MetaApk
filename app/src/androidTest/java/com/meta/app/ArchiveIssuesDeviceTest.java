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
        + "%BODY%"
        + "    }\n"
        + "    public void onDestroy() {}\n"
        + "}\n";

    private static String okSrc(String marker) {
        return FIXTURE_SRC_TEMPLATE
            .replace("%MARKER%", marker)
            .replace("%BODY%", "        TextView tv = new TextView(c);\n"
                + "        tv.setText(\"" + marker + "\");\n"
                + "        container.addView(tv);\n");
    }

    /** A plugin that renders its marker and then throws: instantiable but not mountable. */
    private static String boomSrc(String marker) {
        return FIXTURE_SRC_TEMPLATE
            .replace("%MARKER%", marker)
            .replace("%BODY%", "        TextView tv = new TextView(c);\n"
                + "        tv.setText(\"" + marker + "\");\n"
                + "        container.addView(tv);\n"
                + "        throw new RuntimeException(\"fixture boom: " + marker + "\");\n");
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
        }
        startHost();
        return waitForHost("after am start");
    }

    /** Activity cold-start equivalent: finish the host, relaunch it via shell. */
    private static HostActivity relaunchHost(HostActivity old) throws Exception {
        return bringUpHost();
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
        String curMarker = "I1CUR" + suffix;
        String tgtMarker = "I1TGT" + suffix;
        try {
            buildDex(context, curId, curLineage, okSrc(curMarker));
            buildDex(context, tgtId, tgtLineage, okSrc(tgtMarker));
            buildDex(context, prevId, tgtLineage, okSrc(tgtMarker));
            String hash = SecurityReview.collectSources(
                Workspace.forLineage(context, tgtLineage)).sha256;

            archive.addFront(tgtId, "I1Tgt", "p", System.currentTimeMillis(), tgtLineage,
                prevId, "approved:" + hash);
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

            // COLD-START phase: relaunch the activity; the restore path
            // re-fronts the entry again and must STILL keep both fields.
            // The entry is deliberately kept until these assertions pass.
            HostActivity relaunched = relaunchHost(host);
            waitForMarker(relaunched, tgtMarker, 60_000);
            waitFor(() -> {
                PluginArchive.Entry e = archive.find(tgtId);
                return e != null && prevId.equals(e.prevId)
                    && ("approved:" + hash).equals(e.securityStatus);
            }, 15_000, "prevId/approval preserved after the relaunch restore");
            assertEquals("Active pointer after relaunch",
                tgtId, activePrefs(context).getString("active_plugin_id", ""));
        } finally {
            cleanup(context, tgtId, prevId, curId);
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
        try {
            buildDex(context, oldId, oldLineage, okSrc(oldMarker));
            buildDex(context, candId, candLineage, boomSrc(candMarker));
            buildDex(context, goodId, goodLineage, okSrc(goodMarker));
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

            // Switch to the candidate that fails inside onCreate: the host
            // must re-mount the OLD app (its UI really comes back).
            final HostActivity firstHost = host;
            onMain(() -> firstHost.switchToArchived(candEntry));
            waitForMarker(host, oldMarker, 60_000);

            // The failed candidate must NOT have been persisted as active.
            assertEquals("Active pointer must stay on the old app",
                oldId, activePrefs(context).getString("active_plugin_id", ""));
            // The old app's accumulated feedback must survive the failed switch.
            assertTrue("Feedback history must survive the failed switch",
                readFeedback(context).contains(seed));

            // Activity cold-start equivalent: the relaunch must still restore
            // the ORIGINAL app, not the failed candidate.
            HostActivity relaunched = relaunchHost(host);
            waitForMarker(relaunched, oldMarker, 60_000);

            // The host must not be stuck busy: another switch must work.
            final HostActivity secondHost = relaunched;
            onMain(() -> secondHost.switchToArchived(goodEntry));
            waitForMarker(relaunched, goodMarker, 60_000);
        } finally {
            cleanup(context, candId, goodId, oldId);
        }
    }

    // ---------- issue #3: parallel imports must both survive ----------

    @Test
    public void issue3_parallelImportsBothSurvive() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        int before = archive.list().size();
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
                    zip.write(("{\"version\":2,\"title\":\"Imp" + threadTag
                        + "\",\"prompt\":\"\"}").getBytes("UTF-8"));
                    zip.closeEntry();
                    zip.putNextEntry(new ZipEntry("workspace/src/DynamicPlugin.java"));
                    zip.write("class DynamicPlugin {}".getBytes("UTF-8"));
                    zip.closeEntry();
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
        // A concurrent "host" writer hammers the SAME serialization point the
        // host's archive writes go through (the class-level lock), so import
        // and host writes race over the same prefs file on-device.
        CountDownLatch writerDone = new CountDownLatch(1);
        AtomicInteger writerFailures = new AtomicInteger(0);
        final String scratchId = "plugin_i3scratch_" + System.currentTimeMillis();
        Thread writer = new Thread(() -> {
            try {
                PluginArchive w = new PluginArchive(context);
                for (int i = 0; i < 30; i++) {
                    w.addFront(scratchId, "Scratch", "p", System.currentTimeMillis(),
                        "lineage_i3scratch");
                    w.remove(scratchId);
                }
            } catch (Exception e) {
                writerFailures.incrementAndGet();
            } finally {
                writerDone.countDown();
            }
        }, "host-writer");
        t1.start();
        t2.start();
        writer.start();
        assertTrue("Imports did not finish", done.await(60, TimeUnit.SECONDS));
        assertTrue("Host writer did not finish", writerDone.await(60, TimeUnit.SECONDS));
        assertEquals("Both imports must succeed", 0, failures.get());
        assertEquals("Host writer must not fail", 0, writerFailures.get());
        assertEquals("Two distinct ids must be imported", 2, importedIds.size());

        // Both specific ids must be present in a FRESH archive instance, and
        // the scratch entry must be fully gone (all writer ops serialized).
        PluginArchive fresh = new PluginArchive(context);
        assertEquals(before + 2, fresh.list().size());
        for (String id : importedIds) {
            assertNotNull("Imported id must survive: " + id, fresh.find(id));
        }
        org.junit.Assert.assertNull("Scratch entry must not linger", fresh.find(scratchId));
        // Real process-restart persistence cannot run inside instrumentation
        // (it would kill the runner); it is verified on-device by shell:
        // force-stop the app, relaunch, and read the entries back.
        try {
            cleanup(context, importedIds.toArray(new String[0]));
        } catch (Exception ignored) {
            // Best-effort cleanup; the entries are harmless test residue.
        }
    }
}
