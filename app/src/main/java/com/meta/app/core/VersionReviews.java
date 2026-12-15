package com.meta.app.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.Map;

/**
 * Per-VERSION review records: which approval one specific plugin build
 * carries, whether that exact build really ran, and whether it has been
 * superseded by a newer build of the same app.
 *
 * <p>The archive entry only describes its CURRENT version, so the hidden
 * rollback version and superseded builds need records of their own: no load
 * path may derive an authorization from another version's state (issue #1
 * review round 7). Three things stay separate here:
 * <ul>
 *   <li><b>provenance</b> - whether the app came from a share package; an
 *       app-level property shared by its versions (see the archive entry);</li>
 *   <li><b>human acknowledgement</b> - the user confirmed running this app
 *       (archive entry {@code trusted});</li>
 *   <li><b>per-version approval</b> - this record: {@code status} +
 *       {@code ran} + {@code superseded}, never inherited by another build.</li>
 * </ul>
 */
public class VersionReviews {

    private static final String TAG = "VersionReviews";
    private static final String PREFS_NAME = "meta_version_reviews";
    private static final String KEY_REVIEWS = "reviews";
    private static final Type MAP_TYPE = new TypeToken<Map<String, Record>>() {}.getType();
    /** Class-level lock: every read-modify-write of the record map is serialized. */
    private static final Object LOCK = new Object();

    /** One version's own review state. */
    public static class Record {
        /**
         * null/"" = no foreign code in this build (local generation);
         * "pending" = foreign code that has NOT passed the model review;
         * "approved:<sha256>" = passed, bound to the reviewed sources;
         * "approved-historical" = approved in the past for its own sources,
         * which a newer build replaced, so it can no longer be re-verified.
         * Legacy derived statuses (e.g. "unverified") are never written any
         * more and are treated as "no verifiable approval" by the gate.
         */
        public String status;
        /** This exact build was really mounted at least once. */
        public boolean ran;
        /** A newer build of the same app replaced this one (its sources are gone). */
        public boolean superseded;
        /**
         * The status was written for THIS build id (a real per-build
         * approval). False for records derived from the archive entry mirror
         * (legacy migration): those keep the original acceptance boundary -
         * see mayLoadVersion.
         */
        public boolean evidenced;

        public Record() {}

        public Record(String status, boolean ran, boolean superseded) {
            this(status, ran, superseded, false);
        }

        public Record(String status, boolean ran, boolean superseded, boolean evidenced) {
            this.status = status;
            this.ran = ran;
            this.superseded = superseded;
            this.evidenced = evidenced;
        }
    }

    private final SharedPreferences prefs;
    private final Gson gson = new Gson();

    public VersionReviews(Context context) {
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private Map<String, Record> read() {
        String json = prefs.getString(KEY_REVIEWS, null);
        if (json == null || json.isEmpty()) {
            return new HashMap<>();
        }
        try {
            Map<String, Record> map = gson.fromJson(json, MAP_TYPE);
            return map != null ? map : new HashMap<>();
        } catch (Exception e) {
            Log.w(TAG, "Unreadable version reviews, starting empty", e);
            return new HashMap<>();
        }
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    private void write(Map<String, Record> map) {
        // commit() is intentional: an approval decision must be on disk before
        // any load path relies on it.
        prefs.edit().putString(KEY_REVIEWS, gson.toJson(map)).commit();
    }

    /** The record of one version, or null when this build has none. */
    public Record get(String versionId) {
        if (versionId == null || versionId.isEmpty()) {
            return null;
        }
        synchronized (LOCK) {
            return read().get(versionId);
        }
    }

    /** All version ids that currently carry a record. */
    public java.util.Set<String> ids() {
        synchronized (LOCK) {
            return new java.util.HashSet<>(read().keySet());
        }
    }

    /**
     * Writes one version's full record (replacing any previous one). An
     * explicit per-build write: the status belongs to THIS build id
     * ({@code evidenced = true}).
     */
    public void put(String versionId, String status, boolean ran, boolean superseded) {
        if (versionId == null || versionId.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            Map<String, Record> map = read();
            map.put(versionId, new Record(status, ran, superseded, true));
            write(map);
        }
    }

    /**
     * Marks a version as really mounted. When the build has no record yet,
     * one is created from {@code fallbackStatus} (the archive entry mirror)
     * so the first mount of a legacy version gets a record of its own.
     */
    public void markRan(String versionId, String fallbackStatus) {
        if (versionId == null || versionId.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            Map<String, Record> map = read();
            Record record = map.get(versionId);
            if (record == null) {
                record = new Record(fallbackStatus, true, false);
                map.put(versionId, record);
            } else {
                record.ran = true;
            }
            write(map);
        }
    }

    /**
     * Marks a version as replaced by a newer build of the same app. When the
     * build has no record yet, one is created from {@code fallbackStatus}
     * (the archive entry mirror) - WITHOUT run evidence: a legacy version we
     * never saw mount must not be assumed to have run (issue #1 review
     * round 9).
     */
    public void markSuperseded(String versionId, String fallbackStatus) {
        if (versionId == null || versionId.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            Map<String, Record> map = read();
            Record record = map.get(versionId);
            if (record == null) {
                record = new Record(fallbackStatus, false, true);
                map.put(versionId, record);
            } else {
                record.superseded = true;
            }
            write(map);
        }
    }

    /**
     * Downgrades a version to "approved-historical": it was approved in the
     * past for its own sources, which a newer build has replaced, so the
     * approval can no longer be re-verified. Only an existing approval is
     * downgraded - a version without one is left alone.
     */
    public void markHistorical(String versionId, String fallbackStatus) {
        if (versionId == null || versionId.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            Map<String, Record> map = read();
            Record record = map.get(versionId);
            String status = record != null ? record.status : fallbackStatus;
            if (status == null || !status.startsWith("approved:")) {
                return;
            }
            if (record == null) {
                record = new Record("approved-historical", false, true);
                map.put(versionId, record);
            } else {
                record.status = "approved-historical";
            }
            write(map);
        }
    }

    /** Drops a version's record (the build was deleted). */
    public void remove(String versionId) {
        if (versionId == null || versionId.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            Map<String, Record> map = read();
            if (map.remove(versionId) != null) {
                write(map);
            }
        }
    }
}
