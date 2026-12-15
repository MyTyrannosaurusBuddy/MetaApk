package com.meta.app.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateInterpolator;
import android.widget.*;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.meta.app.R;
import com.meta.app.bridge.ApiBridge;
import com.meta.app.config.LlmConfig;
import com.meta.app.BuildConfig;
import com.meta.app.core.MetaEngine;
import com.meta.app.core.PluginArchive;
import com.meta.app.core.PluginContract;
import com.meta.app.core.PluginDataContext;
import com.meta.app.core.PluginRuntimeGuard;
import com.meta.app.core.SharePackage;
import com.meta.app.core.UpdateChecker;
import com.meta.app.core.WebFetch;
import com.meta.app.inject.ActivityInjector;

import java.io.File;
import java.io.InputStream;

/**
 * Host shell Activity - provides the input box + the plugin display area.
 * Contains no business logic itself; it only:
 * 1. Receives user input
 * 2. Delegates processing to MetaEngine
 * 3. Injects the dynamic plugin into pluginContainer
 */
public class HostActivity extends AppCompatActivity
    implements ArchiveDialogController.Host {

    private static final String TAG = "HostActivity";
    /** Launcher-shortcut extra: the archive id of the app to open directly. */
    public static final String EXTRA_OPEN_PLUGIN_ID = "open_plugin_id";

    private FrameLayout contentArea;
    private SafePluginContainer pluginContainer;
    /** The real canvas size (content area measured with the IME closed); the
     *  agent preview uses it so what the model sees is what the user gets. */
    private int cachedCanvasWidth;
    private int cachedCanvasHeight;
    private TextView statusText;
    private EditText inputField;
    private Button sendBtn;
    private Button stopBtn;
    private TextView titleText;
    private ThrottledProgressBar progressBar;
    private ScrollView logScroll;
    private TextView logText;
    private ImageButton archiveBtn;
    private ImageButton newAppBtn;
    /**
     * Tool mode: the app was opened from a launcher shortcut for ONE tool.
     * The platform chrome (new app, archive) is hidden; settings/project
     * files/improve stay. Entering without the shortcut extra restores the
     * full platform view.
     */
    private boolean toolMode;

    private ActivityInjector injector;
    private ApiBridge apiBridge;
    private MetaEngine metaEngine;
    private ArchiveDialogController archiveController;
    private WorkspaceFileDialogController projectFilesController;
    private PreviewScreen previewScreen;
    private String lastIntent;
    /**
     * Input mode: false = the input describes a brand-new app (Generate),
     * true = the input improves the current app in place (Revise). The + key
     * resets to the new-app mode; every successful attach switches to the
     * revise mode.
     */
    private boolean improveMode;

    /**
     * High-level host state machine. All user-initiated operations check the
     * current state, so generation/restore/switch flows can never interleave.
     */
    private enum HostState { IDLE, GENERATING, RESTORING, SWITCHING }

    private HostState state = HostState.IDLE;
    /**
     * One-shot guard for the failed-switch rollback: the first mount failure
     * of a switch attempts ONE re-mount of the previous app; if that re-mount
     * also fails, the catch drops through to the error UI instead of
     * re-mounting itself forever (issue #2 review round 3). Cleared on the
     * re-mount's success and on any switch load error.
     */
    private boolean switchRollbackAttempted;
    /**
     * The automatic recovery of the approved persisted version after a failed
     * candidate mount is the TERMINAL phase of the same switch: when it also
     * fails, the failure is reported and nothing is re-opened - re-opening
     * would review and build the same candidate again (issue #1 round 12).
     */
    private boolean candidateRecoveryActive;
    /** Whether the current app was swept into the archive animation at generation start (restored on failure/cancel). */
    private boolean pluginDetachedForGeneration;
    private boolean agentPreviewActive;
    /** Guard against double-tapping the share action while packaging runs. */
    private boolean sharingPackage;
    /** Hidden browser engine backing the agent's web_search tool. */
    private android.webkit.WebView searchWebView;
    private final StringBuilder previewErrors = new StringBuilder();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildHostLayout();

        apiBridge = new ApiBridge(this);
        apiBridge.setPermissionRequester(this::requestPluginPermissions);
        injector = new ActivityInjector(this);
        metaEngine = new MetaEngine(this);
        archiveController = new ArchiveDialogController(this, metaEngine, this);
        projectFilesController = new WorkspaceFileDialogController(this, metaEngine);
        installBackPressHandler();
        // Plugin runtime errors must not crash; they are uniformly fed back to the model for regeneration
        PluginRuntimeGuard.setListener(this, this::onPluginRuntimeError);

        // Launcher-shortcut entry (pinToLauncher): open the requested app
        // directly. It takes priority over restore/pending-resume - the user
        // tapped an icon meaning "open THIS app". A persisted pending task
        // is left untouched and resumes on the next normal launch.
        if (!handleOpenPluginIntent(getIntent())) {
            // Cold start order matters: a persisted generation task must
            // resume ALONE (never in parallel with the active-app restore,
            // whose late callbacks would clobber the generation UI). When a
            // pending task exists it owns this launch; the active app is
            // restored on a later launch or after the task resolves.
            if (!resumePendingTaskIfAny()) {
                if (!tryRestoreActivePlugin()) {
                    showInitialStatus();
                }
            }
        }
        handleSharedAppIntent(getIntent());
        updateLauncherShortcuts();
        maybeCheckForUpdate();
    }

    // ---------- Self-update (GitHub releases) ----------

    /** Once per calendar day on a cold start: check for a newer release. */
    private void maybeCheckForUpdate() {
        // Debug-only test channel: `am start ... --ez meta_debug_force_update true`
        // forces the "update available" flow regardless of versions.
        boolean force = BuildConfig.DEBUG && getIntent() != null
            && getIntent().getBooleanExtra("meta_debug_force_update", false);
        android.content.SharedPreferences prefs =
            getSharedPreferences("meta_update", MODE_PRIVATE);
        String today = new java.text.SimpleDateFormat("yyyyMMdd",
            java.util.Locale.ROOT).format(new java.util.Date());
        if (!force && today.equals(prefs.getString("last_check_day", ""))) {
            return;
        }
        // apply() is fine for the once-a-day check stamp: losing a rare
        // duplicate check to a crash costs nothing.
        prefs.edit().putString("last_check_day", today).apply();
        UpdateChecker.check(force, new UpdateChecker.Callback() {
            @Override
            public void onUpdate(UpdateChecker.Update update) {
                runOnUiThread(() -> showUpdateDialog(update));
            }

            @Override
            public void onNoUpdate() {
                // Nothing to do; a quiet cold start is the goal.
            }

            @Override
            public void onError(String message) {
                Log.w(TAG, "Update check failed: " + message);
            }
        });
    }

    private void showUpdateDialog(final UpdateChecker.Update update) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        String notes = update.notes != null && !update.notes.trim().isEmpty()
            ? (update.notes.length() > 400
                ? update.notes.substring(0, 400) + "…" : update.notes)
            : getString(R.string.update_available_message);
        new android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_available_title, update.version))
            .setMessage(notes)
            .setPositiveButton(R.string.update_now, (dialog, which) -> downloadAndInstall(update))
            .setNegativeButton(R.string.update_later, null)
            .show();
    }

    private void downloadAndInstall(final UpdateChecker.Update update) {
        setStatusText(getString(R.string.update_downloading), R.color.accent);
        new Thread(() -> {
            java.io.File dir = new java.io.File(getCacheDir(), "update");
            dir.mkdirs();
            java.io.File apk = new java.io.File(dir, "app-update.apk");
            StringBuilder err = new StringBuilder();
            byte[] data = WebFetch.fetchBinary(update.downloadUrl, err);
            if (data == null) {
                runOnUiThread(() -> setStatusText(
                    getString(R.string.update_download_failed, err.toString()),
                    R.color.error));
                return;
            }
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(apk)) {
                out.write(data);
            } catch (java.io.IOException e) {
                runOnUiThread(() -> setStatusText(
                    getString(R.string.update_download_failed, e.getMessage()),
                    R.color.error));
                return;
            }
            runOnUiThread(() -> installApk(apk));
        }, "UpdateDownload").start();
    }

    private void installApk(java.io.File apk) {
        if (!getPackageManager().canRequestPackageInstalls()) {
            toast(R.string.update_need_install_permission);
            try {
                startActivity(new Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                Log.w(TAG, "Cannot open unknown-app-sources settings", e);
            }
            return;
        }
        try {
            android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(
                this, getPackageName() + ".share", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "Cannot launch installer", e);
            toast(R.string.update_install_failed);
        }
    }

    /**
     * Opens the app requested by a launcher shortcut. Returns true when the
     * intent named an app (whether or not it could be opened).
     */
    private boolean handleOpenPluginIntent(Intent intent) {
        if (intent == null || metaEngine == null) {
            return false;
        }
        String pluginId = intent.getStringExtra(EXTRA_OPEN_PLUGIN_ID);
        if (pluginId == null || pluginId.isEmpty()) {
            return false;
        }
        intent.removeExtra(EXTRA_OPEN_PLUGIN_ID);
        PluginArchive.Entry entry = metaEngine.getArchivedPlugin(pluginId);
        if (entry == null) {
            setStatusText(getString(R.string.pin_app_missing), R.color.error);
            showInitialStatus();
            return true;
        }
        switchToArchived(entry);
        setToolMode(true);
        return true;
    }

    /** Shows/hides the platform chrome depending on the entry mode. */
    private void setToolMode(boolean toolMode) {
        this.toolMode = toolMode;
        if (newAppBtn != null) {
            newAppBtn.setVisibility(toolMode ? View.GONE : View.VISIBLE);
        }
        if (archiveBtn != null) {
            archiveBtn.setVisibility(toolMode ? View.GONE : View.VISIBLE);
        }
    }

    /** A received .metaapk share joins the archive directly - no install, ever. */
    private void handleSharedAppIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())
            || intent.getData() == null || metaEngine == null) {
            return;
        }
        try {
            InputStream stream = getContentResolver().openInputStream(intent.getData());
            if (stream == null) {
                return;
            }
            setStatusText(getString(R.string.status_importing), R.color.accent);
            SharePackage.importInto(this, stream, new SharePackage.ImportCallback() {
                @Override
                public void onImported(PluginArchive.Entry entry) {
                    setStatusText(getString(R.string.status_share_imported, entry.title),
                        R.color.accent);
                    toastLong(R.string.status_share_imported, entry.title);
                    // No runnable entry may be published before the user
                    // acknowledges the trust notice: launcher shortcuts are
                    // only refreshed from the acknowledge callback
                    // (markEntryTrusted). Previously updateLauncherShortcuts()
                    // ran right here and exposed the un-acknowledged import as
                    // a runnable shortcut (issue #4 review round 4).
                    showTrustDialog(entry, () -> showArchiveDialog());
                }

                @Override
                public void onError(String message) {
                    setStatusText(getString(R.string.status_share_import_failed, message),
                        R.color.error);
                    toastLong(R.string.status_share_import_failed, message);
                }
            });
        } catch (Exception e) {
            setStatusText(getString(R.string.status_share_import_failed,
                e.getClass().getSimpleName() + ": " + e.getMessage()), R.color.error);
        }
    }

    /**
     * Resumes an interrupted generation/feedback/revision task that survived
     * a process death, so no user work is silently lost.
     *
     * @return true when a pending task exists and is being resumed
     */
    private boolean resumePendingTaskIfAny() {
        if (metaEngine == null || !metaEngine.hasPendingTask()) {
            return false;
        }
        Log.i(TAG, "Pending task found, resuming it");
        detachPluginForRegeneration(true);
        logText.setText("");
        logScroll.setVisibility(View.VISIBLE);
        setGenerating(true);
        progressBar.setVisibility(View.VISIBLE);
        setStatusText(getString(R.string.status_resuming_task), R.color.accent);
        metaEngine.resumePendingTask(createGenerationCallback());
        return true;
    }

    /**
     * Notification taps / MainActivity forwarding may reuse an existing instance (onCreate will not run again);
     * in that case, if no plugin is being displayed, retry a restore to avoid a bare host screen.
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        Log.i(TAG, "onNewIntent, hasPlugin="
            + (injector != null && injector.getCurrentPlugin() != null));
        if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            handleSharedAppIntent(intent);
            return;
        }
        if (handleOpenPluginIntent(intent)) {
            return;
        }
        // Entered through the main icon / recents (no shortcut extra): back
        // to the full platform view.
        setToolMode(false);
        if (injector != null && injector.getCurrentPlugin() == null && state == HostState.IDLE) {
            if (!tryRestoreActivePlugin()) {
                showInitialStatus();
            }
        }
    }

    private void showInitialStatus() {
        LlmConfig config = new LlmConfig(this);
        if (!config.isConfigured()) {
            startActivity(new Intent(this, SettingsActivity.class));
            setStatusText(getString(R.string.status_config_required), R.color.accent);
        } else {
            setStatusText(getString(R.string.status_prompt_example), R.color.accent);
        }
    }

    private boolean tryRestoreActivePlugin() {
        if (metaEngine == null || !metaEngine.hasRestorablePlugin()) {
            Log.i(TAG, "Skip restore: restorable plugin not available");
            return false;
        }
        if (isBusy()) {
            Log.i(TAG, "Skip restore: host is busy");
            return false;
        }
        state = HostState.RESTORING;

        Log.i(TAG, "Start restoring active plugin");
        progressBar.setVisibility(View.VISIBLE);
        logText.setText("");
        logScroll.setVisibility(View.VISIBLE);
        pluginContainer.setVisibility(View.GONE);
        setStatusText(getString(R.string.status_restoring_app), R.color.accent);
        metaEngine.restoreActivePlugin(new MetaEngine.RestoreCallback() {
            @Override
            public void onStatusUpdate(String status) {
                setStatusText(status, R.color.accent);
            }

            @Override
            public void onPlugin(PluginContract plugin) {
                attachPlugin(plugin, null, true);
            }

            @Override
            public void onError(String message) {
                if (state == HostState.GENERATING) {
                    // Defence in depth: a pending task took over while this
                    // restore was in flight. Its failure must not clobber the
                    // running generation UI (cold start restores are now
                    // exclusive with pending resume; this guards future paths).
                    Log.w(TAG, "Restore failed but generation is running; ignoring: " + message);
                    return;
                }
                Log.w(TAG, "Restore failed: " + message);
                state = HostState.IDLE;
                progressBar.setVisibility(View.GONE);
                logScroll.setVisibility(View.VISIBLE);
                showInitialStatus();
                setStatusText(message, R.color.error);
            }
        });
        return true;
    }

    /**
     * Builds the host UI in code (no XML).
     */
    private void buildHostLayout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(color(R.color.background));

        // === Top bar ===
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(16), dp(12), dp(16), dp(12));
        topBar.setBackgroundColor(color(R.color.surface));

        titleText = new TextView(this);
        titleText.setText(R.string.title_meta_app);
        titleText.setTextSize(20);
        titleText.setTextColor(color(R.color.on_background));
        titleText.setTypeface(null, android.graphics.Typeface.BOLD);
        titleText.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topBar.addView(titleText);

        // New-app entry (plus icon): switches the input back to describing a
        // brand-new app. Placed left of the archive button.
        newAppBtn = new ImageButton(this);
        newAppBtn.setImageResource(android.R.drawable.ic_input_add);
        newAppBtn.setBackground(circleBackground(R.color.icon_feedback));
        newAppBtn.setColorFilter(android.graphics.Color.WHITE);
        newAppBtn.setContentDescription(getString(R.string.title_new_app));
        newAppBtn.setOnClickListener(v -> onNewAppRequested());
        topBar.addView(newAppBtn, iconButtonParams(0));

        // App archive entry (stacked-layers icon), placed left of the settings button
        archiveBtn = new ImageButton(this);
        archiveBtn.setImageResource(android.R.drawable.ic_menu_sort_by_size);
        archiveBtn.setBackground(circleBackground(R.color.icon_archive));
        archiveBtn.setColorFilter(android.graphics.Color.WHITE);
        archiveBtn.setContentDescription(getString(R.string.title_archive));
        archiveBtn.setOnClickListener(v -> showArchiveDialog());
        topBar.addView(archiveBtn, iconButtonParams(1));

        ImageButton filesBtn = new ImageButton(this);
        filesBtn.setImageResource(android.R.drawable.ic_menu_agenda);
        filesBtn.setBackground(circleBackground(R.color.icon_archive));
        filesBtn.setColorFilter(android.graphics.Color.WHITE);
        filesBtn.setContentDescription(getString(R.string.title_project_files));
        filesBtn.setOnClickListener(v -> projectFilesController.show());
        topBar.addView(filesBtn, iconButtonParams(2));

        ImageButton settingsBtn = new ImageButton(this);
        settingsBtn.setImageResource(android.R.drawable.ic_menu_manage);
        settingsBtn.setBackground(circleBackground(R.color.icon_settings));
        settingsBtn.setColorFilter(android.graphics.Color.WHITE);
        settingsBtn.setContentDescription(getString(R.string.title_settings));
        settingsBtn.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        topBar.addView(settingsBtn, iconButtonParams(3));

        root.addView(topBar);

        // === Progress bar (15 Hz throttled: the stock indeterminate bar
        // animates at display refresh rate and burns CPU for nothing) ===
        progressBar = new ThrottledProgressBar(this);
        progressBar.setVisibility(View.GONE);
        root.addView(progressBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(4)));

        // === Status text ===
        statusText = new TextView(this);
        statusText.setTextColor(color(R.color.accent));
        statusText.setTextSize(13);
        statusText.setPadding(dp(16), dp(8), dp(16), dp(8));
        statusText.setBackgroundColor(color(R.color.surface));
        root.addView(statusText);

        // === Plugin display container: log area (bottom layer) and plugin content area (top layer) stacked ===
        contentArea = new FrameLayout(this);
        contentArea.setBackgroundColor(color(R.color.background));
        LinearLayout.LayoutParams containerParams =
            new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        contentArea.setLayoutParams(containerParams);

        // Bottom layer: log area shown by default (generation progress / streamed output / error summaries)
        logScroll = new ScrollView(this);
        logScroll.setBackgroundColor(color(R.color.assistant_bubble));
        logText = new TextView(this);
        logText.setTextColor(color(R.color.on_surface_variant));
        logText.setTextSize(12);
        logText.setPadding(dp(16), dp(8), dp(16), dp(8));
        logScroll.addView(logText);
        contentArea.addView(logScroll);

        // Top layer: plugin injection area, hidden initially, shown after a
        // successful injection. The safe container keeps plugin exceptions in
        // measure/layout/draw at the host boundary (see SafePluginContainer).
        pluginContainer = new SafePluginContainer(this);
        pluginContainer.setBackgroundColor(color(R.color.background));
        pluginContainer.setVisibility(View.GONE);
        contentArea.addView(pluginContainer);

        root.addView(contentArea);

        // === Divider ===
        View divider = new View(this);
        divider.setBackgroundColor(color(R.color.divider));
        root.addView(divider, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        // === Bottom input area ===
        LinearLayout inputArea = new LinearLayout(this);
        inputArea.setOrientation(LinearLayout.HORIZONTAL);
        inputArea.setGravity(Gravity.CENTER_VERTICAL);
        inputArea.setPadding(dp(12), dp(8), dp(12), dp(8));
        inputArea.setBackgroundColor(color(R.color.surface));

        inputField = new EditText(this);
        inputField.setHint(R.string.hint_user_intent);
        inputField.setTextColor(color(R.color.on_background));
        inputField.setHintTextColor(color(R.color.on_surface_variant));
        inputField.setBackgroundColor(color(R.color.input_bg));
        inputField.setPadding(dp(16), dp(12), dp(16), dp(12));
        inputField.setMaxLines(3);
        inputField.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        inputArea.addView(inputField);

        sendBtn = new Button(this);
        sendBtn.setText(R.string.action_generate);
        sendBtn.setAllCaps(false);
        sendBtn.setTextColor(color(R.color.on_primary));
        sendBtn.setBackgroundColor(color(R.color.user_bubble));
        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnParams.setMarginStart(dp(8));
        sendBtn.setLayoutParams(btnParams);
        sendBtn.setOnClickListener(v -> {
            if (isGenerating()) {
                onInject();
            } else {
                onUserInput();
            }
        });
        inputArea.addView(sendBtn);

        // While generating, the send button becomes "append" (inject a
        // message into the running session) and a dedicated stop button
        // appears next to it - the user can steer the agent AND abort it.
        stopBtn = new Button(this);
        stopBtn.setText(R.string.action_stop);
        stopBtn.setAllCaps(false);
        stopBtn.setTextColor(color(R.color.on_primary));
        stopBtn.setBackgroundColor(color(R.color.error));
        LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stopParams.setMarginStart(dp(8));
        stopBtn.setLayoutParams(stopParams);
        stopBtn.setVisibility(View.GONE);
        stopBtn.setOnClickListener(v -> onCancel());
        inputArea.addView(stopBtn);

        root.addView(inputArea);

        setContentView(root);
        applyWindowInsets(root);

        // Hidden 1x1 WebView: the agent's web_search runs through a real
        // browser engine (search engines bot-wall plain HTTP clients). It
        // stays attached to the host window for reliable rendering.
        searchWebView = new android.webkit.WebView(this);
        searchWebView.setLayoutParams(new LinearLayout.LayoutParams(1, 1));
        root.addView(searchWebView);
        com.meta.app.core.WebViewBrowser.attach(this, searchWebView);
    }

    /**
     * Handles system-bar and IME insets.
     *
     * Since targetSdk 35 the system enforces edge-to-edge, and windowSoftInputMode="adjustResize" no longer shrinks the window;
     * the insets must be consumed manually, otherwise:
     *   1) content slides under the status bar (the title gets covered)
     *   2) the input box is covered by the keyboard once it pops up
     */
    private void applyWindowInsets(View root) {
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, windowInsets) -> {
            Insets bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            if (ime.bottom == 0) {
                // The IME is closed: the content area now has its true
                // "available canvas" size, which is what the agent preview
                // must match. Read it after the current layout pass.
                v.post(this::cacheCanvasSize);
            }
            return windowInsets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    /** Caches the real canvas size (content area with the IME closed). */
    private void cacheCanvasSize() {
        if (contentArea != null && contentArea.getWidth() > 0 && contentArea.getHeight() > 0) {
            cachedCanvasWidth = contentArea.getWidth();
            cachedCanvasHeight = contentArea.getHeight();
        }
    }

    /**
     * Switches the button to the "stop" state, and moves the host state
     * machine into GENERATING / back to IDLE.
     */
    private void setGenerating(boolean generating) {
        state = generating ? HostState.GENERATING : HostState.IDLE;
        // Long agent sessions must not be interrupted by the screen sleeping:
        // hold the window-level keep-screen-on flag while work is in flight.
        if (generating) {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        // A foreground service keeps the session alive when the user leaves
        // the host (locks the screen / switches away): the process stays at
        // foreground priority instead of being background-frozen or killed.
        if (generating) {
            GenerationService.start(this);
        } else {
            GenerationService.stop(this);
        }
        // Generating: send = append a message into the session, stop is the
        // dedicated abort. Idle: send = generate/improve, stop hidden.
        sendBtn.setText(getString(generating ? R.string.action_append
            : (improveMode ? R.string.action_improve : R.string.action_generate)));
        sendBtn.setTextColor(color(R.color.on_primary));
        sendBtn.setBackgroundColor(color(generating ? R.color.user_bubble : R.color.user_bubble));
        sendBtn.setEnabled(true);
        stopBtn.setVisibility(generating ? View.VISIBLE : View.GONE);
        inputField.setHint(getString(generating
            ? R.string.hint_user_inject : R.string.hint_user_intent));
    }

    private boolean isGenerating() {
        return state == HostState.GENERATING;
    }

    private boolean isBusy() {
        return state != HostState.IDLE;
    }

    /**
     * Appends a user message into the RUNNING session (the "append" button
     * while generating). The message reaches the model on its next turn;
     * nothing is interrupted, unlike stop.
     */
    private void onInject() {
        if (!isGenerating()) return;
        String text = inputField.getText().toString().trim();
        if (text.isEmpty()) return;
        inputField.setText("");
        inputField.clearFocus();
        android.view.inputmethod.InputMethodManager imm =
            (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(inputField.getWindowToken(), 0);
        }
        if (metaEngine != null) {
            metaEngine.injectUserMessage(text);
        }
        setStatusText(getString(R.string.status_message_appended), R.color.accent);
    }

    /**
     * User pressed the stop button.
     */
    private void onCancel() {
        if (!isGenerating()) return;
        setGenerating(false);
        progressBar.setVisibility(View.GONE);
        setStatusText(getString(R.string.status_cancelled), R.color.accent);
        if (metaEngine != null) {
            metaEngine.cancel();
            // Explicit user cancellation: the pending task must not be resumed later
            metaEngine.clearPendingTask();
        }
        // After cancelling, restore the app that was swept into the archive animation
        restoreDetachedPlugin();
    }

    private void onUserInput() {
        if (isBusy()) {
            android.util.Log.w(TAG, "onUserInput ignored: busy state=" + state);
            return;
        }
        String text = inputField.getText().toString().trim();
        if (text.isEmpty()) {
            android.util.Log.w(TAG, "onUserInput ignored: empty input");
            toast(R.string.toast_input_empty);
            return;
        }

        LlmConfig config = new LlmConfig(this);
        if (!config.isConfigured()) {
            startActivity(new Intent(this, SettingsActivity.class));
            return;
        }

        lastIntent = text;
        inputField.setText("");
        // Submitting means the user is done typing: collapse the keyboard so
        // the generation progress and the preview are not covered by it (an
        // open IME also shrinks the content area, distorting the agent's
        // preview window).
        inputField.clearFocus();
        android.view.inputmethod.InputMethodManager imm =
            (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(inputField.getWindowToken(), 0);
        }
        if (improveMode) {
            // The input improves the current app in place (the old feedback
            // flow, now the same natural gesture as generating).
            submitFeedback(text);
            return;
        }

        setGenerating(true);
        progressBar.setVisibility(View.VISIBLE);
        logText.setText("");
        logScroll.setVisibility(View.VISIBLE);

        // When an app is displayed: shrink it into the archive button and hide it, exposing the underlying generation progress
        detachPluginForRegeneration(true);

        metaEngine.process(text, createGenerationCallback());
    }

    /** The + key: the current app shrinks into the archive and the input goes
     *  back to describing a brand-new app. The app stays in the archive (it
     *  was listed when it became active), so it remains restorable from the
     *  library; a cancelled/failed generation restores it automatically. */
    private void onNewAppRequested() {
        if (isBusy()) {
            return;
        }
        improveMode = false;
        inputField.setText("");
        inputField.setHint(R.string.hint_user_intent);
        sendBtn.setText(R.string.action_generate);
        setStatusText(getString(R.string.status_new_app), R.color.accent);
        // The shrink-into-archive motion runs first, uninterrupted; the
        // keyboard opens only after the app visibly lands in the archive.
        detachPluginForRegeneration(true, () -> {
            inputField.requestFocus();
            android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(inputField,
                    android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    /** The input mode follows the current app: with an app shown, typing means revising it. */
    private void applyImproveMode() {
        improveMode = true;
        inputField.setHint(R.string.hint_improve);
        sendBtn.setText(R.string.action_improve);
    }

    private void applyNewAppMode() {
        improveMode = false;
        inputField.setHint(R.string.hint_user_intent);
        sendBtn.setText(R.string.action_generate);
    }

    /**
     * At generation/rewrite start: shrinks the currently displayed app into the archive button and hides it,
     * exposing the underlying log area to show the generation progress.
     *
     * @param willRegenerate whether a regeneration follows (drives restoring the old app on failure/cancel)
     */
    private void detachPluginForRegeneration(boolean willRegenerate) {
        detachPluginForRegeneration(willRegenerate, null);
    }

    /**
     * Same as above; {@code onEnd} runs after the shrink animation completes
     * (or immediately when there is no app to shrink). Used by the + key so
     * the keyboard opens only AFTER the app visibly lands in the archive -
     * the motion stays continuous instead of being cut by an IME relayout.
     */
    private void detachPluginForRegeneration(boolean willRegenerate, Runnable onEnd) {
        if (injector == null || injector.getCurrentPlugin() == null) {
            if (onEnd != null) {
                onEnd.run();
            }
            return;
        }
        pluginDetachedForGeneration = willRegenerate;
        animatePluginToArchive(onEnd);
    }

    /**
     * Archive animation: the current app view shrinks, moves to the top-right archive button and fades out.
     */
    private void animatePluginToArchive(final Runnable onEnd) {
        final PluginContract current = (injector != null) ? injector.getCurrentPlugin() : null;
        if (current == null || pluginContainer == null || archiveBtn == null) {
            if (onEnd != null) {
                onEnd.run();
            }
            return;
        }

        int[] btnLoc = new int[2];
        archiveBtn.getLocationOnScreen(btnLoc);
        float targetX = btnLoc[0] + archiveBtn.getWidth() / 2f;
        float targetY = btnLoc[1] + archiveBtn.getHeight() / 2f;

        int[] containerLoc = new int[2];
        pluginContainer.getLocationOnScreen(containerLoc);
        float dx = targetX - (containerLoc[0] + pluginContainer.getWidth() / 2f);
        float dy = targetY - (containerLoc[1] + pluginContainer.getHeight() / 2f);

        pluginContainer.animate()
            .translationX(dx)
            .translationY(dy)
            .scaleX(0.05f)
            .scaleY(0.05f)
            .alpha(0f)
            .setDuration(320)
            .setInterpolator(new AccelerateInterpolator(1.6f))
            .setListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    // Reset the transforms so the next injection is unaffected
                    pluginContainer.animate().setListener(null);
                    pluginContainer.setTranslationX(0);
                    pluginContainer.setTranslationY(0);
                    pluginContainer.setScaleX(1);
                    pluginContainer.setScaleY(1);
                    pluginContainer.setAlpha(1);
                    // If a new plugin was injected early during the animation (fast paths
                    // like the generation cache), keep the new content visible instead of
                    // hiding/destroying it.
                    if (injector != null && injector.getCurrentPlugin() == current) {
                        pluginContainer.setVisibility(View.GONE);
                        injector.destroy();
                    } else {
                        pluginContainer.setVisibility(View.VISIBLE);
                    }
                    if (onEnd != null) {
                        onEnd.run();
                    }
                }
            })
            .start();
    }

    /**
     * After a generation failure / user cancellation, restores the app that was swept into the archive animation.
     */
    private void restoreDetachedPlugin() {
        if (!pluginDetachedForGeneration) {
            return;
        }
        pluginDetachedForGeneration = false;
        if (metaEngine != null && injector != null && injector.getCurrentPlugin() == null) {
            if (!tryRestoreActivePlugin()) {
                showInitialStatus();
            }
        }
    }

    /**
     * Callback shared by generation and retries: streams output to the log area and injects the plugin on success.
     */
    private MetaEngine.Callback createGenerationCallback() {
        return new MetaEngine.Callback() {
            @Override
            public void onStatusUpdate(String status) {
                setStatusText(status + contextUsageLabel, R.color.accent);
            }

            @Override
            public void onContextUsage(int promptTokens, int budgetTokens) {
                updateContextUsage(promptTokens, budgetTokens);
            }

            @Override
            public void onLlmReset() {
                // After falling back to the backup model, discard partial output.
                logText.setText("");
            }

            @Override
            public void onAgentActivity(String line) {
                logText.append("\n" + line);
                capProgressLog();
                // Scroll AFTER the next layout pass: right after append() the
                // TextView hasn't measured its new height yet, so an immediate
                // fullScroll lands on the OLD bottom - the newest line stays
                // hidden behind the input area until the user scrolls by hand.
                logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
            }

            @Override
            public void onPlugin(PluginContract plugin) {
                attachPlugin(plugin, this, false);
            }

            @Override
            public void onError(String message) {
                progressBar.setVisibility(View.GONE);
                setGenerating(false);
                setStatusText(getString(R.string.status_plugin_error, message), R.color.error);
                restoreDetachedPlugin();
            }

            @Override
            public void onPreviewPlugin(PluginContract plugin, MetaEngine.PreviewReady ready) {
                closeAgentPreview();
                try {
                    previewErrors.setLength(0);
                    agentPreviewActive = true;
                    // The preview virtual display uses the REAL available
                    // canvas size (content area measured with the IME
                    // closed), so the preview is exactly what the app will
                    // get when it is attached - never the distorted
                    // IME-shrunk area, never the full screen minus nothing.
                    cacheCanvasSize();
                    android.graphics.Point screen = new android.graphics.Point();
                    getWindowManager().getDefaultDisplay().getRealSize(screen);
                    int width = cachedCanvasWidth > 0 ? cachedCanvasWidth : screen.x;
                    int height = cachedCanvasHeight > 0 ? cachedCanvasHeight : screen.y;
                    if (previewScreen == null) {
                        previewScreen = new PreviewScreen(HostActivity.this);
                    }
                    previewScreen.start(HostActivity.this, width, height);
                    android.content.Context previewContext = previewScreen.getContext();
                    // Plugin code reading bridge.getContext() (dialogs, toasts)
                    // must land on the virtual display during previews, never
                    // on the physical screen.
                    if (apiBridge != null) {
                        apiBridge.setActiveContext(previewContext);
                    }
                    String lineage = (metaEngine != null)
                        ? metaEngine.getPluginLineage(plugin) : null;
                    if (lineage == null || lineage.isEmpty()) {
                        lineage = "lineage_default";
                    }
                    File dataDir = new File(getFilesDir(), "plugin_data/" + lineage);
                    File cacheDir = new File(getCacheDir(), "plugin_data/" + lineage);
                    if (apiBridge != null) {
                        apiBridge.setScopedFilesDir(dataDir);
                    }
                    android.content.Context scoped = new PluginDataContext(
                        previewContext, lineage, dataDir, cacheDir);
                    injector.previewInject(plugin, apiBridge,
                        previewScreen.getContainer(), scoped);
                    Log.i(TAG, "PREVIEW-START virtual display");
                } catch (Throwable t) {
                    ready.done("Preview inject failed: " + PluginRuntimeGuard.summarize(t), null);
                    closeAgentPreview();
                    return;
                }
                reportAgentPreview(ready);
            }

            @Override
            public void onInspectPreview(String action, com.google.gson.JsonObject args, MetaEngine.PreviewReady ready) {
                if (!agentPreviewActive) {
                    ready.done("Error: no live preview; call run_app", null);
                    return;
                }
                try {
                    com.meta.app.core.PreviewUi.perform(previewScreen.getContainer(), action, args);
                    reportAgentPreview(ready);
                } catch (Throwable t) {
                    ready.done("Interaction failed: " + PluginRuntimeGuard.summarize(t), null);
                }
            }

            @Override
            public void onClosePreview() {
                closeAgentPreview();
            }
        };
    }

    private void closeAgentPreview() {
        if (!agentPreviewActive) return;
        agentPreviewActive = false;
        injector.destroy();
        if (previewScreen != null) {
            previewScreen.stop();
        }
        // The bridge goes back to the physical host context.
        if (apiBridge != null) {
            apiBridge.setActiveContext(this);
        }
        pluginContainer.setVisibility(View.GONE);
        logScroll.setVisibility(View.VISIBLE);
        titleText.setText(R.string.title_meta_app);
    }

    private void reportAgentPreview(MetaEngine.PreviewReady ready) {
        // Yield the main thread for layout, draw and posted plugin work.
        pluginContainer.postDelayed(() -> {
            if (!agentPreviewActive || isDestroyed() || previewScreen == null
                    || previewScreen.getContainer() == null) {
                ready.done("Preview closed", null);
                return;
            }
            String dump = com.meta.app.core.PreviewUi.dump(previewScreen.getContainer());
            // Report the CANVAS size (what the app actually gets), not the
            // physical screen: the host chrome takes part of the screen and
            // the preview virtual display matches the canvas exactly.
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int canvasW = cachedCanvasWidth > 0 ? cachedCanvasWidth : dm.widthPixels;
            int canvasH = cachedCanvasHeight > 0 ? cachedCanvasHeight : dm.heightPixels;
            int dpW = Math.round(canvasW / dm.density);
            int dpH = Math.round(canvasH / dm.density);
            dump = "App canvas: " + canvasW + "x" + canvasH + " px (density "
                + dm.density + ", " + dpW + "x" + dpH + " dp). UI dump sizes are px.\n" + dump;
            if (previewErrors.length() > 0) dump += "\nRuntime errors:\n" + previewErrors;
            String screenshot = null;
            try {
                android.graphics.Bitmap frame = previewScreen.captureFrame();
                if (frame != null) {
                    Log.i(TAG, "SCREENSHOT-FRAME " + frame.getWidth() + "x" + frame.getHeight());
                    screenshot = com.meta.app.core.PreviewUi.encodeBitmap(frame);
                    frame.recycle();
                } else {
                    // No composed frame yet: fall back to drawing the container.
                    Log.i(TAG, "SCREENSHOT-FALLBACK");
                    screenshot = com.meta.app.core.PreviewUi.screenshot(
                        previewScreen.getContainer());
                }
            } catch (Throwable ignored) { }
            ready.done(dump, screenshot);
        }, 300);
    }

    /**
     * A plugin error at UI-callback time (already contained by PluginRuntimeGuard, the process did not crash):
     * feeds the error summary back to the model for regeneration; if no original prompt can be traced, just shows the error.
     */
    private void onPluginRuntimeError(String errorSummary) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (isBusy()) {
                if (agentPreviewActive && previewErrors.length() < 16 * 1024) {
                    previewErrors.append(errorSummary).append('\n');
                }
                // A late error callback arriving during another flow: don't interleave
                return;
            }
            String intent = null;
            if (metaEngine != null) {
                intent = metaEngine.getActivePluginPrompt();
            }
            if ((intent == null || intent.trim().isEmpty())) {
                intent = lastIntent;
            }
            logScroll.setVisibility(View.VISIBLE);
            logText.setText(errorSummary);
            if (intent == null || intent.trim().isEmpty() || metaEngine == null) {
                // Cannot feed back to the model: sweep away the broken app and just show the error summary
                detachPluginForRegeneration(false);
                setStatusText(getString(R.string.status_plugin_runtime_error), R.color.error);
                return;
            }
            setGenerating(true);
            progressBar.setVisibility(View.VISIBLE);
            setStatusText(getString(R.string.status_error_regenerating), R.color.error);
            detachPluginForRegeneration(true);
            // Persisted + in-place replacement: survives process death and resumes on the next launch
            metaEngine.retryRuntimeError(intent, errorSummary, createGenerationCallback());
        });
    }

    public void submitFeedback(String feedback) {
        String intent = metaEngine.getActivePluginPrompt();
        if (intent == null || intent.trim().isEmpty()) {
            // Honest diagnosis: the app lost its original request info (e.g.
            // delivered before the resume fix), so an automatic revision has
            // nothing to continue from. Never pretend this is a plugin crash.
            setStatusText(getString(R.string.err_feedback_no_intent), R.color.error);
            return;
        }
        setGenerating(true);
        progressBar.setVisibility(View.VISIBLE);
        logText.setText("");
        logScroll.setVisibility(View.VISIBLE);
        setStatusText(getString(R.string.feedback_regenerating), R.color.accent);
        detachPluginForRegeneration(true);
        // feedback() records this item into the history, accumulating across rewrites
        metaEngine.feedback(intent, feedback, createGenerationCallback());
    }

    /**
     * App archive: pops up a list for switching / deleting / reordering.
     */
    private void showArchiveDialog() {
        if (archiveController != null) {
            archiveController.show();
        }
    }

    /**
     * Deletes an app from the archive (library model: the active app is
     * listed and deletable too). When the active app is deleted the host
     * resets to the initial state.
     */
    @Override
    public void deleteArchivedEntry(final PluginArchive.Entry entry) {
        // No deletion while the engine is working: a running feedback
        // revision holds the app's workspace and plugin data open, and
        // deleting mid-run strands the agent writing into a deleted tree
        // (or re-registers a deleted app when it finishes). Stop first,
        // then delete - the two-phase rule keeps resources consistent.
        if (isBusy()) {
            toast(R.string.status_busy);
            return;
        }
        boolean wasActive = metaEngine != null
            && entry.id.equals(metaEngine.getActivePluginId());
        if (metaEngine != null && !metaEngine.deleteArchivedPlugin(entry.id)) {
            // The deletion was ABORTED (a pending rollback journal could not be
            // cancelled durably): nothing changed, so the UI must stay as it
            // is (issue #5 review round 13).
            toast(R.string.status_delete_aborted);
            setStatusText(getString(R.string.status_delete_aborted), R.color.error);
            return;
        }
        if (wasActive) {
            if (injector != null) {
                injector.destroy();
            }
            if (pluginContainer != null) {
                pluginContainer.removeAllViews();
                pluginContainer.setVisibility(View.GONE);
            }
            titleText.setText(R.string.title_meta_app);
            applyNewAppMode();
        }
        // A launcher shortcut pinned for this app must not stay active: it
        // would open a deleted app forever. Pin ids are one-shot, so find
        // every pinned shortcut whose intent targets this app.
        android.content.pm.ShortcutManager shortcutManager =
            getSystemService(android.content.pm.ShortcutManager.class);
        if (shortcutManager != null) {
            try {
                java.util.List<String> toDisable = new java.util.ArrayList<>();
                for (android.content.pm.ShortcutInfo s
                        : shortcutManager.getPinnedShortcuts()) {
                    Intent pinnedIntent = s.getIntent();
                    if (pinnedIntent != null && entry.id.equals(
                            pinnedIntent.getStringExtra(EXTRA_OPEN_PLUGIN_ID))) {
                        toDisable.add(s.getId());
                    }
                }
                if (!toDisable.isEmpty()) {
                    shortcutManager.disableShortcuts(toDisable);
                }
            } catch (Exception e) {
                Log.w(TAG, "disableShortcuts failed for " + entry.id, e);
            }
        }
        if (wasActive) {
            state = HostState.IDLE;
            showInitialStatus();
        }
        updateLauncherShortcuts();
    }

    /**
     * Shares an archived (or active) app's project SOURCES as a .metaapk
     * package (no compiled dex) through the system share sheet. The receiver
     * opens it with MetaApk; the code joins their archive as pending and must
     * pass a mandatory model security review before it may run. Packaging
     * runs off the main thread: a large project would otherwise freeze the
     * UI with no feedback.
     */
    @Override
    public void shareEntry(final PluginArchive.Entry entry) {
        if (sharingPackage) {
            return;
        }
        sharingPackage = true;
        setStatusText(getString(R.string.status_share_preparing), R.color.accent);
        new Thread(() -> {
            try {
                File file = SharePackage.create(this, entry);
                Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".share", file);
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("application/metaapk");
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                runOnUiThread(() -> {
                    sharingPackage = false;
                    startActivity(Intent.createChooser(send, getString(R.string.title_share)));
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    sharingPackage = false;
                    setStatusText(getString(R.string.status_share_error,
                        e.getClass().getSimpleName() + ": " + e.getMessage()), R.color.error);
                });
            }
        }, "SharePack").start();
    }

    /**
     * Pins the app to the launcher home screen (requestPinShortcut): the
     * icon opens HostActivity with EXTRA_OPEN_PLUGIN_ID and the app comes up
     * directly - no archive browsing. Standard AOSP API only; the launcher
     * then runs ITS OWN flow (a confirm dialog on stock Android, silent add
     * on some OEM homes). The outcome arrives via the standard result
     * IntentSender: OK = pinned, CANCELED = user dismissed, no result at all
     * within the timeout = the launcher silently dropped the request (the
     * known OEM case: the "Home screen shortcuts" AppOps gate).
     */
    @Override
    public void pinToLauncher(final PluginArchive.Entry entry) {
        android.content.pm.ShortcutManager shortcutManager =
            getSystemService(android.content.pm.ShortcutManager.class);
        if (shortcutManager == null || !shortcutManager.isRequestPinShortcutSupported()) {
            toast(R.string.pin_not_supported);
            return;
        }
        // A fresh id per request: the framework caches shortcuts by id, and
        // a repeat id takes the "existsAlready" clone path that strips the
        // intent and icon before the launcher sees them.
        String requestId = "pin_" + System.currentTimeMillis();
        // ACTION_MAIN (the launcher-standard shortcut action): AOSP's
        // ShortcutInfo.Builder rejects actionless intents outright, and
        // ACTION_VIEW gets dropped by some OEM launchers.
        Intent intent = new Intent(this, HostActivity.class);
        intent.setAction(Intent.ACTION_MAIN);
        intent.putExtra(EXTRA_OPEN_PLUGIN_ID, entry.id);
        String label = (entry.title != null && !entry.title.trim().isEmpty())
            ? entry.title.trim() : getString(R.string.pin_default_label);
        android.content.pm.ShortcutInfo info =
            new android.content.pm.ShortcutInfo.Builder(this, requestId)
                .setShortLabel(label)
                .setLongLabel(label)
                .setIcon(android.graphics.drawable.Icon.createWithResource(
                    this, R.mipmap.ic_launcher))
                .setIntent(intent)
                .build();
        registerPinResultReceiver();
        lastPinRequestId = requestId;
        boolean requested = shortcutManager.requestPinShortcut(
            info, pinResultSender().getIntentSender());
        Log.i(TAG, "PIN requested=" + requested);
        if (!requested) {
            unregisterPinResultReceiver();
            toast(R.string.pin_not_supported);
            return;
        }
        toast(R.string.pin_requesting);
    }

    // ---------- Pin result plumbing (standard result IntentSender) ----------

    /** How long the launcher may take before we call it a silent drop. */
    private static final long PIN_RESULT_TIMEOUT_MS = 15_000;

    private PinResultReceiver pinResultReceiver;
    private android.app.PendingIntent pinResultPendingIntent;
    private Runnable pinTimeoutRunnable;
    private String lastPinRequestId;
    /**
     * ONE handler instance for posting/removing the timeout: two separate
     * `new Handler(...)` instances share the Looper but NOT the message
     * target, so removeCallbacks on a fresh instance silently fails and the
     * timeout fires even after a successful pin (observed bug).
     */
    private final android.os.Handler pinHandler =
        new android.os.Handler(android.os.Looper.getMainLooper());

    private void registerPinResultReceiver() {
        if (pinResultReceiver != null) {
            unregisterPinResultReceiver();
        }
        pinResultReceiver = new PinResultReceiver(this::onPinResult);
        android.content.IntentFilter filter =
            new android.content.IntentFilter(ACTION_PIN_RESULT);
        // Not exported: the result IntentSender targets this app only.
        // The three-arg form exists since API 26 (minSdk 28); the
        // RECEIVER_NOT_EXPORTED constant itself is API 33+.
        int flags = android.os.Build.VERSION.SDK_INT >= 33
            ? android.content.Context.RECEIVER_NOT_EXPORTED : 0;
        registerReceiver(pinResultReceiver, filter, flags);
        pinTimeoutRunnable = () -> {
            Log.w(TAG, "PIN no result within timeout - launcher silently dropped it");
            unregisterPinResultReceiver();
            if (isFinishing() || isDestroyed()) {
                // The host went away while the pin was in flight: nothing to
                // prompt on.
                return;
            }
            // A prominent dialog, not a transient toast: the user just asked
            // to pin an app and nothing appeared on their home screen - they
            // need to know WHY and where to fix it.
            new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.pin_permission_title)
                .setMessage(R.string.pin_permission_message)
                .setPositiveButton(R.string.pin_permission_go, (dialog, which) -> {
                    try {
                        startActivity(new Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:" + getPackageName())));
                    } catch (Exception e) {
                        Log.w(TAG, "Cannot open app details settings", e);
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
        };
        pinHandler.postDelayed(pinTimeoutRunnable, PIN_RESULT_TIMEOUT_MS);
    }

    private void unregisterPinResultReceiver() {
        if (pinTimeoutRunnable != null) {
            pinHandler.removeCallbacks(pinTimeoutRunnable);
            pinTimeoutRunnable = null;
        }
        if (pinResultReceiver != null) {
            try {
                unregisterReceiver(pinResultReceiver);
            } catch (Exception ignored) {
                // already unregistered
            }
            pinResultReceiver = null;
        }
    }

    private android.app.PendingIntent pinResultSender() {
        if (pinResultPendingIntent == null) {
            Intent intent = new Intent(ACTION_PIN_RESULT);
            intent.setPackage(getPackageName());
            pinResultPendingIntent = android.app.PendingIntent.getBroadcast(
                this, 0, intent, android.app.PendingIntent.FLAG_IMMUTABLE);
        }
        return pinResultPendingIntent;
    }

    private void onPinResult(int resultCode) {
        unregisterPinResultReceiver();
        Log.i(TAG, "PIN result code=" + resultCode);
        // The result code is not trustworthy across launchers (some OEM
        // accept() paths report 0 on success); ground truth is whether the
        // pinned list now contains the request id.
        boolean pinned = false;
        if (lastPinRequestId != null) {
            android.content.pm.ShortcutManager shortcutManager =
                getSystemService(android.content.pm.ShortcutManager.class);
            if (shortcutManager != null) {
                for (android.content.pm.ShortcutInfo s : shortcutManager.getPinnedShortcuts()) {
                    if (lastPinRequestId.equals(s.getId())) {
                        pinned = true;
                        break;
                    }
                }
            }
        }
        if (pinned) {
            toast(R.string.pin_success);
        } else if (resultCode == android.app.Activity.RESULT_CANCELED) {
            // Stock launcher confirm dialog dismissed by the user.
            toast(R.string.pin_cancelled);
        } else {
            toast(R.string.pin_not_supported);
        }
    }

    /** Internal receiver for the pin result IntentSender. */
    public static final String ACTION_PIN_RESULT = "com.meta.app.action.PIN_RESULT";

    public static class PinResultReceiver extends android.content.BroadcastReceiver {
        interface Listener {
            void onPinResult(int resultCode);
        }

        private final Listener listener;

        PinResultReceiver(Listener listener) {
            this.listener = listener;
        }

        @Override
        public void onReceive(android.content.Context context, Intent intent) {
            if (listener != null) {
                listener.onPinResult(getResultCode());
            }
        }
    }

    /**
     * Registers the newest archived apps as DYNAMIC launcher shortcuts:
     * long-pressing the MetaApk home icon lists them (tap = open directly,
     * drag onto the home screen = pin). This is the reliable path on
     * launchers whose pin-confirm flow is broken (observed: HyperOS
     * AddItemActivity has no window and pins nothing).
     */
    private void updateLauncherShortcuts() {
        android.content.pm.ShortcutManager shortcutManager =
            getSystemService(android.content.pm.ShortcutManager.class);
        if (shortcutManager == null || metaEngine == null) {
            return;
        }
        try {
            java.util.List<PluginArchive.Entry> entries = metaEngine.getArchivedPlugins();
            java.util.List<android.content.pm.ShortcutInfo> shortcuts =
                new java.util.ArrayList<>();
            for (PluginArchive.Entry entry : entries) {
                if (shortcuts.size() >= 4) {
                    break;
                }
                // Never publish a runnable entry for an import the user has
                // not acknowledged (issue #4 review round 4).
                if (requiresTrustAck(entry)) {
                    continue;
                }
                Intent intent = new Intent(this, HostActivity.class);
                intent.setAction(Intent.ACTION_MAIN);
                intent.putExtra(EXTRA_OPEN_PLUGIN_ID, entry.id);
                String label = (entry.title != null && !entry.title.trim().isEmpty())
                    ? entry.title.trim() : getString(R.string.pin_default_label);
                android.graphics.drawable.Icon icon;
                String emoji = tempEmojiFor(entry.title);
                if (emoji != null) {
                    icon = android.graphics.drawable.Icon.createWithBitmap(
                        renderEmojiIcon(emoji));
                } else {
                    icon = android.graphics.drawable.Icon.createWithResource(
                        this, R.mipmap.ic_launcher);
                }
                shortcuts.add(new android.content.pm.ShortcutInfo.Builder(
                        this, "open_plugin_" + entry.id)
                    .setShortLabel(label)
                    .setLongLabel(label)
                    .setIcon(icon)
                    .setIntent(intent)
                    .build());
            }
            shortcutManager.setDynamicShortcuts(shortcuts);
            Log.i(TAG, "Launcher shortcuts updated: " + shortcuts.size());
        } catch (Exception e) {
            Log.w(TAG, "setDynamicShortcuts failed", e);
        }
    }

    /**
     * TEMP-VALIDATION ONLY: a hardcoded title->emoji mapping standing in for
     * the model's future icon choice, to see how emoji icons look in the
     * launcher menu. Replace with the real model-provided emoji pipeline.
     */
    private static String tempEmojiFor(String title) {
        if (title == null) {
            return null;
        }
        if (title.contains("计算器")) {
            return "🧮";
        }
        if (title.contains("时钟")) {
            return "⏰";
        }
        if (title.contains("扫雷")) {
            return "💣";
        }
        if (title.contains("早柚")) {
            return "🍃";
        }
        return null;
    }

    /**
     * Renders an emoji into a 192px icon bitmap on a soft colored disc. This
     * is the host's "channel": the MODEL supplies the emoji (its icon
     * choice); the host only renders and registers it.
     */
    private static android.graphics.Bitmap renderEmojiIcon(String emoji) {
        int size = 192;
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(
            size, size, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
        android.graphics.Paint bg = new android.graphics.Paint();
        bg.setAntiAlias(true);
        bg.setColor(0xFF2D2D2D);
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bg);
        android.graphics.Paint text = new android.graphics.Paint();
        text.setAntiAlias(true);
        text.setTextAlign(android.graphics.Paint.Align.CENTER);
        text.setTextSize(104);
        android.graphics.Paint.FontMetrics metrics = text.getFontMetrics();
        float baseline = size / 2f - (metrics.ascent + metrics.descent) / 2f;
        canvas.drawText(emoji, size / 2f, baseline, text);
        return bitmap;
    }

    /**
     * Switches to an archived app: after a successful load the swap happens in place (current app goes into the archive).
     */
    @Override
    public void switchToArchived(final PluginArchive.Entry entry) {
        if (isBusy()) {
            toast(R.string.status_busy);
            return;
        }
        // Shared trust gate (issue #4 review round 4): EVERY launch path
        // (archive dialog AND launcher shortcuts both land here) must show
        // the same-process notice before an un-acknowledged imported app
        // can run. No runnable entry exists before the acknowledgement.
        if (entry != null && requiresTrustAck(entry)) {
            // The acknowledge callback re-fetches the entry: the passed
            // instance's trusted flag is stale, and re-entering with it
            // would show the dialog again forever.
            showTrustDialog(entry, () -> switchToArchivedRefreshed(entry.id));
            return;
        }
        doSwitchToArchived(entry);
    }

    /** Re-fetches the entry after the trust acknowledgement and switches. */
    private void switchToArchivedRefreshed(String pluginId) {
        PluginArchive.Entry fresh = metaEngine != null
            ? metaEngine.getArchivedPlugin(pluginId) : null;
        if (fresh == null) {
            setStatusText(getString(R.string.pin_app_missing), R.color.error);
            return;
        }
        switchToArchived(fresh);
    }

    /** Whether an imported app still awaits the user's trust acknowledgement. */
    private boolean requiresTrustAck(PluginArchive.Entry entry) {
        return entry.securityStatus != null && !entry.securityStatus.isEmpty()
            && !entry.trusted;
    }

    /**
     * The same-process / no-system-isolation notice. Non-cancelable: the user
     * must acknowledge before the archive dialog (import) or the switch
     * (launch) continues. The acknowledgement is PERSISTED on the entry.
     */
    private void showTrustDialog(PluginArchive.Entry entry, Runnable onAcknowledged) {
        if (isFinishing() || isDestroyed()) {
            // NO dialog can be shown - and none was. The entry must stay
            // UN-acknowledged: writing trusted=true here would be a
            // confirmation the user never gave (issue #4 review round 5).
            // The next surviving host shows the notice before any runnable
            // path; the callback (e.g. opening the archive) is dropped too.
            Log.w(TAG, "Trust notice skipped (host finishing/destroyed); entry "
                + entry.id + " stays un-acknowledged");
            return;
        }
        new android.app.AlertDialog.Builder(HostActivity.this)
            .setTitle(R.string.import_trust_title)
            .setMessage(R.string.import_trust_message)
            .setCancelable(false)
            .setPositiveButton(R.string.import_trust_ok, (dialog, which) -> {
                markEntryTrusted(entry.id);
                onAcknowledged.run();
            })
            .show();
    }

    /** Persists the acknowledgement and refreshes the runnable shortcuts. */
    private void markEntryTrusted(String pluginId) {
        if (metaEngine != null) {
            metaEngine.markEntryTrusted(pluginId);
        }
        updateLauncherShortcuts();
    }

    private void doSwitchToArchived(final PluginArchive.Entry entry) {
        state = HostState.SWITCHING;
        progressBar.setVisibility(View.VISIBLE);
        setStatusText(getString(R.string.archive_switching, entry.title), R.color.accent);
        metaEngine.switchToArchivedPlugin(entry.id, new MetaEngine.RestoreCallback() {
            @Override
            public void onStatusUpdate(String status) {
                setStatusText(status, R.color.accent);
            }

            @Override
            public void onPlugin(PluginContract plugin) {
                attachPlugin(plugin, null, true);
            }

            @Override
            public void onError(String message) {
                switchRollbackAttempted = false;
                state = HostState.IDLE;
                progressBar.setVisibility(View.GONE);
                setStatusText(message, R.color.error);
            }
        });
    }

    /**
     * Test seam (device tests only): delivers an already-built feedback
     * revision through the normal attach path - the generation callback does
     * the same after an agent session finishes. Production never calls this.
     */
    public void deliverRevisionForTest(final PluginContract plugin, final String pluginId,
                                       final String lineage, final String replacingId) {
        if (metaEngine == null) {
            return;
        }
        metaEngine.deliverRevisionForTest(plugin, pluginId, lineage, replacingId,
            new MetaEngine.RestoreCallback() {
                @Override
                public void onStatusUpdate(String status) {
                    setStatusText(status, R.color.accent);
                }

                @Override
                public void onPlugin(PluginContract delivered) {
                    attachPlugin(delivered, null, false);
                }

                @Override
                public void onError(String message) {
                    setStatusText(message, R.color.error);
                }
            });
    }

    private void attachPlugin(PluginContract plugin, MetaEngine.Callback retryCallback,
                              boolean restoring) {
        progressBar.setVisibility(View.GONE);
        boolean resumeRace = restoring && state == HostState.GENERATING;
        if (!restoring || state == HostState.RESTORING || state == HostState.SWITCHING) {
            // A delivered generation/feedback revision ends the generating
            // state, and a completed restore/switch returns to IDLE. The ONE
            // case that must NOT flip: a restore finishing AFTER
            // resumePendingTaskIfAny() already switched to GENERATING
            // (async race) - resetting then hid the stop/append buttons
            // while the resumed session kept running.
            setGenerating(false);
        }
        if (resumeRace) {
            // The restored app belongs to an interrupted session that is
            // about to be revised: keep the progress log on screen and the
            // app hidden, exactly as if the detach had just happened. Showing
            // it here covered the revision progress with the OLD app - the
            // user could not see anything happening.
            Log.i(TAG, "ATTACH-HIDDEN (resumed revision in progress) restoring=" + restoring);
        } else {
            logScroll.setVisibility(View.GONE);
            pluginContainer.setVisibility(View.VISIBLE);
        }
        // Real injection: the bridge context is the physical host again.
        if (apiBridge != null) {
            apiBridge.setActiveContext(this);
        }
        Log.i(TAG, "ATTACH-REVEAL restoring=" + restoring + " agentPreviewActive=" + agentPreviewActive);

        try {
            // getTitle() is plugin code and may throw: guard it
            String title;
            try {
                title = plugin.getTitle();
                if (title == null || title.trim().isEmpty()) {
                    title = "Plugin";
                }
            } catch (Throwable t) {
                title = "Plugin";
            }
            setStatusText(getString(R.string.status_plugin_loaded, title), R.color.success);
            injector.inject(plugin, apiBridge);
            PluginRuntimeGuard.resetContainedCount();
            if (!resumeRace) {
                pluginDetachedForGeneration = false;
                applyImproveMode();
            }
            if (metaEngine != null) {
                // Only newly generated apps use this input as their prompt; restore/switch keep the app's own prompt
                metaEngine.markPluginActive(plugin, restoring ? null : lastIntent);
                // A generation/feedback/revision completed successfully: the persisted task is resolved
                if (!restoring && retryCallback != null) {
                    metaEngine.clearPendingTask();
                }
                if (switchRollbackAttempted) {
                    // The rollback re-mount actually succeeded: only now may
                    // the UI claim "returned to the previous app" (review
                    // round 3: never claim it before the mount completes).
                    switchRollbackAttempted = false;
                    setStatusText(getString(R.string.status_switch_rollback),
                        R.color.success);
                }
                // The candidate recovery completed: this switch is over.
                candidateRecoveryActive = false;
            }
        } catch (Throwable t) {
            if (metaEngine != null) {
                if (restoring) {
                    // Restore/switch failure: keep the candidate's files, just
                    // unregister the pending plugin; retryable. Then re-mount
                    // the PREVIOUS foreground app when one exists, so the user
                    // never sits on a blank screen after a failed switch
                    // (issue #2).
                    String candidateOf = metaEngine.pendingRevisionTarget(plugin);
                    metaEngine.abortPendingPlugin(plugin);
                    if (candidateRecoveryActive) {
                        // The automatic recovery of the approved version is the
                        // TERMINAL phase of this switch: its failure is reported
                        // as-is. Re-opening anything would review and build the
                        // same candidate again (issue #1 review round 12).
                        Log.w(TAG, "Candidate recovery mount failed; reporting "
                            + "the failure without re-running the candidate");
                        candidateRecoveryActive = false;
                        switchRollbackAttempted = false;
                    } else if (candidateOf != null && !candidateOf.isEmpty()) {
                        // A REVIEWED CANDIDATE failed to mount: go back to the
                        // approved persisted version DIRECTLY. Re-opening it
                        // would start the same review of the same sources
                        // again (issue #1 review round 11).
                        String errorSummary = PluginRuntimeGuard.summarize(t);
                        setStatusText(getString(R.string.status_switch_failed,
                            errorSummary), R.color.error);
                        candidateRecoveryActive = true;
                        metaEngine.remountPersistedVersion(candidateOf,
                            new MetaEngine.RestoreCallback() {
                                @Override
                                public void onStatusUpdate(String status) {
                                    setStatusText(status, R.color.accent);
                                }

                                @Override
                                public void onPlugin(PluginContract restored) {
                                    attachPlugin(restored, null, true);
                                }

                                @Override
                                public void onError(String message) {
                                    candidateRecoveryActive = false;
                                    state = HostState.IDLE;
                                    progressBar.setVisibility(View.GONE);
                                    pluginContainer.setVisibility(View.GONE);
                                    logScroll.setVisibility(View.VISIBLE);
                                    logText.setText(message);
                                    setStatusText(getString(
                                        R.string.status_plugin_runtime_error),
                                        R.color.error);
                                }
                            });
                        return;
                    } else {
                        String previousId = metaEngine.getActivePluginId();
                        PluginArchive.Entry previousEntry = previousId != null
                            && !previousId.isEmpty()
                            ? metaEngine.getArchivedPlugin(previousId) : null;
                        if (previousEntry != null && !switchRollbackAttempted
                                && !isBusy()) {
                            // First mount failure of this switch: attempt ONE
                            // re-mount of the previous app. state is IDLE here
                            // (attachPlugin cleared it before mounting), so
                            // switchToArchived's own isBusy() guard lets it
                            // through and sets SWITCHING itself - pre-setting
                            // SWITCHING here would trip that guard and the
                            // re-mount would be silently rejected (review round
                            // 3 caught this exact bug).
                            switchRollbackAttempted = true;
                            String errorSummary = PluginRuntimeGuard.summarize(t);
                            setStatusText(getString(R.string.status_switch_failed,
                                errorSummary), R.color.error);
                            switchToArchived(previousEntry);
                            return;
                        }
                        // No previous app, the re-mount already failed once, or
                        // the host is busy (e.g. a resumed generation): stop here
                        // and show the real failure below instead of looping.
                        switchRollbackAttempted = false;
                    }
                } else {
                    metaEngine.discardPlugin(plugin);
                }
            }
            String errorSummary = PluginRuntimeGuard.summarize(t);
            pluginContainer.setVisibility(View.GONE);
            logScroll.setVisibility(View.VISIBLE);
            logText.setText(errorSummary);
            setStatusText(getString(R.string.status_plugin_runtime_error), R.color.error);
            if (!restoring && retryCallback != null && metaEngine != null) {
                // Prefer this input as the retry intent, otherwise the current foreground app's original prompt (feedback/restore sessions)
                String retryIntent = (lastIntent != null && !lastIntent.trim().isEmpty())
                    ? lastIntent : metaEngine.getActivePluginPrompt();
                if (retryIntent != null && !retryIntent.trim().isEmpty()) {
                    progressBar.setVisibility(View.VISIBLE);
                    setGenerating(true);
                    metaEngine.retry(retryIntent, errorSummary, retryCallback);
                }
            }
        }
    }

    public ViewGroup getPluginContainer() { return pluginContainer; }

    // ---------- Runtime permission requests from plugins ----------

    private static final int REQUEST_CODE_PLUGIN_PERMISSIONS = 4371;
    private ApiBridge.PermissionCallback pendingPermissionCallback;
    private String[] pendingPermissions;

    private void requestPluginPermissions(String[] permissions,
                                          ApiBridge.PermissionCallback callback) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            new Handler(Looper.getMainLooper())
                .post(() -> requestPluginPermissions(permissions, callback));
            return;
        }
        pendingPermissions = permissions;
        pendingPermissionCallback = callback;
        requestPermissions(permissions, REQUEST_CODE_PLUGIN_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_CODE_PLUGIN_PERMISSIONS
                || pendingPermissionCallback == null || pendingPermissions == null) {
            return;
        }
        boolean[] granted = new boolean[pendingPermissions.length];
        for (int i = 0; i < pendingPermissions.length; i++) {
            for (int j = 0; j < permissions.length; j++) {
                if (pendingPermissions[i].equals(permissions[j])) {
                    granted[i] = grantResults[j] == PackageManager.PERMISSION_GRANTED;
                    break;
                }
            }
        }
        ApiBridge.PermissionCallback callback = pendingPermissionCallback;
        pendingPermissionCallback = null;
        pendingPermissions = null;
        callback.onResult(granted);
    }

    /**
     * Builds the lineage-scoped context handed to plugins: standard SDK calls
     * such as getFilesDir() / getSharedPreferences() land in a per-app lineage
     * area, so plugin data persists across feedback revisions.
     */
    public android.content.Context getPluginContext(PluginContract plugin) {
        String lineage = (metaEngine != null) ? metaEngine.getPluginLineage(plugin) : null;
        if (lineage == null || lineage.isEmpty()) {
            lineage = "lineage_default";
        }
        File dataDir = new File(getFilesDir(), "plugin_data/" + lineage);
        File cacheDir = new File(getCacheDir(), "plugin_data/" + lineage);
        // The file bridge follows the same lineage area, so bridge-based
        // storage survives feedback revisions like context storage does; the
        // asset view exposes the workspace so the app can read files the
        // agent downloaded (web_fetch + to_workspace) at runtime.
        if (apiBridge != null) {
            apiBridge.setScopedFilesDir(dataDir);
            apiBridge.setScopedAssetDir(
                new File(getFilesDir(), "workspaces/" + lineage));
        }
        return new PluginDataContext(this, lineage, dataDir, cacheDir);
    }

    public void setPluginTitle(String title) {
        titleText.setText(title);
    }

    private void installBackPressHandler() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (injector != null && injector.onBackPressed()) {
                    return;
                }
                setEnabled(false);
                try {
                    getOnBackPressedDispatcher().onBackPressed();
                } finally {
                    setEnabled(true);
                }
            }
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        PluginRuntimeGuard.setListener(this, null);
        unregisterPinResultReceiver();
        if (injector != null) injector.destroy();
        if (previewScreen != null) previewScreen.stop();
        if (apiBridge != null) apiBridge.release();
        if (metaEngine != null) metaEngine.destroy();
        GenerationService.stop(this);
        com.meta.app.core.WebViewBrowser.detach(this);
        if (searchWebView != null) {
            searchWebView.destroy();
        }
    }

    private void setStatusText(CharSequence text, int colorRes) {
        statusText.setText(text);
        statusText.setTextColor(color(colorRes));
    }

    /**
     * Toast + logcat in one: every user-visible message is also written to
     * the log, so results can be verified from logcat instead of racing a
     * short-lived toast on screen.
     */
    private void toast(int resId, Object... args) {
        showToast(true, resId, args);
    }

    private void toastLong(int resId, Object... args) {
        showToast(false, resId, args);
    }

    private void showToast(boolean shortDuration, int resId, Object... args) {
        String msg = getString(resId, args);
        Log.i(TAG, "Toast: " + msg);
        Toast.makeText(this, msg,
            shortDuration ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
    }

    /** The live conversation size shown alongside the status ("43K/128K tok"). */
    private String contextUsageLabel = "";

    private void updateContextUsage(int promptTokens, int budgetTokens) {
        if (promptTokens <= 0) {
            contextUsageLabel = "";
            return;
        }
        contextUsageLabel = " · " + formatTokens(promptTokens) + " / "
            + (budgetTokens > 0 ? formatTokens(budgetTokens) : "?") + " tok";
    }

    /** 12345 -> "12K"; keeps the status line short. */
    private static String formatTokens(int tokens) {
        if (tokens >= 1_000_000) {
            return String.format(java.util.Locale.ROOT, "%.1fM", tokens / 1_000_000.0);
        }
        if (tokens >= 1_000) {
            return (tokens / 1_000) + "K";
        }
        return String.valueOf(tokens);
    }

    /**
     * The progress log is a scrolling window: past ~300 lines the oldest
     * entries are folded into one note so a pathological long session cannot
     * grow the TextView without bound.
     */
    private void capProgressLog() {
        CharSequence text = logText.getText();
        if (text == null || text.length() <= 24_000) {
            return;
        }
        String content = text.toString();
        int cut = content.length() - 16_000;
        int lineBreak = content.indexOf('\n', cut);
        if (lineBreak > 0) {
            content = content.substring(lineBreak + 1);
        }
        logText.setText(getString(R.string.progress_log_truncated, content));
    }

    /**
     * Solid circular background for the top-bar icon buttons; white glyphs
     * on deep saturated hues read clearly as buttons on the dark surface.
     */
    private android.graphics.drawable.Drawable circleBackground(int colorRes) {
        android.graphics.drawable.GradientDrawable d =
            new android.graphics.drawable.GradientDrawable();
        d.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        d.setColor(color(colorRes));
        return d;
    }

    /** 44dp circular icon button with an 8dp gap from its left neighbour. */
    private LinearLayout.LayoutParams iconButtonParams(int index) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(44), dp(44));
        if (index > 0) {
            lp.setMarginStart(dp(8));
        }
        return lp;
    }

    private int color(int resId) {
        return ContextCompat.getColor(this, resId);
    }

    private int dp(int dp) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp,
            getResources().getDisplayMetrics());
    }
}
