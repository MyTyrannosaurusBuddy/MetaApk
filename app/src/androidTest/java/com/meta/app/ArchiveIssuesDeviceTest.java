package com.meta.app;

import android.content.Context;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.meta.app.core.MetaEngine;
import com.meta.app.core.PluginArchive;
import com.meta.app.core.PluginContract;
import com.meta.app.core.SharePackage;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Device regressions for review issues #1/#2/#3:
 * #1 switching/restoring must keep prevId + securityStatus through the
 *    post-mount markPluginActive re-front;
 * #2 a constructible-but-unmountable candidate must NOT become the active
 *    pointer (the old app stays active);
 * #3 parallel imports must both survive (archive writes are class-locked).
 */
@RunWith(AndroidJUnit4.class)
public class ArchiveIssuesDeviceTest {

    private static String activeId(Context context) {
        return context.getSharedPreferences("meta_active_plugin", Context.MODE_PRIVATE)
            .getString("active_plugin_id", "");
    }

    private static void setActive(Context context, String id, String title, String prompt,
                                  String lineage) {
        context.getSharedPreferences("meta_active_plugin", Context.MODE_PRIVATE)
            .edit()
            .putString("active_plugin_id", id)
            .putString("active_plugin_title", title)
            .putString("active_plugin_prompt", prompt)
            .putString("active_plugin_lineage", lineage)
            .commit();
    }

    private static File copyDex(Context context, PluginArchive.Entry donor, String targetId)
        throws Exception {
        File from = new File(context.getFilesDir(),
            "plugins/" + donor.id + "/dex/classes.dex");
        File to = new File(context.getFilesDir(), "plugins/" + targetId + "/dex/classes.dex");
        to.getParentFile().mkdirs();
        try (FileInputStream in = new FileInputStream(from);
             FileOutputStream out = new FileOutputStream(to)) {
            byte[] buffer = new byte[16384];
            int len;
            while ((len = in.read(buffer)) > 0) {
                out.write(buffer, 0, len);
            }
        }
        return to;
    }

    private static final String SELF_SRC = ""
        + "package com.meta.plugin;\n"
        + "import android.content.Context;\n"
        + "import android.view.ViewGroup;\n"
        + "import android.widget.TextView;\n"
        + "import com.meta.app.core.PluginContract;\n"
        + "import com.meta.app.bridge.ApiBridge;\n"
        + "public class DynamicPlugin implements PluginContract {\n"
        + "    public String getTitle() { return \"Issue1Fixture\"; }\n"
        + "    public void onCreate(Context c, ViewGroup container, ApiBridge bridge) {\n"
        + "        TextView tv = new TextView(c);\n"
        + "        tv.setText(\"fixture\");\n"
        + "        container.addView(tv);\n"
        + "    }\n"
        + "    public void onDestroy() {}\n"
        + "}\n";

