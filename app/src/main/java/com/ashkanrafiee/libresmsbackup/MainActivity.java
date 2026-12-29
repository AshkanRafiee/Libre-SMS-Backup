package com.ashkanrafiee.libresmsbackup;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.TimePickerDialog;
import android.app.role.RoleManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.provider.Telephony;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.NumberPicker;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.ashkanrafiee.libresmsbackup.archive.ArchiveFormat;
import com.ashkanrafiee.libresmsbackup.archive.AttachmentFilter;
import com.ashkanrafiee.libresmsbackup.data.RestoreEngine;
import com.ashkanrafiee.libresmsbackup.retention.RetentionPolicy;

import java.util.Date;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Small, deliberately boring main screen: the app's sensitive data stays behind explicit actions. */
public class MainActivity extends Activity {
    private static final int REQUEST_BACKUP_FOLDER = 10;
    static final int REQUEST_OPEN = 11;
    private static final int REQUEST_BACKUP_PERMISSIONS = 12;
    static final int REQUEST_RESTORE_PERMISSIONS = 13;
    private static final int REQUEST_SCHEDULE_PERMISSIONS = 15;
    private static final int REQUEST_SMS_ROLE = 16;
    private static final int REQUEST_SMS_SWITCH_BACK = 17;
    private static final int REQUEST_NOTIFICATIONS = 18;
    private static final int REQUEST_RESTORE_WRITE = 19;
    private static final int ACTION_HEIGHT_DP = 52;
    private static final int MAX_SMS_ROLE_CHECKS = 40;
    private static final long SMS_ROLE_CHECK_DELAY_MS = 250L;
    static final String RESTORE_SMS_ROLE_PREFS = "restore_sms_role";
    private static final String RESTRICTED_ROLE_PREFS = "restricted_sms_role";
    private static final ExecutorService RESTORE_PREVIEW_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final ExecutorService RESTORE_WRITE_EXECUTOR = Executors.newSingleThreadExecutor();
    private final Handler restoreRoleChecks = new Handler(Looper.getMainLooper());
    private final Runnable verifyRestoreSmsRole = this::checkSmsRoleAndContinue;
    private final Runnable onRestoreSmsRoleReleased = this::maybeOpenPendingSmsSwitchBack;
    private TextView status;
    private TextView statusDetail;
    private ProgressBar progress;
    private Button backupButton;
    private Button restoreButton;
    private TextView folderValue;
    private TextView scheduleValue;
    private TextView retentionValue;
    private TextView scopeValue;
    private TextView notificationValue;
    private boolean compact;
    private TextView batteryBanner;
    private Switch encryptionSwitch;
    private CheckBox includeSms;
    private CheckBox includeCalls;
    private boolean changingEncryption;
    private boolean pendingBackupFolder;
    private boolean pendingScheduleFolder;
    private RestoreSession restoreSession;
    private RestoreSession.Step renderedRestoreStep;
    private AlertDialog restoreDialog;
    private boolean restoreInterrupted;
    private boolean resumed;
    private boolean pendingBackupAfterSmsRole;
    private boolean restrictedSmsRoleRequestPending;
    private boolean restrictedSmsRoleChangedByUs;
    private String restrictedPreviousSmsPackage;
    private boolean switchBackSettingsOpened;
    private boolean switchBackDialogShown;
    private AlertDialog operationDialog;
    private TextView operationMessage;
    private ProgressBar operationProgress;
    private boolean operationBusy;
    private final Runnable backupListener = this::renderManualBackup;

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + .5f);
    }

    private int color(int id) { return getResources().getColor(id); }

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(ThemeMode.wrap(LocaleHelper.wrap(base)));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        NotificationSettings.createChannels(this);
        ManualBackupService.recover(this);
        restoreSession = (RestoreSession) getLastNonConfigurationInstance();
        if (state != null) {
            pendingBackupFolder = state.getBoolean("pending_backup_folder", false);
            pendingScheduleFolder = state.getBoolean("pending_schedule_folder", false);
            restoreInterrupted = restoreSession == null && state.getBoolean("restore_in_progress");
            pendingBackupAfterSmsRole = state.getBoolean("pending_backup_sms_role", false);
            restrictedSmsRoleRequestPending = state.getBoolean("restricted_sms_role_request", false);
            restrictedPreviousSmsPackage = state.getString("restricted_previous_package");
            switchBackSettingsOpened = state.getBoolean("switch_back_settings_opened");
        }
        SharedPreferences restrictedRolePrefs = getSharedPreferences(RESTRICTED_ROLE_PREFS, MODE_PRIVATE);
        if (!restrictedSmsRoleChangedByUs) {
            restrictedSmsRoleChangedByUs = restrictedRolePrefs.getBoolean("changed_by_us", false);
        }
        if (restrictedPreviousSmsPackage == null) {
            restrictedPreviousSmsPackage = restrictedRolePrefs.getString("previous_package", null);
        }
        getWindow().setStatusBarColor(color(R.color.bg));
        build();
        if (restoreSession != null) restoreSession.onChange = this::renderRestore;
        updateOperationControls();
        handleNotificationAction(getIntent());
        if (restoreSession == null && !restoreInterrupted && Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleNotificationAction(intent);
    }

    private void handleNotificationAction(Intent intent) {
        if (operationBusy || restoreSession != null || ManualBackupService.isRunning()) return;
        if (intent == null || !ScheduledBackupReceiver.notificationIntent(this).getComponent()
                .equals(intent.getComponent())) return;
        String action = intent.getStringExtra(ScheduledBackupReceiver.EXTRA_NOTIFICATION_ACTION);
        intent.removeExtra(ScheduledBackupReceiver.EXTRA_NOTIFICATION_ACTION);
        if (action == null || action.isEmpty()) return;
        if (ScheduledBackupReceiver.ACTION_FOLDER.equals(action)) chooseBackupFolder(false, false);
        else if (ScheduledBackupReceiver.ACTION_PERMISSION.equals(action)) explainAndRequestSchedulePermissions();
        else if (ScheduledBackupReceiver.ACTION_SMS_ACCESS.equals(action)) chooseScope();
        else if (ScheduledBackupReceiver.ACTION_ENCRYPTION.equals(action)) openEncryptionSetup();
        else if (ScheduledBackupReceiver.ACTION_SCOPE.equals(action)) chooseScope();
        else if (ScheduledBackupReceiver.ACTION_RESTRICTED_MESSAGES.equals(action)) chooseScope();
        else if (ScheduledBackupReceiver.ACTION_EXACT_ALARM.equals(action)) openExactAlarmSettings();
    }

    @Override protected void onDestroy() {
        restoreRoleChecks.removeCallbacksAndMessages(null);
        if (restoreSession != null) {
            restoreSession.onChange = null;
            if (!isChangingConfigurations()) restoreSession.abandon();
        }
        dismissRestoreDialog();
        if (operationDialog != null) operationDialog.dismiss();
        super.onDestroy();
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return restoreSession;
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("pending_backup_folder", pendingBackupFolder);
        state.putBoolean("pending_schedule_folder", pendingScheduleFolder);
        state.putBoolean("restore_in_progress", restoreSession != null || restoreInterrupted);
        state.putBoolean("pending_backup_sms_role", pendingBackupAfterSmsRole);
        state.putBoolean("restricted_sms_role_request", restrictedSmsRoleRequestPending);
        if (restrictedPreviousSmsPackage != null) state.putString("restricted_previous_package", restrictedPreviousSmsPackage);
        state.putBoolean("switch_back_settings_opened", switchBackSettingsOpened);
    }

    private void build() {
        compact = getResources().getConfiguration().screenHeightDp < 900;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        applyLocaleDirection(root);
        root.setPadding(dp(16), dp(8), dp(16), dp(8));
        root.setBackgroundColor(color(R.color.bg));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int left, top, right, bottom;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = bars.left; right = bars.right;
                top = bars.top; bottom = bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft(); right = insets.getSystemWindowInsetRight();
                top = insets.getSystemWindowInsetTop(); bottom = insets.getSystemWindowInsetBottom();
            }
            view.setPadding(left + dp(16), top + dp(8), right + dp(16), bottom + dp(8));
            return insets;
        });
        setContentView(root);

        ScrollView scroll = new ScrollView(this);
        scroll.setId(R.id.dashboard_scroll);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        logo.setContentDescription(getString(R.string.app_mark_description));
        header.addView(logo, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout name = new LinearLayout(this); name.setOrientation(LinearLayout.VERTICAL);
        name.addView(heading(getString(R.string.app_name), 22, color(R.color.text_primary)));
        name.addView(text(getString(R.string.tagline_offline_encrypted), 12, color(R.color.muted)));
        LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(0, -2, 1);
        nameParams.setMarginStart(dp(10)); header.addView(name, nameParams);
        body.addView(header, margins(0, 0, 0, 10));

        LinearLayout hero = new LinearLayout(this); hero.setOrientation(LinearLayout.VERTICAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(dp(14), dp(10), dp(14), dp(10));
        hero.setBackground(gradient(new int[]{color(R.color.hero_grad_start), color(R.color.hero_grad_end)}, 22));
        hero.addView(heading(getString(R.string.hero_label), 11, color(R.color.link)));
        status = heading(getString(R.string.status_ready), 19, color(R.color.text_primary));
        hero.addView(status, margins(0, 2, 0, 0));
        statusDetail = text("", 12, color(R.color.subtitle));
        statusDetail.setPadding(0, dp(1), 0, dp(2)); statusDetail.setVisibility(View.GONE);
        hero.addView(statusDetail);
        progress = new ProgressBar(this); progress.setIndeterminate(true); progress.setVisibility(View.GONE);
        hero.addView(progress, new LinearLayout.LayoutParams(dp(20), dp(20)));
        if (!compact) hero.addView(text(getString(R.string.hero_tagline), 12, color(R.color.subtitle)));
        backupButton = button(getString(R.string.backup_now), true);
        backupButton.setId(R.id.dashboard_backup);
        backupButton.setOnClickListener(v -> beginBackup());
        backupButton.setMinimumHeight(dp(ACTION_HEIGHT_DP));
        backupButton.setPadding(dp(12), dp(6), dp(12), dp(6));
        hero.addView(backupButton, margins(0, 8, 0, 0));
        body.addView(hero, viewportCard(12));

        batteryBanner = text("", 12, color(R.color.amber));
        batteryBanner.setBackground(rounded(color(R.color.panel), 15));
        batteryBanner.setPadding(dp(14), dp(12), dp(14), dp(12));
        batteryBanner.setOnClickListener(v -> openBatterySettings());
        batteryBanner.setVisibility(View.GONE);
        body.addView(batteryBanner, margins(0, 0, 0, 8));

        addSectionHeading(body, R.string.section_settings);
        folderValue = text("", 13, color(R.color.link));
        body.addView(setting(getString(R.string.folder_title), compact ? null : getString(R.string.folder_subtitle), folderValue,
                v -> chooseBackupFolder(false, false)), viewportCard(8));
        scheduleValue = text(ScheduleManager.label(this), 13, color(R.color.link));
        retentionValue = text(retentionLabel(this), 13, color(R.color.link));
        addSettingPair(body, settingTile(R.string.schedule_title, R.string.schedule_subtitle, scheduleValue,
                v -> configureSchedule()), settingTile(R.string.retention_title, R.string.retention_subtitle,
                retentionValue, v -> retentionDialog()));
        encryptionSwitch = new Switch(this);
        encryptionSwitch.setChecked(BackupOptions.encrypted(this));
        encryptionSwitch.setOnCheckedChangeListener((button, checked) -> encryptionChanged(checked));
        notificationValue = text("", 13, color(R.color.link));
        LinearLayout notifications = settingRow(getString(R.string.notifications_menu), notificationValue);
        notifications.setId(R.id.dashboard_notifications);
        notifications.addView(settingChevron(), new LinearLayout.LayoutParams(dp(16), -2));
        makeSettingClickable(notifications, v -> notificationDialog());
        addSettingPair(body, settingToggle(getString(R.string.encryption_title),
                getString(R.string.encryption_subtitle), encryptionSwitch), notifications);
        scopeValue = text(scopeLabel(), 13, color(R.color.link));
        body.addView(settingTile(R.string.scope_title, R.string.scope_subtitle, scopeValue,
                v -> chooseScope()), viewportCard(12));

        addSectionHeading(body, R.string.section_restore);
        LinearLayout restoreCard = new LinearLayout(this);
        restoreCard.setOrientation(LinearLayout.VERTICAL);
        restoreCard.setGravity(Gravity.CENTER_VERTICAL);
        restoreCard.setPadding(dp(12), dp(6), dp(12), dp(6));
        restoreCard.setBackground(rounded(color(R.color.panel), 16));
        restoreCard.addView(text(getString(R.string.restore_note), 12, color(R.color.amber)));
        restoreButton = button(getString(R.string.restore_button), false);
        restoreButton.setId(R.id.dashboard_restore);
        restoreButton.setText(getString(R.string.restore_button) + (isRtl() ? "  ‹" : "  ›"));
        restoreButton.setTextSize(16);
        restoreButton.setMinimumHeight(dp(ACTION_HEIGHT_DP));
        restoreButton.setPadding(dp(12), dp(6), dp(12), dp(6));
        restoreButton.setOnClickListener(v -> beginRestore());
        restoreCard.addView(restoreButton, margins(0, 8, 0, 0));
        body.addView(restoreCard, viewportCard(0));

        root.addView(buildActionDock(), margins(0, 12, 0, 4));
        refreshStatus(); refreshBatteryBanner();
    }

    private LinearLayout.LayoutParams viewportCard(int bottomMargin) {
        // FillViewport gives these cards an equal share of any extra space, without shrinking their content.
        LinearLayout.LayoutParams params = margins(0, 0, 0, bottomMargin);
        params.weight = 1;
        return params;
    }

    private void addSettingPair(LinearLayout body, View start, View end) {
        android.content.res.Configuration config = getResources().getConfiguration();
        if (config.screenWidthDp < 360 || config.fontScale > 1.15f) {
            body.addView(start, viewportCard(8));
            body.addView(end, viewportCard(8));
            return;
        }
        LinearLayout pair = new LinearLayout(this);
        pair.setBaselineAligned(false);
        LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(0, -1, 1);
        first.setMarginEnd(dp(8));
        pair.addView(start, first);
        pair.addView(end, new LinearLayout.LayoutParams(0, -1, 1));
        body.addView(pair, viewportCard(8));
    }

    private LinearLayout settingTile(int title, int subtitle, TextView value, View.OnClickListener click) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setPadding(dp(12), dp(5), dp(12), dp(5));
        tile.setBackground(rounded(color(R.color.panel), 16));
        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.addView(heading(getString(title), 15, color(R.color.text_primary)),
                new LinearLayout.LayoutParams(0, -2, 1));
        heading.addView(settingChevron(), new LinearLayout.LayoutParams(dp(16), -2));
        tile.addView(heading);
        if (!compact) tile.addView(text(getString(subtitle), 12, color(R.color.muted)));
        LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(-1, -2);
        valueParams.topMargin = dp(4);
        value.setGravity(Gravity.START);
        tile.addView(value, valueParams);
        makeSettingClickable(tile, click);
        return tile;
    }

    private LinearLayout buildActionDock() {
        LinearLayout dock = new LinearLayout(this);
        dock.setId(R.id.dashboard_action_dock);
        dock.setBaselineAligned(false);
        addDockAction(dock, R.id.dashboard_display, R.string.footer_display, R.drawable.ic_dock_display,
                v -> showDisplayMenu());
        addDockAction(dock, R.id.dashboard_about, R.string.footer_about, R.drawable.ic_dock_about,
                v -> startActivity(new Intent(this, AboutActivity.class)));
        return dock;
    }

    private void addDockAction(LinearLayout dock, int id, int label, int icon, View.OnClickListener click) {
        Button action = button(getString(label), false);
        action.setId(id);
        action.setGravity(Gravity.CENTER);
        action.setMinimumHeight(dp(ACTION_HEIGHT_DP));
        action.setPadding(dp(8), dp(8), dp(8), dp(8));
        action.setCompoundDrawablesRelativeWithIntrinsicBounds(0, icon, 0, 0);
        action.setCompoundDrawablePadding(dp(3));
        int accent = color(R.color.link);
        action.setCompoundDrawableTintList(ColorStateList.valueOf(accent));
        int ripple = (accent & 0x00ffffff) | 0x26000000;
        action.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple),
                rounded(color(R.color.button_surface), 14), null));
        action.setOnClickListener(click);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1);
        if (dock.getChildCount() == 0) params.setMarginEnd(dp(8));
        dock.addView(action, params);
    }

    private TextView text(String value, float size, int textColor) {
        TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setTextColor(textColor);
        view.setTextDirection(View.TEXT_DIRECTION_LOCALE);
        return view;
    }

    private TextView heading(String value, float size, int color) {
        TextView view = text(value, size, color);
        view.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private void addSectionHeading(LinearLayout body, int title) {
        TextView view = heading(getString(title), 11, color(R.color.subtitle));
        view.setLetterSpacing(.06f);
        if (Build.VERSION.SDK_INT >= 28) view.setAccessibilityHeading(true);
        body.addView(view, margins(2, 0, 0, 4));
    }

    private boolean isRtl() {
        return getResources().getConfiguration().getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
    }

    private void applyLocaleDirection(View view) {
        view.setLayoutDirection(isRtl() ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        view.setTextDirection(View.TEXT_DIRECTION_LOCALE);
    }

    private void setStatus(String headline, String detail) {
        status.setText(headline);
        if (detail == null || detail.isEmpty()) {
            statusDetail.setVisibility(View.GONE);
        } else {
            statusDetail.setText(detail);
            statusDetail.setVisibility(View.VISIBLE);
        }
    }

    private CheckBox checkbox(String label, boolean checked, int tint) {
        CheckBox box = new CheckBox(this);
        box.setText(label); box.setTextSize(13); box.setTextColor(color(R.color.text_primary)); box.setChecked(checked);
        box.setButtonTintList(ColorStateList.valueOf(tint));
        return box;
    }

    private Button button(String value, boolean primary) {
        Button button = new Button(this); button.setText(value); button.setTextSize(14); button.setAllCaps(false);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setTextDirection(View.TEXT_DIRECTION_LOCALE);
        // Keep the primary label readable on both palettes; some DeviceDefault dark themes
        // otherwise apply their own disabled/contrast ColorStateList to a custom background.
        button.setTextColor(primary ? android.graphics.Color.rgb(10, 14, 24) : color(R.color.button_text));
        button.setMinHeight(0); button.setMinimumHeight(0); button.setPadding(0, 0, 0, 0);
        button.setBackgroundResource(primary ? R.drawable.btn_mint : R.drawable.btn_surface);
        button.setTextColor(primary ? android.graphics.Color.rgb(10, 14, 24) : color(R.color.button_text));
        button.setStateListAnimator(null); return button;
    }

    private GradientDrawable rounded(int fill, float radius) {
        GradientDrawable drawable = new GradientDrawable(); drawable.setColor(fill); drawable.setCornerRadius(dp(radius)); return drawable;
    }

    private GradientDrawable gradient(int[] fills, float radius) {
        GradientDrawable drawable = new GradientDrawable(GradientDrawable.Orientation.TL_BR, fills);
        drawable.setCornerRadius(dp(radius)); return drawable;
    }

    private LinearLayout.LayoutParams margins(int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(dp(left), dp(top), dp(right), dp(bottom)); return params;
    }

    private void beginBackup() {
        if (!BackupOptions.includeSms(this) && !BackupOptions.includeCalls(this)
                && !BackupOptions.includeRestrictedMessages(this)) {
            Toast.makeText(this, getString(R.string.backup_choose_content), Toast.LENGTH_LONG).show();
            return;
        }
        if (ManualBackupService.isRunning()) return;
        if (ScheduleManager.folder(this) == null) {
            pendingBackupFolder = true;
            chooseBackupFolder(true, false);
            return;
        }
        String[] required = permissionsForScopes(false);
        if (!hasPermissions(required)) {
            requestPermissions(required, REQUEST_BACKUP_PERMISSIONS);
        } else startManualBackupFlow();
    }

    private void startManualBackupFlow() {
        if (ManualBackupService.isRunning()) return;
        if (ScheduleManager.folder(this) == null) {
            pendingBackupFolder = true;
            chooseBackupFolder(true, false);
            return;
        }
        if (!BackupOptions.encrypted(this)) {
            new AlertDialog.Builder(this)
                    .setTitle(getString(R.string.backup_unencrypted_title))
                    .setMessage(getString(R.string.backup_unencrypted_message))
                    .setNegativeButton(getString(R.string.action_cancel), null)
                    .setPositiveButton(getString(R.string.backup_unencrypted_action), (dialog, which) -> createManualBackup())
                    .show();
            return;
        }
        if (BackupOptions.encrypted(this) && !EncryptionPassword.isUsable(this)) {
            askManualEncryptionPassword(this::createManualBackup, false);
        } else createManualBackup();
    }

    private void createManualBackup() {
        if (!ensureRestrictedMessagesSmsRole()) return;
        try {
            ManualBackupService.start(this);
            renderManualBackup();
        } catch (Exception error) {
            offerRestrictedSmsRoleSwitchBack();
            Toast.makeText(this, R.string.manual_backup_failed, Toast.LENGTH_LONG).show();
        }
    }

    private void beginRestore() {
        if (restoreSession == null && !RestoreSession.isSmsRestoreActive()) chooseSource();
    }

    private boolean hasPermissions(String[] permissions) {
        for (String permission : permissions) if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(requestCode, permissions, grants);
        if (requestCode == REQUEST_RESTORE_PERMISSIONS || requestCode == REQUEST_RESTORE_WRITE) {
            handleRestorePermissionsResult(requestCode, grants);
            return;
        }
        boolean granted = true; for (int grant : grants) if (grant != PackageManager.PERMISSION_GRANTED) granted = false;
        if (!granted) {
            Toast.makeText(this, getString(R.string.permission_denied), Toast.LENGTH_LONG).show();
            if (requestCode == REQUEST_BACKUP_PERMISSIONS) offerRestrictedSmsRoleSwitchBack();
            return;
        }
        if (requestCode == REQUEST_BACKUP_PERMISSIONS) startManualBackupFlow();
        else if (requestCode == REQUEST_SCHEDULE_PERMISSIONS) {
            if (ScheduleManager.folder(this) == null) chooseBackupFolder(false, true);
            else showScheduleDialog();
        }
    }

    private void openSettings() {
        try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()))); } catch (Exception ignored) { }
    }

    private void chooseSource() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT); intent.setType("application/octet-stream");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        openPicker(intent, REQUEST_OPEN);
    }

    private void chooseBackupFolder(boolean afterBackup, boolean afterSchedule) {
        pendingBackupFolder = afterBackup;
        pendingScheduleFolder = afterSchedule;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        openPicker(intent, REQUEST_BACKUP_FOLDER);
    }

    private void openPicker(Intent intent, int request) {
        try {
            startActivityForResult(intent, request);
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            pendingBackupFolder = pendingScheduleFolder = false;
            Toast.makeText(this, R.string.error_generic, Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_SMS_ROLE) {
            handleSmsRoleResult(resultCode);
            return;
        }
        if (requestCode == REQUEST_SMS_SWITCH_BACK) {
            switchBackSettingsOpened = false;
            switchBackDialogShown = true; // Do not immediately reopen the reminder on return.
            if (!isDefaultSmsApp()) {
                if (!RestoreSession.isSmsRestoreActive()) {
                    getSharedPreferences(RESTORE_SMS_ROLE_PREFS, MODE_PRIVATE).edit().clear().apply();
                }
                restrictedSmsRoleChangedByUs = false;
                restrictedPreviousSmsPackage = null;
                getSharedPreferences(RESTRICTED_ROLE_PREFS, MODE_PRIVATE).edit().clear().apply();
            } else {
                Toast.makeText(this, getString(R.string.restore_switch_back_not_done), Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            if (requestCode == REQUEST_BACKUP_FOLDER) {
                pendingBackupFolder = false;
                pendingScheduleFolder = false;
                offerRestrictedSmsRoleSwitchBack();
            }
            return;
        }
        if (requestCode == REQUEST_OPEN) {
            if (operationBusy || ManualBackupService.isRunning() || restoreSession != null || RestoreSession.isSmsRestoreActive()) return;
            restoreSession = new RestoreSession(data.getData());
            restoreSession.onChange = this::renderRestore;
            updateOperationControls();
            restoreSession.probe(getApplicationContext(), RESTORE_PREVIEW_EXECUTOR);
        }
        else if (requestCode == REQUEST_BACKUP_FOLDER) {
            Uri selectedUri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(selectedUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                ScheduleManager.saveFolder(this, selectedUri);
                boolean resumeBackup = pendingBackupFolder;
                boolean resumeSchedule = pendingScheduleFolder;
                pendingBackupFolder = false;
                pendingScheduleFolder = false;
                refreshFolder();
                if (resumeBackup) beginBackup();
                else if (resumeSchedule) showScheduleDialog();
                refreshSchedule();
            } catch (SecurityException | IllegalArgumentException e) {
                Toast.makeText(this, getString(R.string.error_no_destination), Toast.LENGTH_LONG).show();
            }
        }
    }

    private void configureSchedule() {
        if (BackupOptions.includeRestrictedMessages(this)) {
            new AlertDialog.Builder(this).setTitle(getString(R.string.restricted_schedule_disabled_title))
                    .setMessage(getString(R.string.restricted_schedule_disabled_message))
                    .setPositiveButton(getString(R.string.action_continue), null).show();
            return;
        }
        if (!BackupOptions.includeSms(this) && !BackupOptions.includeCalls(this)) {
            new AlertDialog.Builder(this).setTitle(getString(R.string.scope_dialog_title))
                    .setMessage(getString(R.string.schedule_scope_message))
                    .setPositiveButton(getString(R.string.action_continue), (d, w) -> chooseScope()).show();
            return;
        }
        if (BackupOptions.encrypted(this) && !EncryptionPassword.isUsable(this)) {
            openEncryptionSetup(this::continueScheduleConfiguration);
            return;
        }
        if (!BackupOptions.encrypted(this)) {
            new AlertDialog.Builder(this)
                    .setTitle(getString(R.string.schedule_encryption_optional_title))
                    .setMessage(getString(R.string.schedule_encryption_optional_message))
                    .setNegativeButton(getString(R.string.schedule_encryption_unencrypted_action),
                            (dialog, which) -> continueScheduleConfiguration())
                    .setPositiveButton(getString(R.string.schedule_encryption_enable_action),
                            (dialog, which) -> openEncryptionSetup(this::continueScheduleConfiguration))
                    .show();
            return;
        }
        continueScheduleConfiguration();
    }

    private void continueScheduleConfiguration() {
        if (!hasPermissions(permissionsForScopes(false))) {
            explainAndRequestSchedulePermissions();
            return;
        }
        if (ScheduleManager.folder(this) == null) chooseBackupFolder(false, true);
        else showScheduleDialog();
    }

    private void showScheduleDialog() {
        String[] options = {
                getString(R.string.schedule_off),
                getString(R.string.schedule_daily),
                getString(R.string.schedule_weekly),
                getString(R.string.schedule_monthly)
        };
        int current = ScheduleManager.mode(this);
        new AlertDialog.Builder(this).setTitle(getString(R.string.schedule_dialog_title))
                .setSingleChoiceItems(options, current, (dialog, which) -> {
                    dialog.dismiss();
                    if (which == ScheduleManager.OFF) {
                        ScheduleManager.disable(this); refreshSchedule(); refreshBatteryBanner();
                    } else if (which == ScheduleManager.DAILY) {
                        chooseScheduleTime(ScheduleManager.DAILY, 0, 1);
                    } else if (which == ScheduleManager.WEEKLY) {
                        chooseScheduleWeekday();
                    } else {
                        chooseScheduleMonthday();
                    }
                }).setNegativeButton(getString(R.string.action_cancel), null).show();
    }

    private void chooseScheduleWeekday() {
        String[] weekdays = java.text.DateFormatSymbols.getInstance(Locale.getDefault()).getWeekdays();
        String[] labels = new String[7]; for (int i = 0; i < 7; i++) labels[i] = weekdays[i + 1];
        new AlertDialog.Builder(this).setTitle(getString(R.string.schedule_choose_day))
                .setSingleChoiceItems(labels, Math.max(0, ScheduleManager.weekday(this) - 1), (dialog, which) -> {
                    dialog.dismiss(); chooseScheduleTime(ScheduleManager.WEEKLY, which + 1, 1);
                }).setNegativeButton(getString(R.string.action_cancel), null).show();
    }

    private void chooseScheduleMonthday() {
        NumberPicker picker = new NumberPicker(this); picker.setMinValue(1); picker.setMaxValue(31); picker.setValue(ScheduleManager.monthday(this));
        LinearLayout wrapper = new LinearLayout(this); wrapper.setGravity(Gravity.CENTER); wrapper.setPadding(dp(24), 0, dp(24), 0); wrapper.addView(picker);
        new AlertDialog.Builder(this).setTitle(getString(R.string.schedule_choose_month_day)).setMessage(getString(R.string.schedule_month_day_hint))
                .setView(wrapper).setNegativeButton(getString(R.string.action_cancel), null)
                .setPositiveButton(getString(R.string.action_continue), (dialog, which) -> chooseScheduleTime(ScheduleManager.MONTHLY, 1, picker.getValue())).show();
    }

    private void chooseScheduleTime(int mode, int weekday, int monthday) {
        TimePickerDialog picker = new TimePickerDialog(this, (view, hour, minute) -> {
            ScheduleManager.enable(this, mode, hour, minute, weekday, monthday);
            refreshSchedule(); refreshBatteryBanner(); maybeRequestBatteryExemption();
        }, ScheduleManager.hour(this), ScheduleManager.minute(this), android.text.format.DateFormat.is24HourFormat(this));
        picker.setTitle(getString(R.string.schedule_time)); picker.show();
    }

    private void refreshSchedule() { if (scheduleValue != null) scheduleValue.setText(ScheduleManager.label(this)); }
    private void refreshFolder() {
        Uri folder = ScheduleManager.folder(this);
        if (folder == null) {
            folderValue.setText(R.string.folder_not_selected);
            return;
        }
        Context context = getApplicationContext();
        java.util.concurrent.CompletableFuture.supplyAsync(() -> ScheduleManager.folderLabel(context))
                .thenAccept(label -> runOnUiThread(() -> {
                    if (!isDestroyed() && folder.equals(ScheduleManager.folder(this))) folderValue.setText(label);
                }));
    }
    private void refreshRetention() { if (retentionValue != null) retentionValue.setText(retentionLabel(this)); }
    private void refreshScope() { if (scopeValue != null) scopeValue.setText(scopeLabel()); }

    private String scopeLabel() {
        boolean sms = BackupOptions.includeSms(this), calls = BackupOptions.includeCalls(this);
        boolean restricted = BackupOptions.includeRestrictedMessages(this);
        if (!sms && !calls && !restricted) return getString(R.string.scope_none);
        ArrayList<String> selected = new ArrayList<>();
        if (sms) {
            int mask = BackupOptions.attachmentMask(this);
            selected.add(getString(mask == 0 ? R.string.scope_text_only : R.string.scope_sms_short));
            if (mask != 0 && mask != AttachmentFilter.ALL) {
                selected.add(getString(R.string.scope_attachment_count, Integer.bitCount(mask)));
            }
        }
        if (calls) selected.add(getString(R.string.scope_calls_short));
        if (restricted) selected.add(getString(R.string.scope_restricted_short));
        return TextUtils.join(getString(R.string.scope_separator), selected);
    }

    private CheckBox scopeChoice(LinearLayout content, int label, boolean checked, int indent) {
        CheckBox choice = new CheckBox(this);
        choice.setText(label);
        choice.setTextSize(14);
        choice.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{color(R.color.muted), color(R.color.text_primary)}));
        choice.setChecked(checked);
        choice.setMinHeight(dp(48));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMarginStart(dp(indent));
        content.addView(choice, params);
        return choice;
    }

    private void chooseScope() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        scroll.addView(content);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(22), 0, dp(22), 0);
        content.addView(text(getString(R.string.scope_dialog_message), 12, color(R.color.muted)));
        boolean wasRestricted = BackupOptions.includeRestrictedMessages(this);
        CheckBox messages = scopeChoice(content, R.string.scope_sms_short,
                BackupOptions.includeSms(this) || wasRestricted, 0);
        content.addView(text(getString(R.string.scope_sms_subtitle), 12, color(R.color.muted)));
        CheckBox attachments = scopeChoice(content, R.string.scope_attachments,
                BackupOptions.includeAttachments(this), 20);
        attachments.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        int[] bits = {AttachmentFilter.IMAGES, AttachmentFilter.VIDEOS, AttachmentFilter.AUDIO, AttachmentFilter.OTHER};
        int[] labels = {R.string.scope_images, R.string.scope_videos, R.string.scope_audio, R.string.scope_other_files};
        CheckBox[] types = new CheckBox[bits.length];
        int saved = BackupOptions.attachmentTypes(this);
        for (int i = 0; i < bits.length; i++) {
            types[i] = scopeChoice(content, labels[i], (saved & bits[i]) != 0, 40);
        }
        content.addView(text(getString(R.string.scope_attachment_hint), 12, color(R.color.muted)));
        CheckBox restricted = scopeChoice(content, R.string.scope_restricted_short, wasRestricted, 0);
        content.addView(text(getString(R.string.restricted_messages_subtitle), 12, color(R.color.muted)));
        TextView warning = text(getString(R.string.restricted_scope_warning), 12, color(R.color.warning_ink));
        warning.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        warning.setVisibility(wasRestricted ? View.VISIBLE : View.GONE);
        content.addView(warning);
        CheckBox calls = scopeChoice(content, R.string.scope_calls_short, BackupOptions.includeCalls(this), 0);
        content.addView(text(getString(R.string.scope_calls_subtitle), 12, color(R.color.muted)));

        Runnable refresh = () -> {
            attachments.setEnabled(messages.isChecked());
            int count = Integer.bitCount(selectedTypes(types, bits));
            attachments.setText(attachments.isChecked() && count > 0 && count < types.length
                    ? getString(R.string.scope_attachments_partial, getString(R.string.scope_attachments), count)
                    : getString(R.string.scope_attachments));
            for (CheckBox type : types) type.setEnabled(messages.isChecked() && attachments.isChecked());
        };
        refresh.run();
        messages.setOnCheckedChangeListener((button, checked) -> {
            if (!checked) restricted.setChecked(false);
            refresh.run();
        });
        restricted.setOnCheckedChangeListener((button, checked) -> {
            if (checked) messages.setChecked(true);
            warning.setVisibility(checked ? View.VISIBLE : View.GONE);
        });
        attachments.setOnCheckedChangeListener((button, checked) -> {
            if (checked && selectedTypes(types, bits) == 0) {
                for (CheckBox type : types) type.setChecked(true);
            }
            refresh.run();
        });
        for (CheckBox type : types) type.setOnCheckedChangeListener((button, checked) -> {
            if (!checked && selectedTypes(types, bits) == 0) attachments.setChecked(false);
            else refresh.run();
        });
        new AlertDialog.Builder(this).setTitle(getString(R.string.scope_dialog_title))
                .setView(scroll)
                .setNegativeButton(getString(R.string.action_cancel), null)
                .setPositiveButton(getString(R.string.action_save), (dialog, which) -> {
                    boolean scheduleWasEnabled = ScheduleManager.enabled(this);
                    boolean hadPausedSchedule = ScheduleManager.restrictedSchedulePaused(this);
                    BackupOptions.saveScope(this, messages.isChecked(), calls.isChecked(), restricted.isChecked(),
                            attachments.isChecked(), selectedTypes(types, bits));
                    if (!restricted.isChecked()) {
                        offerRestrictedSmsRoleSwitchBack();
                        restrictedSmsRoleChangedByUs = false;
                        restrictedPreviousSmsPackage = null;
                        getSharedPreferences(RESTRICTED_ROLE_PREFS, MODE_PRIVATE).edit().clear().apply();
                    }
                    refreshScope();
                    refreshSchedule();
                    if (restricted.isChecked() && scheduleWasEnabled) {
                        new AlertDialog.Builder(this)
                                .setTitle(getString(R.string.restricted_schedule_disabled_title))
                                .setMessage(getString(R.string.restricted_schedule_disabled_message))
                                .setPositiveButton(getString(R.string.action_continue), null).show();
                    } else if (!restricted.isChecked() && wasRestricted && hadPausedSchedule
                            && ScheduleManager.enabled(this)) {
                        new AlertDialog.Builder(this)
                                .setTitle(getString(R.string.restricted_schedule_restored_title))
                                .setMessage(getString(R.string.restricted_schedule_restored_message))
                                .setPositiveButton(getString(R.string.action_continue), null).show();
                    }
                }).show();
    }

    private static int selectedTypes(CheckBox[] types, int[] bits) {
        int mask = 0;
        for (int i = 0; i < types.length; i++) if (types[i].isChecked()) mask |= bits[i];
        return mask;
    }

    private String[] permissionsForScopes(boolean restore) {
        List<String> permissions = new ArrayList<>();
        if (BackupOptions.includeSms(this) || BackupOptions.includeRestrictedMessages(this))
            permissions.add(Manifest.permission.READ_SMS);
        if (BackupOptions.includeCalls(this)) permissions.add(Manifest.permission.READ_CALL_LOG);
        if (restore && BackupOptions.includeCalls(this)) permissions.add(Manifest.permission.WRITE_CALL_LOG);
        return permissions.toArray(new String[0]);
    }

    private void explainAndRequestSchedulePermissions() {
        String[] required = permissionsForScopes(false);
        if (required.length == 0) { chooseScope(); return; }
        new AlertDialog.Builder(this).setTitle(getString(R.string.permission_title))
                .setMessage(getString(R.string.permission_backup_message))
                .setNegativeButton(getString(R.string.action_cancel), null)
                .setPositiveButton(getString(R.string.action_continue), (dialog, which) ->
                        requestPermissions(required, REQUEST_SCHEDULE_PERMISSIONS)).show();
    }

    private void openEncryptionSetup() { openEncryptionSetup(null); }

    private void openEncryptionSetup(Runnable afterSaved) {
        if (encryptionSwitch == null) return;
        boolean wasEncrypted = BackupOptions.encrypted(this);
        if (!wasEncrypted) {
            changingEncryption = true;
            encryptionSwitch.setChecked(true);
            changingEncryption = false;
        }
        if (!EncryptionPassword.isUsable(this)) {
            askManualEncryptionPassword(afterSaved == null ? () -> {} : afterSaved, !wasEncrypted);
        } else if (afterSaved != null) {
            afterSaved.run();
        }
    }

    private void openExactAlarmSettings() {
        try {
            if (Build.VERSION.SDK_INT >= 31) startActivity(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:" + getPackageName())));
            else openSettings();
        } catch (Exception ignored) { openSettings(); }
    }

    private boolean ensureRestrictedMessagesSmsRole() {
        if (!BackupOptions.includeRestrictedMessages(this) || isDefaultSmsApp()) return true;
        promptForRestrictedMessagesSmsRole();
        return false;
    }

    private void promptForRestrictedMessagesSmsRole() {
        if (isDefaultSmsApp()) return;
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.restricted_default_sms_title))
                .setMessage(getString(R.string.restricted_default_sms_message))
                .setNegativeButton(getString(R.string.action_cancel), null)
                .setPositiveButton(getString(R.string.restricted_default_sms_action), (dialog, which) -> {
                    pendingBackupAfterSmsRole = true;
                    restrictedSmsRoleRequestPending = true;
                    restrictedPreviousSmsPackage = defaultSmsPackage();
                    switchBackDialogShown = false;
                    getSharedPreferences(RESTORE_SMS_ROLE_PREFS, MODE_PRIVATE).edit()
                            .putBoolean("switch_back_pending", true).putString("switch_back_reason", "restricted")
                            .putString("previous_package", restrictedPreviousSmsPackage).apply();
                    if (!requestDefaultSmsRole()) {
                        pendingBackupAfterSmsRole = false;
                        restrictedSmsRoleRequestPending = false;
                        showRestrictedSmsRoleFailure();
                    }
                }).show();
    }

    private void showRestrictedSmsRoleFailure() {
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.restricted_default_sms_unavailable_title))
                .setMessage(getString(R.string.restricted_default_sms_unavailable_message))
                .setPositiveButton(getString(R.string.action_ok), null)
                .show();
    }

    private void offerRestrictedSmsRoleSwitchBack() {
        if (RestoreSession.isSmsRestoreActive() || !restrictedSmsRoleChangedByUs || !isDefaultSmsApp()) return;
        SharedPreferences.Editor editor = getSharedPreferences(RESTORE_SMS_ROLE_PREFS, MODE_PRIVATE).edit()
                .putBoolean("switch_back_pending", true)
                .putString("switch_back_reason", "restricted");
        if (restrictedPreviousSmsPackage != null) editor.putString("previous_package", restrictedPreviousSmsPackage);
        editor.apply();
        if (!switchBackDialogShown) showSwitchBackDialog();
    }

    private void refreshStatus() {
        if (status == null) return;
        SharedPreferences prefs = ScheduleManager.prefs(this);
        long manualSuccess = prefs.getLong("manual_last_success", 0);
        long manualAttempt = prefs.getLong("manual_last_attempt", 0);
        long scheduledSuccess = prefs.getLong("last_success", 0);
        long scheduledAttempt = prefs.getLong("last_attempt", 0);
        String scheduledError = prefs.getString("last_error", "");
        String manualError = prefs.getString("manual_last_error", "");
        long latestSuccess = Math.max(manualSuccess, scheduledSuccess);
        boolean scheduledFailed = !scheduledError.isEmpty() && scheduledAttempt >= latestSuccess
                && scheduledAttempt > 0;
        boolean manualFailed = !manualError.isEmpty() && manualAttempt >= latestSuccess && manualAttempt > 0;
        if (scheduledFailed && (!manualFailed || scheduledAttempt >= manualAttempt)) {
                    setStatus(getString(R.string.status_backup_failed, formatStatusTime(scheduledAttempt)),
                            getString(R.string.status_detail_error, getString(R.string.status_scheduled_backup), scheduledError));
        } else if (manualFailed) {
                    setStatus(getString(R.string.status_backup_failed, formatStatusTime(manualAttempt)),
                            getString(R.string.status_detail_error, getString(R.string.status_manual_backup), manualError));
        } else {
            if (latestSuccess > 0) {
                String source = scheduledSuccess >= manualSuccess
                        ? getString(R.string.status_scheduled_backup)
                        : getString(R.string.status_manual_backup);
                String prefix = scheduledSuccess >= manualSuccess ? "last_" : "manual_last_";
                int omitted = prefs.getInt(prefix + "omitted_attachments", 0);
                boolean checkAccess = prefs.getBoolean(prefix + "check_access", false);
                String detail = BackupSummaryFormatter.withWarnings(this, omitted, checkAccess,
                        BackupSummaryFormatter.withExclusions(this, source,
                                prefs.getInt(prefix + "excluded_attachments", 0), prefs.getInt(prefix + "skipped_mms", 0)));
                setStatus(getString(R.string.status_last_backup, formatStatusTime(latestSuccess)), detail);
            } else {
                setStatus(getString(R.string.status_ready), null);
            }
        }
    }

    private String formatStatusTime(long time) {
        return java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,
                java.text.DateFormat.SHORT, Locale.getDefault()).format(new Date(time));
    }

    @Override protected void onResume() {
        super.onResume();
        updateNotificationCount();
        ManualBackupService.clearResolvedReminder(this);
        resumed = true;
        ManualBackupService.listeners.add(backupListener);
        RestoreSession.addSmsRoleReleaseListener(onRestoreSmsRoleReleased);
        ScheduleManager.reconcile(this);
        refreshStatus(); refreshFolder(); refreshSchedule(); refreshRetention(); refreshScope(); refreshBatteryBanner();
        renderRestore();
        renderManualBackup();
        if (restrictedSmsRoleRequestPending) checkRestrictedSmsRoleAndContinue(0);
        checkSmsRoleAndContinue();
        maybeOpenPendingSmsSwitchBack();
        if (restoreInterrupted) {
            restoreInterrupted = false;
            if (!switchBackDialogShown) {
                Toast.makeText(this, getString(R.string.notice_failed_title), Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override protected void onPause() {
        resumed = false;
        ManualBackupService.listeners.remove(backupListener);
        RestoreSession.removeSmsRoleReleaseListener(onRestoreSmsRoleReleased);
        restoreRoleChecks.removeCallbacks(verifyRestoreSmsRole);
        super.onPause();
    }

    private void maybeOpenPendingSmsSwitchBack() {
        if (!resumed || operationBusy || restoreSession != null
                || restrictedSmsRoleRequestPending || switchBackSettingsOpened || switchBackDialogShown) return;
        if (RestoreSession.hasPendingSmsSwitchBack(getSharedPreferences(RESTORE_SMS_ROLE_PREFS, MODE_PRIVATE))
                && isDefaultSmsApp()) {
            showSwitchBackDialog();
        }
    }

    private String retentionLabel(Context context) {
        RetentionPolicy policy = ScheduleManager.retentionPolicy(context);
        if (policy.keepAll()) return context.getString(R.string.retention_all_sets);
        if (policy.mode == RetentionPolicy.Mode.PERIODIC) {
            return context.getString(R.string.retention_periodic_summary,
                    context.getString(R.string.retention_periodic_title),
                    policy.dailyKeep, policy.weeklyKeep, policy.monthlyKeep);
        }
        return context.getResources().getQuantityString(R.plurals.backup_sets_count,
                policy.simpleKeep, policy.simpleKeep);
    }

    private void retentionDialog() {
        RetentionPolicy current = ScheduleManager.retentionPolicy(this);
        final AlertDialog[] dialog = new AlertDialog[1];
        LinearLayout titleBox = new LinearLayout(this); titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setPadding(dp(24), dp(20), dp(24), 0);
        titleBox.addView(text(getString(R.string.retention_dialog_title), 18, color(R.color.text_primary)));
        TextView currentValue = text(getString(R.string.retention_current, retentionLabel(this)), 12, color(R.color.muted));
        currentValue.setPadding(0, dp(6), 0, 0); titleBox.addView(currentValue);

        LinearLayout form = new LinearLayout(this); form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), dp(4), dp(24), 0);
        form.addView(optionRow(getString(R.string.retention_simple_title), getString(R.string.retention_simple_tag),
                getString(R.string.retention_note_simple), R.color.good,
                getString(R.string.retention_explain_simple), current.mode == RetentionPolicy.Mode.SIMPLE,
                v -> { if (dialog[0] != null) dialog[0].dismiss(); keepCountDialog(); }));
        View divider = new View(this); divider.setBackgroundColor(color(R.color.button_surface));
        LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(-1, dp(1));
        dividerParams.setMargins(dp(4), dp(6), dp(4), dp(6)); form.addView(divider, dividerParams);
        form.addView(optionRow(getString(R.string.retention_periodic_title), getString(R.string.retention_advanced),
                getString(R.string.retention_note_advanced), R.color.amber,
                getString(R.string.retention_explain_periodic), current.mode == RetentionPolicy.Mode.PERIODIC,
                v -> { if (dialog[0] != null) dialog[0].dismiss(); periodicRetentionDialog(); }));
        ScrollView scroll = new ScrollView(this); scroll.setVerticalScrollBarEnabled(false); scroll.addView(form);
        dialog[0] = new AlertDialog.Builder(this).setCustomTitle(titleBox).setView(scroll)
                .setNegativeButton(getString(R.string.action_cancel), null).create();
        dialog[0].show();
    }

    private LinearLayout optionRow(String title, String tag, String note, int noteColor,
            String subtitle, boolean selected, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL); row.setPadding(dp(2), dp(6), dp(2), dp(6));
        RadioButton radio = new RadioButton(this); radio.setChecked(selected); radio.setClickable(false); radio.setFocusable(false);
        LinearLayout words = new LinearLayout(this); words.setOrientation(LinearLayout.VERTICAL);
        if (note != null) words.addView(text(note, 11, color(noteColor)));
        LinearLayout titleLine = new LinearLayout(this); titleLine.setOrientation(LinearLayout.HORIZONTAL);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);
        titleLine.addView(text(title, 14, color(R.color.text_primary)), new LinearLayout.LayoutParams(0, -2, 1));
        titleLine.addView(text(tag, 11, color(R.color.muted))); words.addView(titleLine);
        words.addView(text(subtitle, 11, color(R.color.muted)));
        LinearLayout.LayoutParams wordParams = new LinearLayout.LayoutParams(0, -2, 1);
        wordParams.setMarginEnd(dp(12)); row.addView(words, wordParams);
        row.addView(radio, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, -2));
        row.setOnClickListener(onClick); return row;
    }

    private void keepCountDialog() {
        RetentionPolicy current = ScheduleManager.retentionPolicy(this);
        int[] values = {1, 3, 5, 10, RetentionPolicy.KEEP_ALL};
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) {
            labels[i] = values[i] == RetentionPolicy.KEEP_ALL
                    ? getString(R.string.retention_all_sets)
                    : getResources().getQuantityString(R.plurals.backup_sets_count, values[i], values[i]);
        }
        int checked = 0;
        for (int i = 0; i < values.length; i++) if (values[i] == current.simpleKeep) checked = i;
        LinearLayout form = new LinearLayout(this); form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), dp(8), dp(24), 0); form.addView(text(getString(R.string.retention_keep_title), 18, color(R.color.text_primary)));
        RadioGroup group = new RadioGroup(this); final int[] selected = {checked};
        for (int i = 0; i < values.length; i++) {
            final int option = i; RadioButton button = new RadioButton(this); button.setText(labels[i]);
            button.setTextColor(color(R.color.text_primary)); button.setTextSize(14); button.setId(2000 + i);
            button.setPadding(0, dp(4), 0, dp(4)); button.setOnClickListener(v -> selected[0] = option);
            group.addView(button); if (i == checked) group.check(button.getId());
        }
        group.setPadding(0, dp(10), 0, 0); form.addView(group);
        ScrollView scroll = new ScrollView(this); scroll.setVerticalScrollBarEnabled(false); scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this).setView(scroll)
                .setNegativeButton(getString(R.string.action_back), (d, w) -> { d.dismiss(); retentionDialog(); })
                .setPositiveButton(getString(R.string.action_save), null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            ScheduleManager.saveRetentionPolicy(this, new RetentionPolicy(RetentionPolicy.Mode.SIMPLE,
                    values[selected[0]], current.dailyKeep, current.weeklyKeep, current.monthlyKeep));
            refreshRetention(); dialog.dismiss();
        })); dialog.show();
    }

    private void periodicRetentionDialog() {
        RetentionPolicy current = ScheduleManager.retentionPolicy(this);
        int[] daily = {current.dailyKeep}, weekly = {current.weeklyKeep}, monthly = {current.monthlyKeep};
        final int[][] presets = {{7, 0, 0}, {7, 4, 0}, {7, 4, 3}, {7, 4, 12}};
        final String[] presetNames = {getString(R.string.retention_last_week), getString(R.string.retention_last_month),
                getString(R.string.retention_last_three_months), getString(R.string.retention_last_year)};
        int checkedPreset = presetIndex(presets, daily[0], weekly[0], monthly[0]);
        LinearLayout form = new LinearLayout(this); form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), dp(8), dp(24), 0);
        LinearLayout warning = new LinearLayout(this); warning.setGravity(Gravity.CENTER_VERTICAL);
        warning.setPadding(dp(12), dp(10), dp(12), dp(10)); warning.setBackground(rounded(color(R.color.warning_bg), 12));
        warning.addView(text("⚠", 16, color(R.color.warning_ink)), new LinearLayout.LayoutParams(dp(28), -2));
        warning.addView(text(getString(R.string.retention_warning), 12, color(R.color.warning_ink)), new LinearLayout.LayoutParams(0, -2, 1));
        form.addView(warning); form.addView(text(getString(R.string.retention_periodic_hint), 12, color(R.color.muted)));
        TextView dailyValue = text(String.valueOf(daily[0]), 18, color(R.color.text_primary)); dailyValue.setGravity(Gravity.CENTER);
        TextView weeklyValue = text(String.valueOf(weekly[0]), 18, color(R.color.text_primary)); weeklyValue.setGravity(Gravity.CENTER);
        TextView monthlyValue = text(String.valueOf(monthly[0]), 18, color(R.color.text_primary)); monthlyValue.setGravity(Gravity.CENTER);
        RadioGroup presetsGroup = new RadioGroup(this);
        Runnable refresh = () -> { dailyValue.setText(String.valueOf(daily[0])); weeklyValue.setText(String.valueOf(weekly[0])); monthlyValue.setText(String.valueOf(monthly[0])); int index = presetIndex(presets, daily[0], weekly[0], monthly[0]); if (index >= 0) presetsGroup.check(1000 + index); else presetsGroup.clearCheck(); };
        for (int i = 0; i < presets.length; i++) { final int option = i; RadioButton button = new RadioButton(this); button.setText(presetNames[i]); button.setTextColor(color(R.color.text_primary)); button.setTextSize(14); button.setId(1000 + i); button.setPadding(0, dp(4), 0, dp(4)); button.setOnClickListener(v -> { daily[0] = presets[option][0]; weekly[0] = presets[option][1]; monthly[0] = presets[option][2]; refresh.run(); }); presetsGroup.addView(button); }
        if (checkedPreset >= 0) presetsGroup.check(1000 + checkedPreset); form.addView(presetsGroup);
        TextView advancedToggle = text(getString(R.string.retention_advanced), 12, color(R.color.link)); advancedToggle.setPadding(0, dp(8), 0, 0); form.addView(advancedToggle);
        LinearLayout advanced = new LinearLayout(this); advanced.setOrientation(LinearLayout.VERTICAL);
        advanced.addView(stepperRow(getString(R.string.retention_daily), getString(R.string.retention_daily_hint), daily, dailyValue, refresh));
        advanced.addView(stepperRow(getString(R.string.retention_weekly), getString(R.string.retention_weekly_hint), weekly, weeklyValue, refresh));
        advanced.addView(stepperRow(getString(R.string.retention_monthly), getString(R.string.retention_monthly_hint), monthly, monthlyValue, refresh));
        form.addView(advanced); advanced.setVisibility(checkedPreset < 0 ? View.VISIBLE : View.GONE);
        advancedToggle.setOnClickListener(v -> advanced.setVisibility(advanced.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        ScrollView scroll = new ScrollView(this); scroll.setVerticalScrollBarEnabled(false); scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this).setView(scroll)
                .setNegativeButton(getString(R.string.action_back), (d, w) -> { d.dismiss(); retentionDialog(); })
                .setPositiveButton(getString(R.string.action_save), null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (daily[0] + weekly[0] + monthly[0] == 0) { Toast.makeText(this, getString(R.string.retention_need_one), Toast.LENGTH_LONG).show(); return; }
            ScheduleManager.saveRetentionPolicy(this, new RetentionPolicy(RetentionPolicy.Mode.PERIODIC, current.simpleKeep, daily[0], weekly[0], monthly[0])); refreshRetention(); dialog.dismiss();
        })); dialog.show();
    }

    private int presetIndex(int[][] presets, int daily, int weekly, int monthly) {
        for (int i = 0; i < presets.length; i++) if (presets[i][0] == daily && presets[i][1] == weekly && presets[i][2] == monthly) return i;
        return -1;
    }

    private LinearLayout stepperRow(String title, String hint, int[] holder, TextView value, Runnable onChange) {
        LinearLayout row = new LinearLayout(this); row.setGravity(Gravity.CENTER_VERTICAL); row.setPadding(dp(14), dp(10), dp(14), dp(10)); row.setBackground(rounded(color(R.color.panel), 13));
        LinearLayout words = new LinearLayout(this); words.setOrientation(LinearLayout.VERTICAL); words.addView(text(title, 14, color(R.color.text_primary))); words.addView(text(hint, 11, color(R.color.muted)));
        LinearLayout.LayoutParams wordParams = new LinearLayout.LayoutParams(0, -2, 1); wordParams.setMarginEnd(dp(10)); row.addView(words, wordParams);
        TextView minus = stepButton("−"), plus = stepButton("+");
        minus.setOnClickListener(v -> { if (holder[0] > 0) { holder[0]--; value.setText(String.valueOf(holder[0])); onChange.run(); } });
        plus.setOnClickListener(v -> { if (holder[0] < 99) { holder[0]++; value.setText(String.valueOf(holder[0])); onChange.run(); } });
        row.addView(minus, new LinearLayout.LayoutParams(dp(46), dp(42))); row.addView(value, new LinearLayout.LayoutParams(dp(48), dp(42))); row.addView(plus, new LinearLayout.LayoutParams(dp(46), dp(42)));
        return row;
    }

    private TextView stepButton(String glyph) { TextView button = text(glyph, 22, color(R.color.accent_ink)); button.setGravity(Gravity.CENTER); button.setBackground(rounded(color(R.color.accent), 12)); return button; }

    static EditText passwordField(Context context, int hint, boolean creating) {
        EditText field = new EditText(context);
        field.setHint(hint);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_YES);
        // AndroidX HintConstants.AUTOFILL_HINT_NEW_PASSWORD has no framework constant.
        field.setAutofillHints(creating ? "newPassword" : View.AUTOFILL_HINT_PASSWORD);
        return field;
    }

    private void askManualEncryptionPassword(Runnable saved, boolean revertOnCancel) {
        LinearLayout fields = new LinearLayout(this); fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(dp(22), 0, dp(22), 0);
        EditText password = passwordField(this, R.string.password_hint, true);
        fields.addView(password, new LinearLayout.LayoutParams(-1, dp(52)));
        EditText repeat = passwordField(this, R.string.password_repeat_hint, true);
        fields.addView(repeat, new LinearLayout.LayoutParams(-1, dp(52)));
        Runnable revert = () -> {
            if (revertOnCancel) {
                changingEncryption = true;
                encryptionSwitch.setChecked(false);
                changingEncryption = false;
                BackupOptions.setEncrypted(this, false);
            }
        };
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.encryption_set_password_title))
                .setMessage(getString(R.string.encryption_set_password_message))
                .setView(fields)
                .setNegativeButton(getString(R.string.action_cancel), (d, w) -> revert.run())
                .setPositiveButton(getString(R.string.action_continue), null).create();
        dialog.setOnCancelListener(d -> revert.run());
        dialog.setOnDismissListener(d -> { password.setText(""); repeat.setText(""); });
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (password.length() < 8) { password.setError(getString(R.string.password_error_length)); return; }
            if (!TextUtils.equals(password.getText(), repeat.getText())) { repeat.setError(getString(R.string.password_error_mismatch)); return; }
            char[] secret = new char[password.length()];
            password.getText().getChars(0, secret.length, secret, 0);
            try {
                EncryptionPassword.save(this, secret);
                BackupOptions.setEncrypted(this, true);
                dialog.dismiss();
                saved.run();
            } catch (Exception error) {
                revert.run();
                Toast.makeText(this, getString(R.string.error_generic), Toast.LENGTH_LONG).show();
            } finally {
                java.util.Arrays.fill(secret, '\0');
                password.setText(""); repeat.setText("");
            }
        }));
        dialog.show();
        password.requestFocus();
    }

    private void encryptionChanged(boolean enabled) {
        if (changingEncryption) return;
        if (enabled) {
            if (EncryptionPassword.isUsable(this)) {
                BackupOptions.setEncrypted(this, true);
            } else {
                askManualEncryptionPassword(() -> {}, true);
            }
            return;
        }
        new AlertDialog.Builder(this).setTitle(getString(R.string.encryption_disable_title))
                .setMessage(getString(R.string.encryption_disable_message))
                .setNegativeButton(getString(R.string.action_cancel), (dialog, which) -> {
                    changingEncryption = true; encryptionSwitch.setChecked(true); changingEncryption = false;
                })
                .setPositiveButton(getString(R.string.encryption_disable_action), (dialog, which) -> {
                    BackupOptions.setEncrypted(this, false);
                    EncryptionPassword.clear(this);
                    ScheduleManager.reconcile(this);
                    refreshSchedule();
                }).setOnCancelListener(dialog -> {
                    changingEncryption = true; encryptionSwitch.setChecked(true); changingEncryption = false;
                }).show();
    }

    private void updateNotificationCount() {
        String[] keys = {NotificationSettings.SUCCESS, NotificationSettings.WARNING, NotificationSettings.ERROR};
        int count = 0;
        try {
            android.app.NotificationManager manager = getSystemService(android.app.NotificationManager.class);
            for (String key : keys) {
                if (NotificationSettings.resultChannel(this, manager, key, false) != null
                        || NotificationSettings.resultChannel(this, manager, key, true) != null) count++;
            }
        } catch (RuntimeException unavailable) { count = 0; }
        notificationValue.setText(getString(R.string.notifications_enabled_count, count, keys.length));
    }

    private void notificationDialog() {
        LinearLayout options = new LinearLayout(this);
        options.setOrientation(LinearLayout.VERTICAL);
        applyLocaleDirection(options);
        options.addView(notificationSwitch(NotificationSettings.SUCCESS, R.string.notifications_success,
                R.string.notifications_success_detail, 0));
        options.addView(notificationSwitch(NotificationSettings.WARNING, R.string.notifications_warning,
                R.string.notifications_warning_detail, R.string.notifications_warning_confirm));
        options.addView(notificationSwitch(NotificationSettings.ERROR, R.string.notifications_error,
                R.string.notifications_error_detail, R.string.notifications_error_confirm));
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(options);
        new AlertDialog.Builder(this).setTitle(R.string.notifications_title).setView(scroll)
                .setNeutralButton(R.string.notifications_system, (dialog, which) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
                    } catch (RuntimeException unavailable) { openSettings(); }
                })
                .setPositiveButton(android.R.string.ok, null).show();
    }

    private Switch notificationSwitch(String key, int title, int detail, int confirmation) {
        Switch toggle = new Switch(this);
        String name = getString(title);
        SpannableString label = new SpannableString(name + "\n" + getString(detail));
        int start = name.length() + 1;
        label.setSpan(new RelativeSizeSpan(.85f), start, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        label.setSpan(new ForegroundColorSpan(color(R.color.subtitle)), start, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        toggle.setText(label);
        toggle.setTextColor(color(R.color.text_primary));
        toggle.setTextSize(16);
        toggle.setSwitchPadding(dp(12));
        toggle.setPadding(dp(24), dp(12), dp(24), dp(12));
        toggle.setChecked(NotificationSettings.enabled(this, key));
        toggle.setOnCheckedChangeListener((button, enabled) -> {
            if (enabled == NotificationSettings.enabled(this, key)) return;
            if (enabled || confirmation == 0) {
                NotificationSettings.setEnabled(this, key, enabled);
                updateNotificationCount();
                return;
            }
            button.setChecked(true);
            new AlertDialog.Builder(this).setMessage(confirmation)
                    .setNegativeButton(R.string.notifications_keep, null)
                    .setPositiveButton(R.string.notifications_disable, (dialog, which) -> {
                        NotificationSettings.setEnabled(this, key, false);
                        button.setChecked(false);
                        updateNotificationCount();
                    }).show();
        });
        return toggle;
    }

    private void showDisplayMenu() {
        final AlertDialog[] menu = new AlertDialog[1];
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(8), dp(4), dp(8), 0);

        TextView themeValue = text(themeLabel(), 13, color(R.color.link));
        content.addView(setting(getString(R.string.display_theme),
                getString(R.string.display_theme_subtitle), themeValue,
                v -> { if (menu[0] != null) menu[0].dismiss(); showThemeDialog(); }),
                new LinearLayout.LayoutParams(-1, -2));

        TextView languageValue = text(languageLabel(), 13, color(R.color.link));
        LinearLayout.LayoutParams languageParams = new LinearLayout.LayoutParams(-1, -2);
        languageParams.setMargins(0, dp(8), 0, 0);
        content.addView(setting(getString(R.string.display_language),
                getString(R.string.display_language_subtitle), languageValue,
                v -> { if (menu[0] != null) menu[0].dismiss(); languageDialog(); }), languageParams);

        menu[0] = new AlertDialog.Builder(this).setTitle(getString(R.string.display_title))
                .setView(content).setNegativeButton(getString(R.string.action_cancel), null).create();
        menu[0].show();
    }

    private String themeLabel() {
        switch (ThemeMode.get(this)) {
            case ThemeMode.LIGHT: return getString(R.string.display_light);
            case ThemeMode.DARK: return getString(R.string.display_dark);
            default: return getString(R.string.display_system);
        }
    }

    private String languageLabel() {
        String tag = LocaleHelper.currentTag(this);
        return tag == null || tag.isEmpty() ? getString(R.string.language_system_default)
                : LocaleHelper.displayName(tag);
    }

    private void showThemeDialog() {
        String[] choices = {getString(R.string.display_system), getString(R.string.display_light), getString(R.string.display_dark)};
        new AlertDialog.Builder(this).setTitle(getString(R.string.display_dialog_title))
                .setSingleChoiceItems(choices, ThemeMode.get(this), (dialog, which) -> {
                    ThemeMode.set(this, which);
                    dialog.dismiss();
                    recreate();
                }).setNegativeButton(getString(R.string.action_cancel), null).show();
    }

    private void languageDialog() {
        String[] tags = LocaleHelper.SUPPORTED;
        String[] labels = new String[tags.length];
        for (int i = 0; i < tags.length; i++) {
            labels[i] = tags[i].isEmpty() ? getString(R.string.language_system_default)
                    : LocaleHelper.displayName(tags[i]);
        }
        String current = LocaleHelper.currentTag(this);
        int checked = 0;
        for (int i = 0; i < tags.length; i++) if (tags[i].equals(current)) { checked = i; break; }
        new AlertDialog.Builder(this).setTitle(getString(R.string.display_language))
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    LocaleHelper.setLanguage(this, tags[which]);
                    dialog.dismiss(); recreate();
                }).setNegativeButton(getString(R.string.action_cancel), null).show();
    }

    private boolean batteryOptimizationActive() {
        android.os.PowerManager power = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
        return power != null && !power.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void refreshBatteryBanner() {
        if (batteryBanner == null) return;
        boolean show = ScheduleManager.enabled(this) && batteryOptimizationActive();
        batteryBanner.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) batteryBanner.setText(getString(R.string.battery_banner));
    }

    private void openBatterySettings() {
        if (!batteryOptimizationActive()) return;
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception ignored) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignoredAgain) {
                openSettings();
            }
        }
    }

    private void maybeRequestBatteryExemption() {
        if (!batteryOptimizationActive()) return;
        new AlertDialog.Builder(this).setTitle(getString(R.string.battery_nudge_title)).setMessage(getString(R.string.battery_nudge_message))
                .setNegativeButton(getString(R.string.battery_action_later), null)
                .setPositiveButton(getString(R.string.battery_action_allow), (d, w) -> openBatterySettings()).show();
    }

    private LinearLayout setting(String title, String subtitle, TextView value, View.OnClickListener click) {
        LinearLayout box = settingRow(title, subtitle == null ? null : text(subtitle, 12, color(R.color.muted)));
        value.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        value.setMaxLines(2);
        value.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(value, new LinearLayout.LayoutParams(0, -2, 1));
        box.addView(settingChevron(), new LinearLayout.LayoutParams(dp(20), -2));
        makeSettingClickable(box, click);
        return box;
    }

    private TextView settingChevron() {
        TextView arrow = text(isRtl() ? "‹" : "›", 22, color(R.color.muted));
        arrow.setGravity(Gravity.CENTER);
        arrow.setTextDirection(View.TEXT_DIRECTION_LTR);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return arrow;
    }

    private void makeSettingClickable(LinearLayout card, View.OnClickListener click) {
        int ripple = (color(R.color.link) & 0x00ffffff) | 0x26000000;
        card.setForeground(new RippleDrawable(ColorStateList.valueOf(ripple), null, rounded(Color.WHITE, 16)));
        card.setOnClickListener(click);
        card.setFocusable(true);
    }

    private LinearLayout settingToggle(String title, String subtitle, Switch toggle) {
        LinearLayout box = settingRow(title, text(subtitle, 12, color(R.color.muted)));
        box.setPaddingRelative(dp(10), dp(5), dp(4), dp(5));
        toggle.setContentDescription(title);
        box.addView(toggle, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return box;
    }

    private LinearLayout settingRow(String title, TextView subtitle) {
        LinearLayout box = new LinearLayout(this);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setMinimumHeight(dp(48));
        box.setPaddingRelative(dp(12), dp(4), dp(8), dp(4));
        box.setBackground(rounded(color(R.color.panel), 16));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(heading(title, 15, color(R.color.text_primary)));
        if (subtitle != null) {
            subtitle.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
            words.addView(subtitle);
        }
        LinearLayout.LayoutParams label = new LinearLayout.LayoutParams(0, -2, 2);
        label.setMarginEnd(dp(8));
        box.addView(words, label);
        return box;
    }

    private void askRestorePassword(RestoreSession session) {
        LinearLayout fields = new LinearLayout(this); fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(dp(22), 0, dp(22), 0);
        EditText password = passwordField(this, R.string.password_hint, false);
        fields.addView(password, new LinearLayout.LayoutParams(-1, dp(52)));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.dialog_restore_password_title))
                .setMessage(getString(R.string.password_message_restore))
                .setView(fields).setNegativeButton(getString(R.string.action_cancel), (d, w) -> cancelRestore(session))
                .setPositiveButton(getString(R.string.action_restore), null).create();
        dialog.setOnCancelListener(d -> cancelRestore(session));
        dialog.setOnDismissListener(d -> password.setText(""));
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            char[] secret = new char[password.length()];
            password.getText().getChars(0, secret.length, secret, 0);
            password.setText("");
            inspectRestore(secret);
        }));
        restoreDialog = dialog;
        dialog.show();
        password.requestFocus();
    }

    private void setBusy(boolean busy, String message) {
        operationBusy = busy;
        setStatus(message, null); progress.setVisibility(View.GONE);
        if (busy) {
            if (operationDialog == null) {
                LinearLayout content = new LinearLayout(this); content.setOrientation(LinearLayout.VERTICAL);
                content.setPadding(dp(24), dp(4), dp(24), dp(8));
                operationMessage = text(message, 14, color(R.color.text_primary));
                operationMessage.setPadding(0, 0, 0, dp(14)); content.addView(operationMessage);
                operationProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                content.addView(operationProgress, new LinearLayout.LayoutParams(-1, dp(8)));
                operationDialog = new AlertDialog.Builder(this).setView(content).setCancelable(false)
                        .setNegativeButton(R.string.action_cancel, null).create();
                operationDialog.setCanceledOnTouchOutside(false);
            }
            operationMessage.setText(message);
            operationProgress.setIndeterminate(true);
            if (!operationDialog.isShowing()) operationDialog.show();
            Button cancel = operationDialog.getButton(AlertDialog.BUTTON_NEGATIVE);
            boolean checking = restoreSession != null && restoreSession.step == RestoreSession.Step.INSPECTING;
            cancel.setVisibility(restoreSession == null || checking ? View.VISIBLE : View.GONE);
            cancel.setEnabled(true);
            cancel.setOnClickListener(v -> {
                if (restoreSession == null) {
                    ManualBackupService.cancel();
                } else if (restoreSession.step == RestoreSession.Step.INSPECTING) {
                    cancelRestore(restoreSession);
                    setBusy(false, getString(R.string.status_ready));
                }
            });
        } else if (operationDialog != null && operationDialog.isShowing()) {
            operationDialog.dismiss();
        }
        updateOperationControls();
    }

    private void showRecordProgress(String message, int completed, int total) {
        operationMessage.setText(message);
        operationProgress.setIndeterminate(false);
        operationProgress.setMax(Math.max(1, total));
        operationProgress.setProgress(completed);
    }

    private void updateOperationControls() {
        boolean enabled = !operationBusy && restoreSession == null;
        backupButton.setEnabled(enabled); restoreButton.setEnabled(enabled);
        if (includeSms != null) includeSms.setEnabled(enabled);
        if (includeCalls != null) includeCalls.setEnabled(enabled);
        if (encryptionSwitch != null) encryptionSwitch.setEnabled(enabled);
    }

    private void renderManualBackup() {
        ManualBackupService.State state = ManualBackupService.state;
        if (!resumed || isFinishing() || restoreSession != null || state == null) return;
        if (state.running) {
            if (!operationBusy) setBusy(true, getString(R.string.status_backing_up));
            operationMessage.setText(state.message);
            if (state.total > 0) showRecordProgress(state.message,
                    ManualBackupService.percent(state.completed, state.total, true), 100);
            operationDialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(state.cancellable);
        } else if (operationBusy) {
            setBusy(false, state.message);
            if (!state.success) refreshStatus();
            else if (state.title != R.string.notice_backup_complete_title) setStatus(getString(state.title), state.message);
            Toast.makeText(this, state.success ? getString(state.title) : state.message, Toast.LENGTH_LONG).show();
            maybeOpenPendingSmsSwitchBack();
        }
    }

    private void inspectRestore(char[] password) {
        restoreSession.inspect(getApplicationContext(), RESTORE_PREVIEW_EXECUTOR, password);
    }

    private void dismissRestoreDialog() {
        if (restoreDialog == null) return;
        restoreDialog.dismiss();
        restoreDialog = null;
    }

    private void renderRestore() {
        RestoreSession session = restoreSession;
        if (!resumed || session == null) return;
        if (renderedRestoreStep != session.step) {
            dismissRestoreDialog();
            renderedRestoreStep = session.step;
            if (!session.isWorking() && operationBusy) setBusy(false, getString(R.string.status_ready));
            switch (session.step) {
                case PASSWORD -> askRestorePassword(session);
                case HEADER, INSPECTING -> setBusy(true, getString(R.string.status_checking_restore));
                case SELECTION -> showRestoreSelection(session);
                case ROLE_PROMPT -> showRestoreSmsRolePrompt(session);
                case WRITING -> setBusy(true, getString(R.string.status_restoring));
                case DONE -> finishRestore(session);
                default -> { } // Android owns the permission/role request UI.
            }
        }
        if (session.step == RestoreSession.Step.INSPECTING && session.readMiB > 0) {
            operationMessage.setText(getString(R.string.restore_check_progress, session.readMiB));
        }
        if (session.step == RestoreSession.Step.WRITING) {
            String message = getString(R.string.restore_progress,
                    session.completedRecords, session.totalRecords, session.restoredRecords);
            showRecordProgress(ManualBackupService.withPercent(this, message,
                    session.completedRecords, session.totalRecords, false), session.completedRecords, session.totalRecords);
        }
    }

    private void showRestoreSelection(RestoreSession session) {
        ArchiveFormat.PreparedRestore prepared = session.prepared;
        int smsCount = prepared.summary.smsCount;
        int callsCount = prepared.summary.callsCount;
        int messageCount = smsCount + prepared.summary.mmsCount + prepared.summary.rcsCount;

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(22), 0, dp(22), 0);
        content.addView(text(getString(R.string.restore_choose_message), 12, color(R.color.muted)),
                new LinearLayout.LayoutParams(-1, -2));
        if (!prepared.encrypted) {
            TextView warning = text(getString(R.string.restore_unencrypted_warning), 12, color(R.color.call_orange));
            LinearLayout.LayoutParams warningParams = new LinearLayout.LayoutParams(-1, -2);
            warningParams.setMargins(0, dp(8), 0, 0);
            content.addView(warning, warningParams);
        }

        String smsLabel = prepared.summary.mmsCount > 0 || prepared.summary.rcsCount > 0
                ? getString(R.string.restore_messages_option, messageCount)
                : getString(R.string.restore_sms_option, smsCount);
        String callsLabel = getString(R.string.restore_calls_option, callsCount);
        CheckBox sms = new CheckBox(this);
        CheckBox calls = new CheckBox(this);
        sms.setChecked(session.sms);
        calls.setChecked(session.calls);
        sms.setOnCheckedChangeListener((button, checked) -> session.sms = checked);
        calls.setOnCheckedChangeListener((button, checked) -> session.calls = checked);
        sms.setContentDescription(smsLabel);
        calls.setContentDescription(callsLabel);
        sms.setButtonTintList(ColorStateList.valueOf(color(R.color.sms_blue)));
        calls.setButtonTintList(ColorStateList.valueOf(color(R.color.call_orange)));
        sms.setEnabled(messageCount > 0);
        calls.setEnabled(callsCount > 0);
        LinearLayout smsRow = restoreOptionRow(sms, smsLabel);
        LinearLayout callsRow = restoreOptionRow(calls, callsLabel);
        content.addView(smsRow, new LinearLayout.LayoutParams(-1, dp(52)));
        content.addView(callsRow, new LinearLayout.LayoutParams(-1, dp(52)));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.restore_choose_title))
                .setView(content)
                .setNegativeButton(getString(R.string.action_cancel), (d, w) -> cancelRestore(session))
                .setPositiveButton(getString(R.string.action_restore), null)
                .create();
        dialog.setOnCancelListener(d -> cancelRestore(session));
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (!session.sms && !session.calls) {
                Toast.makeText(this, getString(R.string.restore_choose_one), Toast.LENGTH_SHORT).show();
                return;
            }
            requestRestorePermissions(session);
        }));
        restoreDialog = dialog;
        dialog.show();
    }

    private LinearLayout restoreOptionRow(CheckBox box, String label) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(box, new LinearLayout.LayoutParams(dp(48), dp(52)));
        TextView words = text(label, 14, color(R.color.text_primary));
        row.addView(words, new LinearLayout.LayoutParams(0, -1, 1));
        row.setOnClickListener(v -> { if (box.isEnabled()) box.toggle(); });
        return row;
    }

    private void cancelRestore(RestoreSession session) {
        if (restoreSession != session) return;
        restoreSession = null;
        renderedRestoreStep = null;
        session.abandon();
        dismissRestoreDialog();
        updateOperationControls();
    }

    private void requestRestorePermissions(RestoreSession session) {
        String[] readPermissions = restoreReadPermissions(session);
        if (!hasPermissions(readPermissions)) {
            session.step = RestoreSession.Step.READ_PERMISSION;
            renderRestore();
            requestPermissions(readPermissions, REQUEST_RESTORE_PERMISSIONS);
            return;
        }
        if (session.calls && checkSelfPermission(Manifest.permission.WRITE_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            session.step = RestoreSession.Step.WRITE_PERMISSION;
            renderRestore();
            requestPermissions(new String[]{Manifest.permission.WRITE_CALL_LOG}, REQUEST_RESTORE_WRITE);
            return;
        }
        continueSelectedRestore(session);
    }

    private String[] restoreReadPermissions(RestoreSession session) {
        List<String> permissions = new ArrayList<>();
        if (session.sms) permissions.add(Manifest.permission.READ_SMS);
        if (session.calls) permissions.add(Manifest.permission.READ_CALL_LOG);
        return permissions.toArray(new String[0]);
    }

    private void handleRestorePermissionsResult(int requestCode, int[] grants) {
        RestoreSession session = restoreSession;
        boolean read = requestCode == REQUEST_RESTORE_PERMISSIONS;
        if (session == null || session.step != (read ? RestoreSession.Step.READ_PERMISSION
                : RestoreSession.Step.WRITE_PERMISSION)) return;
        String[] required = read ? restoreReadPermissions(session) : new String[]{Manifest.permission.WRITE_CALL_LOG};
        if (grants.length == 0 || !hasPermissions(required)) {
            session.finish(R.string.permission_denied);
        } else {
            requestRestorePermissions(session);
        }
    }

    private void continueSelectedRestore(RestoreSession session) {
        if (!session.sms || isDefaultSmsApp()) {
            runRestore(session);
            return;
        }
        session.step = RestoreSession.Step.ROLE_PROMPT;
        renderRestore();
    }

    private void showRestoreSmsRolePrompt(RestoreSession session) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.restore_default_sms_title))
                .setMessage(getString(R.string.restore_default_sms_message))
                .setNegativeButton(getString(R.string.restore_default_sms_cancel), (d, w) -> cancelRestore(session))
                .setPositiveButton(getString(R.string.restore_default_sms_action), (d, w) -> {
                    if (!session.armSmsSwitchBack(getSharedPreferences(RESTORE_SMS_ROLE_PREFS, MODE_PRIVATE),
                            defaultSmsPackage())) {
                        session.finish(R.string.error_generic);
                        return;
                    }
                    session.step = RestoreSession.Step.ROLE_REQUEST;
                    renderRestore();
                    if (!requestDefaultSmsRole()) {
                        if (!isDefaultSmsApp()) {
                            getSharedPreferences(RESTORE_SMS_ROLE_PREFS, MODE_PRIVATE).edit().clear().apply();
                        }
                        session.finish(R.string.restore_default_sms_unavailable_message);
                    }
                }).create();
        dialog.setOnCancelListener(d -> cancelRestore(session));
        restoreDialog = dialog;
        dialog.show();
    }

    private void showSmsRoleFailure() {
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.restore_default_sms_unavailable_title))
                .setMessage(getString(R.string.restore_default_sms_unavailable_message))
                .setPositiveButton(getString(R.string.action_ok), null)
                .show();
    }

    private String defaultSmsPackage() {
        try { return Telephony.Sms.getDefaultSmsPackage(this); }
        catch (Exception ignored) { return null; }
    }

    private boolean isDefaultSmsApp() {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                RoleManager roles = (RoleManager) getSystemService(RoleManager.class);
                if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_SMS)
                        && roles.isRoleHeld(RoleManager.ROLE_SMS)) return true;
            } catch (RuntimeException ignored) { }
        }
        return getPackageName().equals(defaultSmsPackage());
    }

    private boolean requestDefaultSmsRole() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                RoleManager roles = (RoleManager) getSystemService(RoleManager.class);
                if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_SMS)) {
                    startActivityForResult(roles.createRequestRoleIntent(RoleManager.ROLE_SMS), REQUEST_SMS_ROLE);
                    return true;
                }
            }
            Intent change = new Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT);
            change.putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, getPackageName());
            startActivityForResult(change, REQUEST_SMS_ROLE);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void handleSmsRoleResult(int resultCode) {
        RestoreSession session = restoreSession;
        if (session != null && session.step == RestoreSession.Step.ROLE_REQUEST) {
            // The chooser may return before the new holder is visible.
            session.smsRoleResultAccepted = resultCode == RESULT_OK;
            session.smsRoleCheckDeadline = SystemClock.elapsedRealtime()
                    + MAX_SMS_ROLE_CHECKS * SMS_ROLE_CHECK_DELAY_MS;
            session.step = RestoreSession.Step.ROLE_CHECK;
            checkSmsRoleAndContinue();
        } else if (restrictedSmsRoleRequestPending && resumed) {
            checkRestrictedSmsRoleAndContinue(0);
        }
    }

    private void checkRestrictedSmsRoleAndContinue(int attempt) {
        if (!resumed || !restrictedSmsRoleRequestPending) return;
        if (isDefaultSmsApp()) {
            restrictedSmsRoleRequestPending = false;
            restrictedSmsRoleChangedByUs = true;
            SharedPreferences.Editor editor = getSharedPreferences(RESTRICTED_ROLE_PREFS, MODE_PRIVATE).edit()
                    .putBoolean("changed_by_us", true);
            if (restrictedPreviousSmsPackage == null) editor.remove("previous_package");
            else editor.putString("previous_package", restrictedPreviousSmsPackage);
            editor.apply();
            if (pendingBackupAfterSmsRole) {
                pendingBackupAfterSmsRole = false;
                createManualBackup();
            }
        } else if (attempt < MAX_SMS_ROLE_CHECKS) {
            restoreRoleChecks.postDelayed(
                    () -> checkRestrictedSmsRoleAndContinue(attempt + 1), SMS_ROLE_CHECK_DELAY_MS);
        } else {
            pendingBackupAfterSmsRole = false;
            restrictedSmsRoleRequestPending = false;
            showRestrictedSmsRoleFailure();
        }
    }

    private void checkSmsRoleAndContinue() {
        RestoreSession session = restoreSession;
        if (!resumed || session == null || session.step != RestoreSession.Step.ROLE_CHECK) return;
        if (isDefaultSmsApp()) {
            if (session.smsRoleResultAccepted) runRestore(session);
            else session.finish(R.string.restore_default_sms_unavailable_message);
        } else if (SystemClock.elapsedRealtime() < session.smsRoleCheckDeadline) {
            restoreRoleChecks.postDelayed(verifyRestoreSmsRole, SMS_ROLE_CHECK_DELAY_MS);
        } else {
            // The chooser existed, so keep the marker in case the role becomes visible later.
            session.finish(R.string.restore_default_sms_unavailable_message);
        }
    }

    private void openPreviousSmsAppChooser() {
        if (RestoreSession.isSmsRestoreActive()) return;
        try {
            Intent selector = new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS);
            startActivityForResult(selector, REQUEST_SMS_SWITCH_BACK);
            switchBackSettingsOpened = true;
        } catch (Exception ignored) {
            try {
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS), REQUEST_SMS_SWITCH_BACK);
                switchBackSettingsOpened = true;
            } catch (Exception ignoredAgain) {
                openSettings();
            }
        }
    }

    private void showSwitchBackDialog() {
        switchBackDialogShown = true;
        SharedPreferences rolePrefs = getSharedPreferences(RESTORE_SMS_ROLE_PREFS, MODE_PRIVATE);
        String reason = rolePrefs.getString("switch_back_reason", "restore");
        boolean backup = "backup".equals(reason);
        boolean restricted = "restricted".equals(reason);
        boolean failed = "restore_failed".equals(reason);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(getString(failed ? R.string.restore_failed_switch_back_title
                        : backup ? R.string.backup_switch_back_title
                        : restricted ? R.string.restricted_switch_back_title : R.string.restore_switch_back_title))
                .setMessage(getString(failed ? R.string.restore_failed_switch_back_message
                        : backup ? R.string.backup_switch_back_message
                        : restricted ? R.string.restricted_switch_back_message : R.string.restore_switch_back_message))
                .setNegativeButton(getString(R.string.restore_switch_back_later), null)
                .setPositiveButton(getString(backup ? R.string.backup_switch_back_action
                        : restricted ? R.string.restricted_switch_back_action : R.string.restore_switch_back_action),
                        (d, w) -> openPreviousSmsAppChooser())
                .create();
        dialog.show();
    }

    private void runRestore(RestoreSession session) {
        // Also remember to switch back if this app already held the role at the start.
        if (session.sms && !session.armSmsSwitchBack(getSharedPreferences(RESTORE_SMS_ROLE_PREFS, MODE_PRIVATE), null)) {
            session.finish(R.string.error_generic);
            return;
        }
        session.write(getApplicationContext(), RESTORE_WRITE_EXECUTOR);
    }

    private void finishRestore(RestoreSession session) {
        cancelRestore(session); // Closes any preview payload still owned by the session.
        RestoreEngine.RestoreSummary completed = session.summary;
        if (completed != null) {
            boolean extended = completed.mmsAdded > 0 || completed.rcsAdded > 0;
            int restoreText = extended
                    ? (completed.failed == 0 ? R.string.restore_summary_extended : R.string.restore_summary_extended_failed)
                    : (completed.failed == 0 ? R.string.restore_summary : R.string.restore_summary_failed);
            int skipped = completed.failed == 0 ? completed.duplicates : completed.failed;
            setStatus(extended
                    ? getString(restoreText, completed.smsAdded, completed.callsAdded, completed.mmsAdded, completed.rcsAdded, skipped)
                    : getString(restoreText, completed.smsAdded, completed.callsAdded, skipped), null);
            if (completed.failed == 0) {
                Toast.makeText(this, getString(R.string.notice_restore_complete_title), Toast.LENGTH_SHORT).show();
            }
        } else if (session.previewFailed) {
            setStatus(getString(session.error), null);
            new AlertDialog.Builder(this)
                    .setTitle(R.string.restore_preview_error_title)
                    .setMessage(session.error)
                    .setPositiveButton(R.string.action_ok, null)
                    .show();
        } else if (session.error == R.string.restore_default_sms_unavailable_message) {
            if (!isDefaultSmsApp()) showSmsRoleFailure();
        } else if (session.error != 0) {
            if (session.error == R.string.error_generic) {
                setStatus(getString(R.string.error_generic), null);
                Toast.makeText(this, getString(R.string.notice_failed_title), Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, getString(session.error), Toast.LENGTH_LONG).show();
            }
        }
        if (session.smsRecoveryArmed) {
            switchBackDialogShown = false;
            maybeOpenPendingSmsSwitchBack();
        }
    }
}
