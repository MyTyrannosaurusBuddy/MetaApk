package com.meta.app.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * App archive: each time a new app is generated, the previous active app is
 * moved into the archive, where the user can switch back to any entry, or
 * delete / reorder them.
 *
 * Only metadata is stored here (id / title / prompt / timestamp); the app
 * files remain under files/plugins/<id>/ and are cleaned up by MetaEngine
 * on deletion.
 */
public class PluginArchive {

    private static final String TAG = "PluginArchive";
    private static final String PREFS_NAME = "meta_plugin_archive";
    private static final String KEY_ENTRIES = "entries";
    private static final Type ENTRY_LIST_TYPE = new TypeToken<List<Entry>>() {}.getType();
    /**
     * CLASS-LEVEL lock, not per-instance: import threads each build their own
     * PluginArchive over the SAME prefs file, and per-instance synchronized
     * would let two read-modify-writes interleave and drop entries (issue #3).
     * All read-modify-write paths take this lock; SharedPreferences.apply()
     * updates the in-memory cache synchronously, so the next locked read sees
     * the previous write within this process.
     */
    private static final Object ARCHIVE_LOCK = new Object();

    /** A single archive entry. */
    public static class Entry {
        public String id;
        public String title;
        public String prompt;
        public long timestamp;
        /** Stable lineage ID shared by the app and its feedback revisions (used for cross-version data persistence). */
        public String lineage;
        /**
         * Hidden rollback pointer: the plugin id of the previous known-good
         * version, kept on disk but NOT listed. Used only as an automatic
         * fallback when the current version fails to load.
         */
        public String prevId;
        /**
         * Security review state for externally shared apps. null/"" means the
         * app was generated locally (trusted); "pending" means the code came
         * from a share package and has NOT passed the mandatory model review,
         * so it must not run; "approved" means the review passed and the code
         * was compiled locally afterwards.
         */
        public String securityStatus;
        /**
         * Human trust acknowledgement for externally shared apps: the user saw
         * the same-process/no-system-isolation notice and confirmed running it
         * (issue #4). Local apps are trusted by default; imported apps only
         * become trusted once the user acknowledges. No runnable entry
         * (shortcut / launch path) is published for an un-acknowledged import.
         */
        public boolean trusted;

        public Entry() {}

        public Entry(String id, String title, String prompt, long timestamp, String lineage) {
            this(id, title, prompt, timestamp, lineage, null);
        }

        public Entry(String id, String title, String prompt, long timestamp,
                     String lineage, String prevId) {
            this(id, title, prompt, timestamp, lineage, prevId, null);
        }

        public Entry(String id, String title, String prompt, long timestamp,
                     String lineage, String prevId, String securityStatus) {
            this.id = id;
            this.title = title;
            this.prompt = prompt;
            this.timestamp = timestamp;
            this.lineage = lineage;
            this.prevId = prevId;
            this.securityStatus = securityStatus;
        }
    }

    private final SharedPreferences prefs;
    private final Gson gson = new Gson();

