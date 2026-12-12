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

    @Test
    public void issue1_switchKeepsPrevIdAndSecurityStatus() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PluginArchive archive = new PluginArchive(context);
        // A donor for a valid dex.
        PluginArchive.Entry donor = null;
        for (PluginArchive.Entry e : archive.list()) {
            if (new File(context.getFilesDir(), "plugins/" + e.id + "/dex/classes.dex").isFile()) {
                donor = e;
                break;
            }
        }
        org.junit.Assume.assumeTrue("No archived app with a dex", donor != null);

        String targetId = "plugin_i1target";
        String prevId = "plugin_i1prev";
        String lineage = "lineage_i1test";
        copyDex(context, donor, targetId);
        copyDex(context, donor, prevId);
        archive.addFront(targetId, "I1Target", "p", System.currentTimeMillis(), lineage,
            prevId, "approved:deadbeef");
        setActive(context, prevId, "I1Prev", "p", lineage);

        MetaEngine engine = new MetaEngine(context);
        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger outcome = new AtomicInteger(0);
        engine.switchToArchivedPlugin(targetId, new MetaEngine.RestoreCallback() {
            @Override public void onStatusUpdate(String status) { }
            @Override public void onPlugin(PluginContract plugin) {
                // Mount succeeded: the host would now call markPluginActive.
                engine.markPluginActive(plugin, null);
                outcome.set(1);
                done.countDown();
            }
            @Override public void onError(String message) {
                outcome.set(2);
                done.countDown();
            }
        });
        assertTrue("Switch did not finish", done.await(60, TimeUnit.SECONDS));
        assertEquals(1, outcome.get());

        PluginArchive.Entry after = archive.find(targetId);
        assertNotNull(after);
        assertEquals("prevId must survive the post-mount re-front", prevId, after.prevId);
        assertEquals("securityStatus must survive the post-mount re-front",
            "approved:deadbeef", after.securityStatus);
        engine.destroy();
        archive.delete(targetId);
        archive.delete(prevId);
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
        Runnable importer = () -> {
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try (ZipOutputStream zip = new ZipOutputStream(bos)) {
                    zip.putNextEntry(new ZipEntry("meta.json"));
                    zip.write(("{\"version\":2,\"title\":\"Imp\" + "
                        + Thread.currentThread().getName() + "\",\"prompt\":\"\"}")
                        .getBytes("UTF-8"));
                    zip.closeEntry();
                    zip.putNextEntry(new ZipEntry("workspace/src/DynamicPlugin.java"));
                    zip.write("class DynamicPlugin {}".getBytes("UTF-8"));
                    zip.closeEntry();
                }
                SharePackage.importInto(context, new ByteArrayInputStream(bos.toByteArray()),
                    new SharePackage.ImportCallback() {
                        @Override public void onImported(PluginArchive.Entry entry) {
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
        int after = new PluginArchive(context).list().size();
        assertEquals("Both imported entries must survive", before + 2, after);
    }
}