    /** Compiles SELF_SRC into plugins/<id>/dex from the given source dir. */
    private static void buildSelfDex(Context context, String pluginId, java.io.File srcDir)
        throws Exception {
        java.io.File src = new java.io.File(srcDir, "DynamicPlugin.java");
        src.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(src)) {
            out.write(SELF_SRC.getBytes("UTF-8"));
        }
        com.meta.app.core.CodeCompiler compiler = new com.meta.app.core.CodeCompiler(context);
        com.meta.app.core.CodeCompiler.CompileResult compile =
            compiler.compileWorkspace(pluginId, srcDir);
        assertTrue("Self fixture must compile: " + compile.errorMessage, compile.success);
        com.meta.app.core.DexTransformer transformer =
            new com.meta.app.core.DexTransformer(context);
        com.meta.app.core.DexTransformer.TransformResult transform =
            transformer.transform(pluginId, compile.classesDir);
        assertTrue("Self fixture dex transform failed: " + transform.errorMessage,
            transform.success);
    }

    @Test
    public void issue1_switchKeepsPrevIdAndSecurityStatus() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        // Bring the real host to the foreground so switchViaRealHost can find
        // a resumed HostActivity (this test drives the REAL mount path).
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .getUiAutomation()
            .executeShellCommand("am start -n com.meta.app/.ui.HostActivity");
        long hostDeadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < hostDeadline) {
            if (findResumedHostLocal() != null) {
                break;
            }
            Thread.sleep(500);
        }
        if (findResumedHostLocal() == null) {
            throw new AssertionError("Host activity did not come to the foreground");
        }

        // Self-contained fixture: real source, real compiled dex, real
        // review hash computed over the SAME source the entry references.
        String targetId = "plugin_i1target";
        String prevId = "plugin_i1prev";
        String lineage = "lineage_i1test";
        com.meta.app.core.Workspace workspace =
            com.meta.app.core.Workspace.forLineage(context, lineage);
        buildSelfDex(context, targetId, workspace.getSrcDir());
        buildSelfDex(context, prevId, workspace.getSrcDir());
        String hash = com.meta.app.core.SecurityReview.collectSources(workspace).sha256;

        archive.addFront(targetId, "I1Target", "p", System.currentTimeMillis(), lineage,
            prevId, "approved:" + hash);

        // Real host mount: drive the real HostActivity switch path.
        android.app.Instrumentation instr = InstrumentationRegistry.getInstrumentation();
        com.meta.app.core.PluginArchive.Entry entry = archive.find(targetId);
        assertNotNull(entry);
        switchViaRealHost(context, entry);

        // After a real mount the re-front must keep both fields.
        PluginArchive.Entry after = archive.find(targetId);
        assertNotNull(after);
        assertEquals("prevId must survive the post-mount re-front", prevId, after.prevId);
        assertEquals("securityStatus must survive the post-mount re-front",
            "approved:" + hash, after.securityStatus);
        File prevDex = new File(context.getFilesDir(), "plugins/" + prevId + "/dex/classes.dex");
        assertTrue("Rollback dex must remain for the previous version", prevDex.isFile());

        // Cold-start restore check follows in a separate run of the app; the
        // persisted pointer is the target and the re-front above kept the
        // rollback chain + approval hash on disk.
        archive.delete(targetId);
        archive.delete(prevId);
    }

    /**
     * Drives the REAL HostActivity switch path (same process as the host):
     * posts switchToArchived on the main thread and waits until the persisted
     * active id becomes the target - which only happens after a real mount.
     */
    private static void switchViaRealHost(Context context, PluginArchive.Entry entry)
        throws Exception {
        final android.os.Handler main =
            new android.os.Handler(android.os.Looper.getMainLooper());
        final java.util.concurrent.CountDownLatch called =
            new java.util.concurrent.CountDownLatch(1);
        final Throwable[] failure = new Throwable[1];
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            main.post(() -> {
                if (called.getCount() == 0) {
                    return;
                }
                try {
                    com.meta.app.ui.HostActivity host = findResumedHostLocal();
                    if (host == null) {
                        return;
                    }
                    host.switchToArchived(entry);
                    called.countDown();
                } catch (Throwable t) {
                    failure[0] = t;
                    called.countDown();
                }
            });
            if (called.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                break;
            }
        }
        if (called.getCount() != 0) {
            throw new AssertionError("Host activity not resumed for the switch");
        }
        if (failure[0] != null) {
            throw new AssertionError("switchToArchived failed", failure[0]);
        }
        // A real mount persists the target as active only via markPluginActive.
        long awaitDeadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < awaitDeadline) {
            if (entry.id.equals(activeId(context))) {
                return;
            }
            Thread.sleep(500);
        }
        throw new AssertionError("Active pointer did not reach " + entry.id
            + " (real mount did not happen?)");
    }

    private static com.meta.app.ui.HostActivity findResumedHostLocal() {
        java.util.Collection<android.app.Activity> activities =
            androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
                .getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED);
        for (android.app.Activity activity : activities) {
            if (activity instanceof com.meta.app.ui.HostActivity) {
                return (com.meta.app.ui.HostActivity) activity;
            }
        }
        return null;
    }

    @Test
    public void issue2_failedMountKeepsOldActive() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        PluginArchive.Entry donor = null;
        for (PluginArchive.Entry e : archive.list()) {
            if (new File(context.getFilesDir(), "plugins/" + e.id + "/dex/classes.dex").isFile()) {
                donor = e;
                break;
            }
        }
        org.junit.Assume.assumeTrue("No archived app with a dex", donor != null);

        String oldId = donor.id;
        String candidateId = "plugin_i2cand";
        String lineage = "lineage_i2test";
        copyDex(context, donor, candidateId);
        archive.addFront(candidateId, "I2Cand", "p", System.currentTimeMillis(), lineage);
        setActive(context, oldId, donor.title, donor.prompt, donor.lineage);

        MetaEngine engine = new MetaEngine(context);
        CountDownLatch done = new CountDownLatch(1);
        final PluginContract[] candidate = new PluginContract[1];
        engine.switchToArchivedPlugin(candidateId, new MetaEngine.RestoreCallback() {
            @Override public void onStatusUpdate(String status) { }
            @Override public void onPlugin(PluginContract plugin) {
                candidate[0] = plugin;
                done.countDown();
            }
            @Override public void onError(String message) { done.countDown(); }
        });
        assertTrue("Switch did not finish", done.await(60, TimeUnit.SECONDS));
        assertNotNull("Candidate must load", candidate[0]);

        // Simulate the host mount failing after load: the inject path calls
        // abortPendingPlugin on failure. The persisted pointer must still be
        // the OLD app and the in-memory foreground must roll back to it.
        engine.abortPendingPlugin(candidate[0]);
        assertEquals("Persisted active pointer must stay the old app",
            oldId, activeId(context));
        assertEquals("In-memory foreground must roll back to the old app",
            oldId, engine.getActivePluginId());
        engine.destroy();
        archive.delete(candidateId);
    }

    @Test
    public void issue3_parallelImportsBothSurvive() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        int before = archive.list().size();
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger failures = new AtomicInteger(0);
        final java.util.List<String> importedIds =
            java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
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
        t1.start();
        t2.start();
        assertTrue("Imports did not finish", done.await(60, TimeUnit.SECONDS));
        assertEquals("Both imports must succeed", 0, failures.get());
        assertEquals("Two distinct ids must be imported", 2, importedIds.size());

        // Both specific ids must be present in a FRESH archive instance.
        PluginArchive fresh = new PluginArchive(context);
        assertEquals(before + 2, fresh.list().size());
        for (String id : importedIds) {
            assertNotNull("Imported id must survive: " + id, fresh.find(id));
        }
        // Persistence across a real process restart is exercised separately
        // (the test runner cannot restart the app process in-place); the
        // entries above are already committed through apply()'s disk write.
    }
}