    public PluginArchive(Context context) {
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** Returns all archive entries, newest first. */
    public List<Entry> list() {
        synchronized (ARCHIVE_LOCK) {
            String json = prefs.getString(KEY_ENTRIES, null);
            return parseEntries(json);
        }
    }

    /** Inserts a new entry at the front (newest first); an existing entry with the same id is removed first. */
    public void addFront(String id, String title, String prompt, long timestamp,
                         String lineage) {
        addFront(id, title, prompt, timestamp, lineage, null);
    }

    /** Inserts a new entry carrying a hidden rollback pointer to a previous version. */
    public void addFront(String id, String title, String prompt, long timestamp,
                         String lineage, String prevId) {
        addFront(id, title, prompt, timestamp, lineage, prevId, null);
    }

    /** Inserts a new entry carrying rollback pointer and security review state. */
    public void addFront(String id, String title, String prompt, long timestamp,
                         String lineage, String prevId, String securityStatus) {
        synchronized (ARCHIVE_LOCK) {
            List<Entry> entries = list();
            Entry created = new Entry(id, title, prompt, timestamp, lineage, prevId,
                securityStatus);
            // Local apps (no security status) are trusted by default; imported
            // apps start un-acknowledged. Re-fronting must preserve an already
            // acknowledged flag instead of recomputing it (issue #4).
            Entry previous = findEntry(entries, id);
            created.trusted = previous != null
                ? previous.trusted
                : (securityStatus == null || securityStatus.isEmpty());
            addFrontEntry(entries, created);
            save(entries);
        }
    }

    /** Updates the security review state of an entry (pending -> approved). */
    public void setSecurityStatus(String id, String status) {
        synchronized (ARCHIVE_LOCK) {
            List<Entry> entries = list();
            Entry entry = findEntry(entries, id);
            if (entry != null) {
                entry.securityStatus = status;
                save(entries);
            }
        }
    }

    /** Records the user's trust acknowledgement for an imported app (issue #4). */
    public void setTrusted(String id, boolean trusted) {
        synchronized (ARCHIVE_LOCK) {
            List<Entry> entries = list();
            Entry entry = findEntry(entries, id);
            if (entry != null) {
                entry.trusted = trusted;
                save(entries);
            }
        }
    }

    /** Returns the entry with the given id, or null. */
    public Entry find(String id) {
        synchronized (ARCHIVE_LOCK) {
            return findEntry(list(), id);
        }
    }

    /** Removes an entry and returns it. */
    public Entry remove(String id) {
        synchronized (ARCHIVE_LOCK) {
            List<Entry> entries = list();
            Entry removed = removeEntry(entries, id);
            save(entries);
            return removed;
        }
    }

    /** Deletes an entry (disk files are NOT cleaned up here; the caller is responsible). */
    public boolean delete(String id) {
        synchronized (ARCHIVE_LOCK) {
            List<Entry> entries = list();
            boolean removed = removeEntry(entries, id) != null;
            if (removed) {
                save(entries);
            }
            return removed;
        }
    }

    /** Moves an entry up (delta&lt;0) or down (delta&gt;0). */
    public boolean move(String id, int delta) {
        synchronized (ARCHIVE_LOCK) {
            List<Entry> entries = list();
            boolean moved = moveEntry(entries, id, delta);
            if (moved) {
                save(entries);
            }
            return moved;
        }
    }

    // ---------- Pure logic (unit-testable) ----------

    static void addFrontEntry(List<Entry> entries, Entry entry) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entry.id.equals(entries.get(i).id)) {
                entries.remove(i);
            }
        }
        entries.add(0, entry);
    }

    static Entry removeEntry(List<Entry> entries, String id) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).id.equals(id)) {
                return entries.remove(i);
            }
        }
        return null;
    }

    static Entry findEntry(List<Entry> entries, String id) {
        for (Entry entry : entries) {
            if (entry.id.equals(id)) {
                return entry;
            }
        }
        return null;
    }

    static boolean moveEntry(List<Entry> entries, String id, int delta) {
        int index = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).id.equals(id)) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            return false;
        }
        int target = index + delta;
        if (target < 0 || target >= entries.size()) {
            return false;
        }
        Collections.swap(entries, index, target);
        return true;
    }

    static String serializeEntries(List<Entry> entries) {
        return new Gson().toJson(entries);
    }

    static List<Entry> parseEntries(String json) {
        if (json == null || json.trim().isEmpty()) {
            return new ArrayList<>();
        }
        try {
            List<Entry> entries = new Gson().fromJson(json, ENTRY_LIST_TYPE);
            return entries != null ? entries : new ArrayList<>();
        } catch (Exception e) {
            // Corrupted archive data: reset to an empty list; the caller decides whether to warn.
            return new ArrayList<>();
        }
    }

    /**
     * Test-only probe for deterministic concurrency coverage: when set, it
     * runs INSIDE the archive lock right before the actual write and receives
     * the writing thread plus the entry list about to be written, so device
     * tests can identify WHICH write is committing, hold the lock for a
     * designated write and prove another writer is blocked at the same
     * boundary (issue #3 review rounds 5/6). Always null in production - no
     * effect.
     */
    public static volatile java.util.function.BiConsumer<Thread, List<Entry>> lockProbe;

    /**
     * Test-only: the next commitRollback reports a failure without writing
     * (issue #5 round 7). Targeted on purpose - a generic "next save fails"
     * hook would be consumed by the switch flow's other archive writes.
     */
    public static volatile boolean failCommitRollbackForTest;

    /**
     * Atomic, DURABLE rollback commit: drops the failed entry, writes the
     * restored version as the entry with ITS OWN review state and applies the
     * user's acknowledgement - all in ONE locked, synchronous write, so no
     * intermediate archive state exists and the caller can rely on the result
     * before it writes the active pointer (issue #5 review round 7).
     *
     * @return true when the write reached disk
     */
    public boolean commitRollback(String removedId, String restoredId, String title,
                                  String prompt, long timestamp, String lineage,
                                  String security, boolean trusted) {
        synchronized (ARCHIVE_LOCK) {
            List<Entry> entries = list();
            if (removedId != null && !removedId.isEmpty() && !removedId.equals(restoredId)) {
                removeEntry(entries, removedId);
            }
            Entry created = new Entry(restoredId, title, prompt, timestamp, lineage, null,
                security);
            created.trusted = trusted;
            addFrontEntry(entries, created);
            java.util.function.BiConsumer<Thread, List<Entry>> probe = lockProbe;
            if (probe != null) {
                probe.accept(Thread.currentThread(), entries);
            }
            if (failCommitRollbackForTest) {
                failCommitRollbackForTest = false;
                Log.e(TAG, "FAULT-INJECTION: rollback archive write failed");
                return false;
            }
            boolean success = prefs.edit()
                .putString(KEY_ENTRIES, serializeEntries(entries))
                .commit();
            Log.i(TAG, "Rollback archive committed removed=" + removedId
                + " restored=" + restoredId + " success=" + success);
            return success;
        }
    }

    private void save(List<Entry> entries) {
        // apply(), not commit(): the archive list is the only data structure
        // that grows without bound and gets serialized on the main thread
        // (switch/generate/delete). The active-plugin and pending-task prefs
        // keep commit() because crash consistency matters there; an archive
        // entry at most becomes an orphaned dir that the next launch sweeps.
        java.util.function.BiConsumer<Thread, List<Entry>> probe = lockProbe;
        if (probe != null) {
            probe.accept(Thread.currentThread(), entries);
        }
        prefs.edit()
            .putString(KEY_ENTRIES, serializeEntries(entries))
            .apply();
        Log.i(TAG, "Save archive entries count=" + entries.size());
    }
}
