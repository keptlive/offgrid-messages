package com.iwearlink.messages;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * OffGrid Messages — Standalone Wear OS LoRa Messaging App.
 *
 * Designed as an ultra-clean traditional Wear OS Messages experience on pure black (#000000)
 * round AMOLED displays:
 *  - Inbox         : Minimal "Messages ●" header, signature blue "Start chat" pill, Recent Conversations
 *  - Contacts      : "+ New contact", 1-tap "Nearby" chips, sorted Contact List -> 1-on-1 DM threads
 *  - Thread        : Right-aligned blue outgoing bubbles, left-aligned charcoal incoming bubbles,
 *                    voice-dictation compose dock + 1-tap Smart Reply pills
 *  - Add / Edit    : Quick contact editor with Pin, Clear Chat, and Delete
 *  - Radio Sheet   : Clean Quick Radio connect / Demo / OffGrid Radio Manager handoff
 */
public final class MainActivity extends Activity implements MessagesRadioEngine.Listener {

    // Exact Cross-App Handoff Contract (Incoming)
    public static final String EXTRA_RADIO_ADDR  = "com.iwearlink.messages.EXTRA_RADIO_ADDR";
    public static final String EXTRA_RADIO_NAME  = "com.iwearlink.messages.EXTRA_RADIO_NAME";
    public static final String EXTRA_CALLSIGN    = "com.iwearlink.messages.EXTRA_CALLSIGN";
    public static final String EXTRA_CHANNEL     = "com.iwearlink.messages.EXTRA_CHANNEL";
    public static final String EXTRA_OPEN_THREAD = "com.iwearlink.messages.EXTRA_OPEN_THREAD";
    public static final String EXTRA_FROM_SUITE  = "com.iwearlink.messages.EXTRA_FROM_SUITE";

    // Exact Cross-App Handoff Contract (Outgoing to OffGrid Radio)
    public static final String OFFGRID_RADIO_PACKAGE   = "com.iwearlink.offgrid";
    public static final String OFFGRID_RADIO_FROM      = "com.iwearlink.offgrid.EXTRA_FROM_SUITE";
    public static final String OFFGRID_RADIO_OPEN_TAB  = "com.iwearlink.offgrid.EXTRA_OPEN_TAB";
    public static final String OFFGRID_RADIO_TAB_RADIO = "radio";
    public static final String SUITE_FDROID_URL        = "https://keptlive.github.io/iwear-fdroid/";
    public static final String OFFGRID_RADIO_MARKET    = "market://details?id=com.iwearlink.offgrid";

    private static final int REQ_BT_PERMS   = 601;
    private static final int REQ_NOTIF_PERM = 602;

    // Traditional Wear OS Messages Dark AMOLED Palette
    private static final int C_BG         = 0xFF000000;
    private static final int C_SURFACE    = 0xFF151C26;
    private static final int C_SURFACE_HI = 0xFF1F2A38;
    private static final int C_BUBBLE_IN  = 0xFF222A35;
    private static final int C_BLUE       = 0xFF2563EB;
    private static final int C_BLUE_SOFT  = 0xFF60A5FA;
    private static final int C_LINE       = 0xFF263445;
    private static final int C_WHITE      = 0xFFF4F7FB;
    private static final int C_MUTED      = 0xFF93A4B8;
    private static final int C_DIM        = 0xFF617388;
    private static final int C_EMERALD    = 0xFF34D399;
    private static final int C_CYAN       = 0xFF38BDF8;
    private static final int C_AMBER      = 0xFFF59E0B;
    private static final int C_CORAL      = 0xFFEF4444;
    private static final int C_INK        = 0xFF061018;

    private static final int[] AVATAR_COLORS = new int[]{
            0xFF0284C7, // 0: Sky Blue (Town #group)
            0xFF2563EB, // 1: Messages Blue
            0xFF059669, // 2: Emerald
            0xFF7C3AED, // 3: Violet
            0xFFD97706, // 4: Amber
            0xFFE11D48, // 5: Rose
            0xFF0D9488, // 6: Teal
            0xFFEA580C  // 7: Orange
    };

    private static final int SCREEN_INBOX        = 0;
    private static final int SCREEN_CONTACTS     = 1;
    private static final int SCREEN_THREAD       = 2;
    private static final int SCREEN_EDIT_CONTACT = 3;
    private static final int SCREEN_RADIO        = 4;

    private static final long NEARBY_WINDOW_MS = 10L * 60L * 1000L;

    private MessagesRadioEngine engine;
    private MessageStore store;
    private boolean isRoundWatch = true;
    private int screenWidthPx = 396;
    private boolean activityResumed = false;

    private int currentScreen = SCREEN_INBOX;
    private int editReturnScreen = SCREEN_CONTACTS;
    private int radioReturnScreen = SCREEN_INBOX;
    private String activeThreadId = MessageStore.GROUP_THREAD_ID;
    private String lastRenderedThreadSig = "";

    // Edit Contact state
    private String editingOriginalCallsign = null;
    private boolean editPinned = false;

    // Pending permission actions
    private boolean pendingScanAfterPerm = false;
    private boolean pendingConnectAfterPerm = false;
    private boolean pendingServiceAfterPerm = false;
    private String pendingConnectAddr = "";
    private String pendingConnectName = "";

    private final SimpleDateFormat hhmmFmt = new SimpleDateFormat("HH:mm", Locale.US);
    private final SimpleDateFormat dayFmt  = new SimpleDateFormat("EEE", Locale.US);

    // Predictive Back (Android 13+/15)
    private Object backCallbackObj = null;
    private boolean backCallbackRegistered = false;

    // Root screen views
    private View inboxPane, contactsPane, threadPane, editContactPane, radioPane;
    private ScrollView inboxScroll, contactsScroll, threadScroll, editContactScroll, radioScroll;

    // Inbox views
    private View inboxStatusDot;
    private LinearLayout inboxListContainer;
    private LinearLayout inboxFirstRunHost;

    // Contacts Picker views
    private LinearLayout contactsNearbySection;
    private LinearLayout contactsNearbyChips;
    private LinearLayout contactsListContainer;

    // Thread views
    private TextView threadTitleTxt;
    private TextView threadInfoBtn;
    private LinearLayout threadBubblesContainer;
    private EditText threadComposeEdit;

    // Edit Contact views
    private TextView editTitleTxt;
    private LinearLayout editNearbySection;
    private LinearLayout editNearbyChips;
    private EditText editNameInput;
    private EditText editCallsignInput;
    private Button editPinBtn;
    private Button editClearChatBtn;
    private Button editDeleteBtn;

    // Quick Radio Sheet views
    private View radioStatusDot;
    private TextView radioStatusTitle;
    private TextView radioStatusSub;
    private Button radioPrimaryBtn;
    private Button radioScanBtn;
    private Button radioDemoBtn;
    private Button radioClearDemoBtn;
    private Button radioBgAlertsBtn;
    private LinearLayout radioScannedContainer;
    private EditText radioCallsignEdit;
    private Button radioManagerBtn;

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    // ------------------------------------------------------------------ Lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        engine = MessagesRadioEngine.get(this);
        store = engine.getStore();
        isRoundWatch = getResources().getConfiguration().isScreenRound();
        DisplayMetrics dm = getResources().getDisplayMetrics();
        screenWidthPx = Math.max(240, dm.widthPixels);

        initPredictiveBack();
        setContentView(buildRootLayout());
        showScreen(SCREEN_INBOX);

        boolean handledRadioHandoff = handleIncomingIntent(getIntent());
        if (!handledRadioHandoff) {
            engine.autoConnectSavedRadio();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        syncForegroundTracking();
        engine.addListener(this);
        refreshActiveScreen();
        focusActiveScroll();
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        syncForegroundTracking();
        engine.removeListener(this);
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (engine.isScanning()) {
            engine.stopScan();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        unregisterPredictiveBack();
        super.onDestroy();
    }

    private boolean handleIncomingIntent(Intent intent) {
        if (intent == null) return false;
        String addr = safeExtra(intent, EXTRA_RADIO_ADDR);
        String name = safeExtra(intent, EXTRA_RADIO_NAME);
        String cs   = safeExtra(intent, EXTRA_CALLSIGN);
        String ch   = safeExtra(intent, EXTRA_CHANNEL);
        String openThread = safeExtra(intent, EXTRA_OPEN_THREAD);
        String fromSuite  = safeExtra(intent, EXTRA_FROM_SUITE);

        boolean hasHandoff = !addr.isEmpty() || !name.isEmpty() || !cs.isEmpty() || !ch.isEmpty();
        if (hasHandoff) {
            if (!addr.isEmpty() && !engine.hasConnectPermission()) {
                engine.applyRadioHandoff("", name, cs, ch);
                pendingConnectAfterPerm = true;
                pendingConnectAddr = addr;
                pendingConnectName = name;
                requestPermissions(requiredBtPermissions(), REQ_BT_PERMS);
            } else {
                engine.applyRadioHandoff(addr, name, cs, ch);
            }
        }
        if (!fromSuite.isEmpty() && hasHandoff) {
            toast("Linked from OffGrid Radio");
        }
        if (!openThread.isEmpty()) {
            openThread(openThread);
        } else {
            refreshActiveScreen();
        }
        return !addr.isEmpty();
    }

    private static String safeExtra(Intent i, String key) {
        String v = i.getStringExtra(key);
        return (v == null) ? "" : v.trim();
    }

    private void syncForegroundTracking() {
        engine.uiInForeground = activityResumed;
        engine.activeVisibleThreadId = (activityResumed && currentScreen == SCREEN_THREAD)
                ? activeThreadId : "";
    }

    // ------------------------------------------------------------------ Android 15 Predictive Back

    private void initPredictiveBack() {
        if (Build.VERSION.SDK_INT >= 33) {
            backCallbackObj = (OnBackInvokedCallback) this::navigateBack;
        }
    }

    private void updatePredictiveBackRegistration() {
        if (Build.VERSION.SDK_INT < 33 || backCallbackObj == null) return;
        boolean shouldIntercept = (currentScreen != SCREEN_INBOX);
        try {
            OnBackInvokedDispatcher disp = getOnBackInvokedDispatcher();
            OnBackInvokedCallback cb = (OnBackInvokedCallback) backCallbackObj;
            if (shouldIntercept && !backCallbackRegistered) {
                disp.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
                backCallbackRegistered = true;
            } else if (!shouldIntercept && backCallbackRegistered) {
                disp.unregisterOnBackInvokedCallback(cb);
                backCallbackRegistered = false;
            }
        } catch (Throwable ignored) {}
    }

    private void unregisterPredictiveBack() {
        if (Build.VERSION.SDK_INT >= 33 && backCallbackObj != null && backCallbackRegistered) {
            try {
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCallbackObj);
            } catch (Throwable ignored) {}
            backCallbackRegistered = false;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (currentScreen != SCREEN_INBOX) {
            navigateBack();
            return;
        }
        super.onBackPressed();
    }

    private void navigateBack() {
        hideIme(getCurrentFocus());
        if (currentScreen == SCREEN_EDIT_CONTACT) {
            showScreen(editReturnScreen);
        } else if (currentScreen == SCREEN_RADIO) {
            showScreen(radioReturnScreen);
        } else {
            showScreen(SCREEN_INBOX);
        }
    }

    // ------------------------------------------------------------------ Screen Navigation

    private void showScreen(int screen) {
        currentScreen = screen;
        inboxPane.setVisibility(screen == SCREEN_INBOX ? View.VISIBLE : View.GONE);
        contactsPane.setVisibility(screen == SCREEN_CONTACTS ? View.VISIBLE : View.GONE);
        threadPane.setVisibility(screen == SCREEN_THREAD ? View.VISIBLE : View.GONE);
        editContactPane.setVisibility(screen == SCREEN_EDIT_CONTACT ? View.VISIBLE : View.GONE);
        radioPane.setVisibility(screen == SCREEN_RADIO ? View.VISIBLE : View.GONE);

        syncForegroundTracking();
        updatePredictiveBackRegistration();
        refreshActiveScreen();
        focusActiveScroll();
    }

    private void openThread(String threadId) {
        activeThreadId = MessageStore.normalizeThreadId(threadId);
        lastRenderedThreadSig = "";
        store.markThreadRead(activeThreadId);
        engine.notifyStoreChanged();
        showScreen(SCREEN_THREAD);
        scrollThreadToBottom();
    }

    private void openAddContact(String prefillCallsign, int returnScreen) {
        editReturnScreen = returnScreen;
        editingOriginalCallsign = null;
        editPinned = false;
        editTitleTxt.setText("New contact");

        String cleanCs = (prefillCallsign == null) ? "" : MessageStore.normalizeCallsign(prefillCallsign);
        editCallsignInput.setText(cleanCs);
        editCallsignInput.setEnabled(true);
        editNameInput.setText(suggestDisplayName(cleanCs));
        editClearChatBtn.setVisibility(View.GONE);
        editDeleteBtn.setVisibility(View.GONE);
        showScreen(SCREEN_EDIT_CONTACT);
    }

    private void openEditContact(String callsign, int returnScreen) {
        String norm = MessageStore.normalizeCallsign(callsign);
        MessageStore.Contact existing = store.findContact(norm);
        if (existing == null) {
            openAddContact(norm, returnScreen);
            return;
        }
        editReturnScreen = returnScreen;
        editingOriginalCallsign = existing.callsign;
        editPinned = existing.pinned;
        editTitleTxt.setText("Edit contact");
        editNameInput.setText(existing.displayName);
        editCallsignInput.setText(existing.callsign);
        editCallsignInput.setEnabled(true);
        editClearChatBtn.setVisibility(View.VISIBLE);
        editDeleteBtn.setVisibility(View.VISIBLE);
        showScreen(SCREEN_EDIT_CONTACT);
    }

    private void openRadioSheet(int returnScreen) {
        radioReturnScreen = returnScreen;
        if (radioCallsignEdit != null && !radioCallsignEdit.hasFocus()) {
            radioCallsignEdit.setText(engine.callsign);
        }
        showScreen(SCREEN_RADIO);
    }

    private void focusActiveScroll() {
        ScrollView sv = getActiveScrollView();
        if (sv != null) sv.requestFocus();
    }

    private ScrollView getActiveScrollView() {
        switch (currentScreen) {
            case SCREEN_CONTACTS: return contactsScroll;
            case SCREEN_THREAD: return threadScroll;
            case SCREEN_EDIT_CONTACT: return editContactScroll;
            case SCREEN_RADIO: return radioScroll;
            default: return inboxScroll;
        }
    }

    // ------------------------------------------------------------------ Root Layout Construction

    private View buildRootLayout() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(C_BG);

        inboxPane       = buildInboxPane();
        contactsPane    = buildContactsPane();
        threadPane      = buildThreadPane();
        editContactPane = buildEditContactPane();
        radioPane       = buildRadioPane();

        root.addView(inboxPane);
        root.addView(contactsPane);
        root.addView(threadPane);
        root.addView(editContactPane);
        root.addView(radioPane);
        return root;
    }

    private int sideInsetPx() {
        return isRoundWatch ? dp(14) : dp(10);
    }

    // ------------------------------------------------------------------ Screen 1: Traditional Messages Inbox

    private View buildInboxPane() {
        inboxScroll = makeRoundScrollView();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(sideInsetPx(), isRoundWatch ? dp(18) : dp(10), sideInsetPx(), dp(44));

        // Minimal centered "Messages ●" header (tap to open Radio Sheet — zero RF jargon)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER);
        header.setPadding(dp(12), dp(4), dp(12), dp(8));

        inboxStatusDot = new View(this);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.setMargins(0, dp(1), dp(6), 0);
        header.addView(inboxStatusDot, dotLp);

        TextView title = new TextView(this);
        title.setText("Messages");
        title.setTextColor(C_WHITE);
        title.setTextSize(14.5f);
        title.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        header.addView(title);

        header.setOnClickListener(v -> openRadioSheet(SCREEN_INBOX));
        col.addView(header, wrapCenteredLp(dp(6)));

        // Signature Google Messages Wear OS blue "Start chat" pill
        Button startChatBtn = makePillButton("Start chat", C_BLUE, C_WHITE, 12.5f);
        startChatBtn.setPadding(dp(18), dp(10), dp(18), dp(10));
        styleRounded(startChatBtn, C_BLUE, dp(22), C_BLUE);
        startChatBtn.setOnClickListener(v -> showScreen(SCREEN_CONTACTS));
        LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        int pillMargin = isRoundWatch ? dp(14) : dp(4);
        startLp.setMargins(pillMargin, 0, pillMargin, dp(10));
        col.addView(startChatBtn, startLp);

        // Recent Conversations (Town Group + active 1-on-1 DM threads sorted newest-first)
        inboxListContainer = new LinearLayout(this);
        inboxListContainer.setOrientation(LinearLayout.VERTICAL);
        col.addView(inboxListContainer, fullWidthLp(dp(6)));

        // Subtle first-run helper card when offline & empty (hidden once linked or demo active)
        inboxFirstRunHost = new LinearLayout(this);
        inboxFirstRunHost.setOrientation(LinearLayout.VERTICAL);
        col.addView(inboxFirstRunHost, fullWidthLp(dp(6)));

        // Bottom subtle compact links: "Contacts" | "Radio Setup"
        LinearLayout footerRow = new LinearLayout(this);
        footerRow.setOrientation(LinearLayout.HORIZONTAL);
        footerRow.setGravity(Gravity.CENTER);

        Button contactsBtn = makePillButton("Contacts", C_SURFACE, C_WHITE, 10.5f);
        contactsBtn.setPadding(dp(8), dp(7), dp(8), dp(7));
        contactsBtn.setOnClickListener(v -> showScreen(SCREEN_CONTACTS));

        Button radioSetupBtn = makePillButton("Radio Setup", C_SURFACE, C_MUTED, 10.5f);
        radioSetupBtn.setPadding(dp(8), dp(7), dp(8), dp(7));
        radioSetupBtn.setOnClickListener(v -> openRadioSheet(SCREEN_INBOX));

        footerRow.addView(contactsBtn, weightMarginLp(1f, dp(3)));
        footerRow.addView(radioSetupBtn, weightMarginLp(1f, dp(3)));
        LinearLayout.LayoutParams footLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footLp.setMargins(dp(8), dp(4), dp(8), 0);
        col.addView(footerRow, footLp);

        inboxScroll.addView(col);
        return inboxScroll;
    }

    // ------------------------------------------------------------------ Screen 2: Contacts Picker

    private View buildContactsPane() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(C_BG);

        shell.addView(buildCompactTopBar("Contacts", null, null));

        contactsScroll = makeRoundScrollView();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(sideInsetPx(), dp(4), sideInsetPx(), dp(44));

        Button newContactBtn = makePillButton("+ New contact", C_BLUE, C_WHITE, 12f);
        newContactBtn.setPadding(dp(14), dp(9), dp(14), dp(9));
        styleRounded(newContactBtn, C_BLUE, dp(20), C_BLUE);
        newContactBtn.setOnClickListener(v -> openAddContact("", SCREEN_CONTACTS));
        LinearLayout.LayoutParams newLp = fullWidthLp(dp(10));
        newLp.setMargins(dp(8), 0, dp(8), dp(10));
        col.addView(newContactBtn, newLp);

        // 1-tap Nearby chips (auto-hidden when empty)
        contactsNearbySection = new LinearLayout(this);
        contactsNearbySection.setOrientation(LinearLayout.VERTICAL);
        contactsNearbySection.addView(makeSubLabel("Nearby"));
        contactsNearbyChips = new LinearLayout(this);
        contactsNearbyChips.setOrientation(LinearLayout.VERTICAL);
        contactsNearbySection.addView(contactsNearbyChips, fullWidthLp(dp(8)));
        col.addView(contactsNearbySection, fullWidthLp(0));

        // Sorted Contacts List
        contactsListContainer = new LinearLayout(this);
        contactsListContainer.setOrientation(LinearLayout.VERTICAL);
        col.addView(contactsListContainer, fullWidthLp(0));

        contactsScroll.addView(col);
        shell.addView(contactsScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return shell;
    }

    // ------------------------------------------------------------------ Screen 3: Bubble Thread View

    private View buildThreadPane() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(C_BG);

        // Compact round-safe header: ← | Contact Name | ⓘ
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        int topSide = isRoundWatch ? dp(24) : dp(10);
        topBar.setPadding(topSide, isRoundWatch ? dp(14) : dp(8), topSide, dp(5));

        TextView backBtn = new TextView(this);
        backBtn.setText("←");
        backBtn.setTextColor(C_MUTED);
        backBtn.setTextSize(15f);
        backBtn.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setPadding(dp(4), dp(2), dp(6), dp(2));
        backBtn.setOnClickListener(v -> navigateBack());

        threadTitleTxt = new TextView(this);
        threadTitleTxt.setTextColor(C_WHITE);
        threadTitleTxt.setTextSize(13f);
        threadTitleTxt.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        threadTitleTxt.setGravity(Gravity.CENTER);
        threadTitleTxt.setSingleLine(true);
        threadTitleTxt.setEllipsize(TextUtils.TruncateAt.END);

        threadInfoBtn = new TextView(this);
        threadInfoBtn.setText("ⓘ");
        threadInfoBtn.setTextColor(C_MUTED);
        threadInfoBtn.setTextSize(14f);
        threadInfoBtn.setGravity(Gravity.CENTER);
        threadInfoBtn.setPadding(dp(6), dp(2), dp(4), dp(2));
        threadInfoBtn.setOnClickListener(v -> {
            if (MessageStore.GROUP_THREAD_ID.equals(activeThreadId)) {
                openRadioSheet(SCREEN_THREAD);
            } else {
                openEditContact(activeThreadId, SCREEN_THREAD);
            }
        });

        topBar.addView(backBtn);
        topBar.addView(threadTitleTxt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topBar.addView(threadInfoBtn);
        shell.addView(topBar, fullWidthLp(0));

        // Scrollable bubbles + traditional Wear OS bottom reply dock
        threadScroll = makeRoundScrollView();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(sideInsetPx(), dp(4), sideInsetPx(), dp(44));

        threadBubblesContainer = new LinearLayout(this);
        threadBubblesContainer.setOrientation(LinearLayout.VERTICAL);
        col.addView(threadBubblesContainer, fullWidthLp(dp(10)));

        // Bottom Reply Dock: Compose input + blue ➤ Send button
        LinearLayout composeRow = new LinearLayout(this);
        composeRow.setOrientation(LinearLayout.HORIZONTAL);
        composeRow.setGravity(Gravity.CENTER_VERTICAL);

        threadComposeEdit = new EditText(this);
        threadComposeEdit.setHint("Message");
        threadComposeEdit.setHintTextColor(C_DIM);
        threadComposeEdit.setTextColor(C_WHITE);
        threadComposeEdit.setTextSize(11.8f);
        threadComposeEdit.setSingleLine(true);
        threadComposeEdit.setFilters(new InputFilter[]{ new InputFilter.LengthFilter(LoraKissCodec.MAX_TEXT_BYTES) });
        threadComposeEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        threadComposeEdit.setImeOptions(EditorInfo.IME_ACTION_SEND);
        threadComposeEdit.setPadding(dp(11), dp(8), dp(11), dp(8));
        styleRounded(threadComposeEdit, C_SURFACE, dp(18), C_LINE);
        threadComposeEdit.setOnEditorActionListener((tv, actionId, event) -> {
            if (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) submitThreadCompose();
                return true;
            }
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_NULL) {
                submitThreadCompose();
                return true;
            }
            return false;
        });

        Button sendBtn = new Button(this);
        sendBtn.setText("➤");
        sendBtn.setTextColor(C_WHITE);
        sendBtn.setTextSize(14f);
        sendBtn.setGravity(Gravity.CENTER);
        sendBtn.setPadding(dp(2), 0, 0, 0);
        sendBtn.setMinWidth(0);
        sendBtn.setMinimumWidth(0);
        sendBtn.setMinHeight(0);
        sendBtn.setMinimumHeight(0);
        styleCircle(sendBtn, C_BLUE, 0, 0);
        sendBtn.setOnClickListener(v -> submitThreadCompose());

        composeRow.addView(threadComposeEdit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        sendLp.setMargins(dp(5), 0, 0, 0);
        composeRow.addView(sendBtn, sendLp);
        col.addView(composeRow, fullWidthLp(dp(8)));

        // Compact Wear OS Smart Reply pills (1-tap replies)
        String[][] smartRows = new String[][]{
                { "OK", "On my way!" },
                { "Yes", "Here", "Call me" },
                { "Check in", "Need help" }
        };
        for (String[] rowLabels : smartRows) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            for (String reply : rowLabels) {
                Button chip = makeSmartReplyChip(reply);
                row.addView(chip, weightMarginLp(1f, dp(2)));
            }
            col.addView(row, fullWidthLp(dp(4)));
        }

        threadScroll.addView(col);
        shell.addView(threadScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return shell;
    }

    private Button makeSmartReplyChip(String text) {
        Button b = makePillButton(text, C_SURFACE, "Need help".equals(text) ? C_CORAL : C_WHITE, 10.2f);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setPadding(dp(6), dp(6), dp(6), dp(6));
        styleRounded(b, C_SURFACE, dp(16), C_LINE);
        b.setOnClickListener(v -> sendMessageInActiveThread(text));
        return b;
    }

    private void submitThreadCompose() {
        String txt = threadComposeEdit.getText().toString().trim();
        if (txt.isEmpty()) {
            hideIme(threadComposeEdit);
            focusActiveScroll();
            return;
        }
        if (sendMessageInActiveThread(txt)) {
            threadComposeEdit.setText("");
            hideIme(threadComposeEdit);
            focusActiveScroll();
        }
    }

    private boolean sendMessageInActiveThread(String text) {
        if (!engine.isConnected()) {
            toast("Connect radio or try Demo");
            openRadioSheet(SCREEN_THREAD);
            return false;
        }
        boolean ok = engine.sendToThread(activeThreadId, text);
        if (ok) {
            refreshThreadPane(true);
        }
        return ok;
    }

    // ------------------------------------------------------------------ Screen 4: Add / Edit Contact

    private View buildEditContactPane() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(C_BG);

        LinearLayout topBar = buildCompactTopBar("New contact", null, null);
        editTitleTxt = (TextView) topBar.getChildAt(1);
        shell.addView(topBar);

        editContactScroll = makeRoundScrollView();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(sideInsetPx(), dp(4), sideInsetPx(), dp(44));

        // Optional 1-tap Heard Nearby chips
        editNearbySection = new LinearLayout(this);
        editNearbySection.setOrientation(LinearLayout.VERTICAL);
        editNearbySection.addView(makeSubLabel("Heard nearby — tap to fill"));
        editNearbyChips = new LinearLayout(this);
        editNearbyChips.setOrientation(LinearLayout.VERTICAL);
        editNearbySection.addView(editNearbyChips, fullWidthLp(dp(6)));
        col.addView(editNearbySection, fullWidthLp(0));

        col.addView(makeSubLabel("Display name"));
        editNameInput = makeStyledInput("Alex", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, 24);
        col.addView(editNameInput, fullWidthLp(dp(7)));

        col.addView(makeSubLabel("Radio callsign"));
        editCallsignInput = makeStyledInput("ALEX-V4",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS, 16);
        col.addView(editCallsignInput, fullWidthLp(dp(8)));

        editPinBtn = makePillButton("Pin contact", C_SURFACE, C_WHITE, 11f);
        editPinBtn.setOnClickListener(v -> {
            editPinned = !editPinned;
            updateEditPinButton();
        });
        col.addView(editPinBtn, fullWidthLp(dp(7)));

        Button saveBtn = makePillButton("Save", C_BLUE, C_WHITE, 12f);
        styleRounded(saveBtn, C_BLUE, dp(20), C_BLUE);
        saveBtn.setOnClickListener(v -> saveEditedContact());
        col.addView(saveBtn, fullWidthLp(dp(8)));

        editClearChatBtn = makePillButton("Clear conversation", C_SURFACE, C_MUTED, 10.5f);
        editClearChatBtn.setOnClickListener(v -> {
            if (editingOriginalCallsign != null) {
                store.clearThread(editingOriginalCallsign);
                engine.notifyStoreChanged();
                toast("Conversation cleared");
                lastRenderedThreadSig = "";
                showScreen(SCREEN_INBOX);
            }
        });
        col.addView(editClearChatBtn, fullWidthLp(dp(6)));

        editDeleteBtn = makePillButton("Delete contact", C_SURFACE, C_CORAL, 10.5f);
        styleRounded(editDeleteBtn, C_SURFACE, dp(16), C_CORAL);
        editDeleteBtn.setOnClickListener(v -> {
            if (editingOriginalCallsign != null) {
                store.deleteContact(editingOriginalCallsign);
                engine.notifyStoreChanged();
                toast("Contact deleted");
                showScreen(SCREEN_CONTACTS);
            }
        });
        col.addView(editDeleteBtn, fullWidthLp(dp(6)));

        editContactScroll.addView(col);
        shell.addView(editContactScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return shell;
    }

    private void saveEditedContact() {
        String rawCs = editCallsignInput.getText().toString().trim();
        String normCs = MessageStore.normalizeCallsign(rawCs);
        if (normCs.isEmpty()) {
            toast("Enter a callsign");
            return;
        }
        String name = editNameInput.getText().toString().trim();
        if (name.isEmpty()) name = normCs;

        if (editingOriginalCallsign != null && !editingOriginalCallsign.equals(normCs)) {
            store.deleteContact(editingOriginalCallsign);
        }
        store.upsertContact(normCs, name, editPinned);
        engine.notifyStoreChanged();
        hideIme(getCurrentFocus());
        toast("Saved " + name);

        if (editReturnScreen == SCREEN_THREAD) {
            openThread(normCs);
        } else {
            showScreen(SCREEN_CONTACTS);
        }
    }

    private void updateEditPinButton() {
        if (editPinned) {
            editPinBtn.setText("★ Pinned to top");
            editPinBtn.setTextColor(C_AMBER);
            styleRounded(editPinBtn, C_SURFACE_HI, dp(16), C_AMBER);
        } else {
            editPinBtn.setText("☆ Pin to top");
            editPinBtn.setTextColor(C_MUTED);
            styleRounded(editPinBtn, C_SURFACE, dp(16), C_LINE);
        }
    }

    // ------------------------------------------------------------------ Screen 5: Quick Radio Connect Sheet

    private View buildRadioPane() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(C_BG);

        shell.addView(buildCompactTopBar("Radio Link", null, null));

        radioScroll = makeRoundScrollView();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(sideInsetPx(), dp(4), sideInsetPx(), dp(44));

        // Status card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(11), dp(9), dp(11), dp(9));
        styleRounded(card, C_SURFACE, dp(16), C_LINE);

        LinearLayout sRow = new LinearLayout(this);
        sRow.setOrientation(LinearLayout.HORIZONTAL);
        sRow.setGravity(Gravity.CENTER_VERTICAL);

        radioStatusDot = new View(this);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dLp.setMargins(0, 0, dp(6), 0);
        sRow.addView(radioStatusDot, dLp);

        radioStatusTitle = new TextView(this);
        radioStatusTitle.setTextColor(C_WHITE);
        radioStatusTitle.setTextSize(12f);
        radioStatusTitle.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        radioStatusTitle.setSingleLine(true);
        radioStatusTitle.setEllipsize(TextUtils.TruncateAt.END);
        sRow.addView(radioStatusTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(sRow);

        radioStatusSub = new TextView(this);
        radioStatusSub.setTextColor(C_MUTED);
        radioStatusSub.setTextSize(10f);
        radioStatusSub.setPadding(0, dp(3), 0, 0);
        card.addView(radioStatusSub);
        col.addView(card, fullWidthLp(dp(8)));

        // Connect Saved / Disconnect button
        radioPrimaryBtn = makePillButton("Connect Radio", C_BLUE, C_WHITE, 11.5f);
        radioPrimaryBtn.setOnClickListener(v -> {
            if (engine.isConnected() || engine.mode == MessagesRadioEngine.LinkMode.CONNECTING) {
                engine.disconnect();
                toast("Disconnected");
            } else if (!engine.savedRadioAddr.isEmpty()) {
                requestConnectSavedRadio();
            } else {
                requestScanRadios();
            }
        });
        col.addView(radioPrimaryBtn, fullWidthLp(dp(6)));

        // Scan Nearby + Demo Mode row
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        radioScanBtn = makePillButton("Scan Nearby", C_SURFACE_HI, C_WHITE, 10.5f);
        radioScanBtn.setOnClickListener(v -> {
            if (engine.isScanning()) {
                engine.stopScan();
            } else {
                requestScanRadios();
            }
        });

        radioDemoBtn = makePillButton("Try Demo", C_SURFACE_HI, C_AMBER, 10.5f);
        radioDemoBtn.setOnClickListener(v -> {
            if (engine.mode == MessagesRadioEngine.LinkMode.DEMO) {
                engine.enableDemoMode(false);
                toast("Demo stopped");
            } else {
                engine.enableDemoMode(true);
                toast("Demo active — sample chats ready");
                showScreen(SCREEN_INBOX);
            }
        });

        btnRow.addView(radioScanBtn, weightMarginLp(1f, dp(2)));
        btnRow.addView(radioDemoBtn, weightMarginLp(1f, dp(2)));
        col.addView(btnRow, fullWidthLp(dp(6)));

        // Discovered BLE radios list
        radioScannedContainer = new LinearLayout(this);
        radioScannedContainer.setOrientation(LinearLayout.VERTICAL);
        col.addView(radioScannedContainer, fullWidthLp(dp(4)));

        // Background alerts toggle
        radioBgAlertsBtn = makePillButton("Background Alerts: Off", C_SURFACE, C_MUTED, 10.5f);
        radioBgAlertsBtn.setOnClickListener(v -> toggleBackgroundService());
        col.addView(radioBgAlertsBtn, fullWidthLp(dp(6)));

        // Optional Clear Demo Data button
        radioClearDemoBtn = makePillButton("Clear sample chats", C_SURFACE, C_MUTED, 10.2f);
        radioClearDemoBtn.setOnClickListener(v -> {
            store.clearDemoData();
            engine.notifyStoreChanged();
            toast("Sample chats cleared");
            refreshRadioPane();
        });
        col.addView(radioClearDemoBtn, fullWidthLp(dp(6)));

        // Compact My Callsign row
        col.addView(makeSubLabel("Your callsign"));
        LinearLayout csRow = new LinearLayout(this);
        csRow.setOrientation(LinearLayout.HORIZONTAL);
        csRow.setGravity(Gravity.CENTER_VERTICAL);

        radioCallsignEdit = makeStyledInput("WATCH",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS, 16);
        radioCallsignEdit.setText(engine.callsign);
        Button setCsBtn = makePillButton("Set", C_SURFACE_HI, C_WHITE, 10.5f);
        setCsBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        setCsBtn.setOnClickListener(v -> {
            String val = radioCallsignEdit.getText().toString().trim();
            engine.setCallsign(val);
            radioCallsignEdit.setText(engine.callsign);
            hideIme(radioCallsignEdit);
            focusActiveScroll();
            toast("Callsign: " + engine.callsign);
        });
        csRow.addView(radioCallsignEdit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams setLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        setLp.setMargins(dp(5), 0, 0, 0);
        csRow.addView(setCsBtn, setLp);
        col.addView(csRow, fullWidthLp(dp(10)));

        // Clean handoff to OffGrid Radio Manager (disconnects BLE first!)
        radioManagerBtn = makePillButton("Open OffGrid Radio Manager", C_SURFACE_HI, C_EMERALD, 10.8f);
        styleRounded(radioManagerBtn, C_SURFACE_HI, dp(16), C_EMERALD);
        radioManagerBtn.setOnClickListener(v -> launchOffGridRadioManager());
        col.addView(radioManagerBtn, fullWidthLp(dp(4)));

        radioScroll.addView(col);
        shell.addView(radioScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return shell;
    }

    // ------------------------------------------------------------------ Cross-App Outgoing Handoff

    private void launchOffGridRadioManager() {
        // Release BLE radio cleanly BEFORE launching OffGrid Radio — zero BLE contention!
        MessagesLinkService.stop(this);
        engine.disconnect();

        Intent launch = getPackageManager().getLaunchIntentForPackage(OFFGRID_RADIO_PACKAGE);
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            launch.putExtra(OFFGRID_RADIO_FROM, getPackageName());
            launch.putExtra(OFFGRID_RADIO_OPEN_TAB, OFFGRID_RADIO_TAB_RADIO);
            try {
                startActivity(launch);
                return;
            } catch (Exception ignored) {}
        }

        // Not installed -> open Play Store or F-Droid catalog
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(OFFGRID_RADIO_MARKET))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        } catch (ActivityNotFoundException ignored) {}
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(SUITE_FDROID_URL))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            toast("Get OffGrid Radio at keptlive.github.io/iwear-fdroid");
        }
    }

    // ------------------------------------------------------------------ UI Refresh Logic

    private void refreshActiveScreen() {
        switch (currentScreen) {
            case SCREEN_INBOX:
                refreshInboxPane();
                break;
            case SCREEN_CONTACTS:
                refreshContactsPane();
                break;
            case SCREEN_THREAD:
                refreshThreadPane(false);
                break;
            case SCREEN_EDIT_CONTACT:
                refreshEditContactPane();
                break;
            case SCREEN_RADIO:
                refreshRadioPane();
                break;
        }
    }

    private void refreshInboxPane() {
        styleStatusDot(inboxStatusDot);

        List<MessageStore.ConversationSummary> convs = store.listConversationsSorted(engine.channel);
        inboxListContainer.removeAllViews();
        long now = System.currentTimeMillis();

        boolean anyMessages = false;
        for (MessageStore.ConversationSummary c : convs) {
            if (c.lastTimeMs > 0L) anyMessages = true;
            inboxListContainer.addView(buildConversationRow(c, now), fullWidthLp(dp(6)));
        }

        // Clean first-run onboarding helper if offline and empty
        inboxFirstRunHost.removeAllViews();
        if (!engine.isConnected() && !anyMessages) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(10), dp(8), dp(10), dp(8));
            styleRounded(card, C_SURFACE, dp(16), C_LINE);

            TextView hint = new TextView(this);
            hint.setText("Link your Heltec V4 radio or try Demo to explore chats.");
            hint.setTextColor(C_MUTED);
            hint.setTextSize(10.2f);
            hint.setGravity(Gravity.CENTER);
            card.addView(hint, fullWidthLp(dp(6)));

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button demoBtn = makePillButton("Try Demo", C_SURFACE_HI, C_AMBER, 10.5f);
            demoBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
            demoBtn.setOnClickListener(v -> {
                engine.enableDemoMode(true);
                refreshInboxPane();
            });
            Button linkBtn = makePillButton("Connect", C_SURFACE_HI, C_EMERALD, 10.5f);
            linkBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
            linkBtn.setOnClickListener(v -> openRadioSheet(SCREEN_INBOX));
            row.addView(demoBtn, weightMarginLp(1f, dp(2)));
            row.addView(linkBtn, weightMarginLp(1f, dp(2)));
            card.addView(row);

            inboxFirstRunHost.addView(card, fullWidthLp(dp(2)));
        }
    }

    private View buildConversationRow(MessageStore.ConversationSummary c, long now) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(9), dp(8), dp(10), dp(8));
        boolean hasUnread = c.unreadCount > 0;
        styleRounded(row, hasUnread ? C_SURFACE_HI : C_SURFACE, dp(18), hasUnread ? C_BLUE_SOFT : C_LINE);

        boolean recentlyHeard = !c.isGroup && c.lastHeardMs > 0L && (now - c.lastHeardMs) < NEARBY_WINDOW_MS;
        View avatar = buildAvatarBadge(c.monogram, c.colorIdx, recentlyHeard);
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        avLp.setMargins(0, 0, dp(9), 0);
        row.addView(avatar, avLp);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        // Top line: Bold Name + Short Time
        LinearLayout topLine = new LinearLayout(this);
        topLine.setOrientation(LinearLayout.HORIZONTAL);
        topLine.setGravity(Gravity.CENTER_VERTICAL);

        TextView nameTv = new TextView(this);
        nameTv.setText(c.title);
        nameTv.setTextColor(C_WHITE);
        nameTv.setTextSize(12.2f);
        nameTv.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nameLp.setMargins(0, 0, dp(5), 0);
        topLine.addView(nameTv, nameLp);

        if (c.lastTimeMs > 0L) {
            TextView timeTv = new TextView(this);
            timeTv.setText(formatShortTime(c.lastTimeMs, now));
            timeTv.setTextColor(hasUnread ? C_BLUE_SOFT : C_DIM);
            timeTv.setTextSize(9.5f);
            timeTv.setTypeface(Typeface.SANS_SERIF, hasUnread ? Typeface.BOLD : Typeface.NORMAL);
            topLine.addView(timeTv);
        }
        textCol.addView(topLine);

        // Bottom line: 1-line truncated preview + unread badge
        LinearLayout botLine = new LinearLayout(this);
        botLine.setOrientation(LinearLayout.HORIZONTAL);
        botLine.setGravity(Gravity.CENTER_VERTICAL);

        TextView previewTv = new TextView(this);
        previewTv.setText(c.preview);
        previewTv.setTextColor(hasUnread ? C_WHITE : C_MUTED);
        previewTv.setTextSize(10.5f);
        previewTv.setTypeface(Typeface.SANS_SERIF, hasUnread ? Typeface.BOLD : Typeface.NORMAL);
        previewTv.setSingleLine(true);
        previewTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams prevLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        prevLp.setMargins(0, dp(1), dp(5), 0);
        botLine.addView(previewTv, prevLp);

        if (hasUnread) {
            TextView badge = new TextView(this);
            badge.setText(c.unreadCount > 9 ? "9+" : String.valueOf(c.unreadCount));
            badge.setTextColor(C_WHITE);
            badge.setTextSize(9f);
            badge.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
            badge.setGravity(Gravity.CENTER);
            badge.setMinWidth(dp(17));
            badge.setPadding(dp(5), dp(1), dp(5), dp(1));
            styleRounded(badge, C_BLUE, dp(9), C_BLUE);
            botLine.addView(badge);
        }
        textCol.addView(botLine);

        row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.setOnClickListener(v -> openThread(c.threadId));
        return row;
    }

    private void refreshContactsPane() {
        // 1. Nearby chips
        List<LoraKissCodec.PeerInfo> nearby = engine.getHeardNearbySnapshot();
        contactsNearbyChips.removeAllViews();
        if (nearby.isEmpty()) {
            contactsNearbySection.setVisibility(View.GONE);
        } else {
            contactsNearbySection.setVisibility(View.VISIBLE);
            populateNearbyChipRows(contactsNearbyChips, nearby, false);
        }

        // 2. Saved Contacts List (pinned first, then latest message time, then alphabetical)
        contactsListContainer.removeAllViews();
        List<MessageStore.Contact> contacts = store.listContactsSorted();
        if (contacts.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No contacts yet. Tap + New contact or try Demo.");
            empty.setTextColor(C_DIM);
            empty.setTextSize(10.8f);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(8), dp(12), dp(8), dp(12));
            contactsListContainer.addView(empty);
            return;
        }

        long now = System.currentTimeMillis();
        for (MessageStore.Contact c : contacts) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(9), dp(7), dp(6), dp(7));
            styleRounded(row, C_SURFACE, dp(18), C_LINE);

            boolean heardSoon = c.lastHeardMs > 0L && (now - c.lastHeardMs) < NEARBY_WINDOW_MS;
            View avatar = buildAvatarBadge(c.monogram(), c.colorIdx, heardSoon);
            LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(34), dp(34));
            avLp.setMargins(0, 0, dp(9), 0);
            row.addView(avatar, avLp);

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);

            TextView name = new TextView(this);
            name.setText((c.pinned ? "★ " : "") + c.displayName);
            name.setTextColor(C_WHITE);
            name.setTextSize(12f);
            name.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(name);

            TextView sub = new TextView(this);
            sub.setText(heardSoon ? ("@" + c.callsign + " · Nearby") : ("@" + c.callsign));
            sub.setTextColor(heardSoon ? C_EMERALD : C_MUTED);
            sub.setTextSize(9.8f);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(sub);

            row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView editIcon = new TextView(this);
            editIcon.setText("✎");
            editIcon.setTextColor(C_MUTED);
            editIcon.setTextSize(13f);
            editIcon.setGravity(Gravity.CENTER);
            editIcon.setPadding(dp(7), dp(6), dp(7), dp(6));
            editIcon.setOnClickListener(v -> openEditContact(c.callsign, SCREEN_CONTACTS));
            row.addView(editIcon);

            row.setOnClickListener(v -> openThread(c.callsign));
            row.setOnLongClickListener(v -> {
                openEditContact(c.callsign, SCREEN_CONTACTS);
                return true;
            });
            contactsListContainer.addView(row, fullWidthLp(dp(6)));
        }
    }

    private void populateNearbyChipRows(LinearLayout container, List<LoraKissCodec.PeerInfo> peers, boolean fillEditorOnly) {
        LinearLayout row = null;
        int col = 0;
        for (LoraKissCodec.PeerInfo p : peers) {
            if (fillEditorOnly && store.findContact(p.callsign) != null) continue;
            if (row == null || col == 2) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                container.addView(row, fullWidthLp(dp(4)));
                col = 0;
            }
            MessageStore.Contact saved = store.findContact(p.callsign);
            String label = (saved != null) ? ("● " + saved.displayName) : ("+ " + p.callsign);
            Button chip = makePillButton(label, C_SURFACE_HI, saved != null ? C_EMERALD : C_CYAN, 10f);
            chip.setSingleLine(true);
            chip.setEllipsize(TextUtils.TruncateAt.END);
            chip.setPadding(dp(6), dp(5), dp(6), dp(5));
            styleRounded(chip, C_SURFACE_HI, dp(14), saved != null ? C_LINE : C_CYAN);
            chip.setOnClickListener(v -> {
                if (fillEditorOnly) {
                    String norm = MessageStore.normalizeCallsign(p.callsign);
                    editCallsignInput.setText(norm);
                    if (editNameInput.getText().toString().trim().isEmpty()) {
                        editNameInput.setText(suggestDisplayName(norm));
                    }
                } else if (saved != null) {
                    openThread(saved.callsign);
                } else {
                    openAddContact(p.callsign, SCREEN_CONTACTS);
                }
            });
            row.addView(chip, weightMarginLp(1f, dp(2)));
            col++;
        }
        if (col == 1 && row != null) {
            row.addView(new View(this), weightMarginLp(1f, dp(2)));
        }
    }

    private void refreshThreadPane(boolean forceScrollBottom) {
        boolean isGroup = MessageStore.GROUP_THREAD_ID.equals(activeThreadId);
        String title = store.resolveThreadTitle(activeThreadId, engine.channel);
        threadTitleTxt.setText(title);
        threadInfoBtn.setText(isGroup ? "⚙" : "ⓘ");

        store.markThreadRead(activeThreadId);
        List<MessageStore.ChatMessage> msgs = store.getMessages(activeThreadId);
        String lastId = msgs.isEmpty() ? "" : msgs.get(msgs.size() - 1).id;
        boolean lastDel = !msgs.isEmpty() && msgs.get(msgs.size() - 1).delivered;
        String sig = activeThreadId + "|" + msgs.size() + "|" + lastId + "|" + lastDel + "|" + title;

        if (!forceScrollBottom && sig.equals(lastRenderedThreadSig)) {
            return;
        }
        boolean shouldScroll = forceScrollBottom || !sig.startsWith(activeThreadId + "|" + lastRenderedCount() + "|");
        lastRenderedThreadSig = sig;

        threadBubblesContainer.removeAllViews();
        if (msgs.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(isGroup
                    ? ("Start chatting in #" + engine.channel)
                    : ("Send a message to " + title));
            empty.setTextColor(C_DIM);
            empty.setTextSize(11f);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(12), dp(22), dp(12), dp(22));
            threadBubblesContainer.addView(empty);
        } else {
            int maxBubblePx = Math.max(dp(120), Math.round((screenWidthPx - sideInsetPx() * 2) * 0.78f));
            for (MessageStore.ChatMessage m : msgs) {
                threadBubblesContainer.addView(buildMessageBubbleRow(m, isGroup, maxBubblePx), fullWidthLp(dp(6)));
            }
        }

        if (shouldScroll) {
            scrollThreadToBottom();
        }
    }

    private int lastRenderedCount() {
        String[] parts = lastRenderedThreadSig.split("\\|");
        if (parts.length >= 2) {
            try { return Integer.parseInt(parts[1]); } catch (Exception ignored) {}
        }
        return -1;
    }

    private View buildMessageBubbleRow(MessageStore.ChatMessage m, boolean isGroup, int maxBubblePx) {
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setGravity(m.outgoing ? Gravity.END : Gravity.START);

        // Sender label above incoming bubble in Group Chat only
        if (!m.outgoing && isGroup) {
            String speaker = store.resolveDisplayName(m.senderCallsign);
            TextView senderTv = new TextView(this);
            senderTv.setText(speaker);
            senderTv.setTextColor(AVATAR_COLORS[MessageStore.colorIndexFor(m.senderCallsign)]);
            senderTv.setTextSize(9.5f);
            senderTv.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
            senderTv.setPadding(dp(6), 0, dp(6), dp(2));
            wrapper.addView(senderTv);
        }

        TextView bubble = new TextView(this);
        bubble.setText(m.text);
        bubble.setTextColor(C_WHITE);
        bubble.setTextSize(11.8f);
        bubble.setMaxWidth(maxBubblePx);
        bubble.setPadding(dp(11), dp(7), dp(11), dp(7));
        styleChatBubble(bubble, m.outgoing ? C_BLUE : C_BUBBLE_IN, m.outgoing);
        wrapper.addView(bubble, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView meta = new TextView(this);
        String timeStr = hhmmFmt.format(new Date(m.timeMs));
        meta.setText(m.outgoing ? (timeStr + (m.delivered ? " · Sent" : " · Sending…")) : timeStr);
        meta.setTextColor(C_DIM);
        meta.setTextSize(8.8f);
        meta.setPadding(dp(6), dp(2), dp(6), 0);
        wrapper.addView(meta);

        return wrapper;
    }

    private void scrollThreadToBottom() {
        if (threadScroll != null) {
            threadScroll.post(() -> threadScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void refreshEditContactPane() {
        updateEditPinButton();
        editNearbyChips.removeAllViews();
        if (editingOriginalCallsign != null) {
            editNearbySection.setVisibility(View.GONE);
            return;
        }
        List<LoraKissCodec.PeerInfo> nearby = engine.getHeardNearbySnapshot();
        int unsaved = 0;
        for (LoraKissCodec.PeerInfo p : nearby) {
            if (store.findContact(p.callsign) == null) unsaved++;
        }
        if (unsaved == 0) {
            editNearbySection.setVisibility(View.GONE);
        } else {
            editNearbySection.setVisibility(View.VISIBLE);
            populateNearbyChipRows(editNearbyChips, nearby, true);
        }
    }

    private void refreshRadioPane() {
        styleStatusDot(radioStatusDot);

        String title;
        if (engine.mode == MessagesRadioEngine.LinkMode.BLE_RNODE) {
            title = engine.getFriendlyRadioLabel() + " · Connected";
        } else if (engine.mode == MessagesRadioEngine.LinkMode.DEMO) {
            title = "Demo Mode Active";
        } else if (engine.mode == MessagesRadioEngine.LinkMode.CONNECTING) {
            title = engine.statusText;
        } else if (engine.mode == MessagesRadioEngine.LinkMode.SCANNING) {
            title = "Searching nearby…";
        } else {
            title = engine.savedRadioName.isEmpty() ? "No radio linked" : (engine.savedRadioName + " · Offline");
        }
        radioStatusTitle.setText(title);
        radioStatusSub.setText("#" + engine.channel + " · @" + engine.callsign);

        if (engine.isConnected() || engine.mode == MessagesRadioEngine.LinkMode.CONNECTING) {
            radioPrimaryBtn.setText("Disconnect");
            radioPrimaryBtn.setTextColor(C_WHITE);
            styleRounded(radioPrimaryBtn, C_SURFACE_HI, dp(18), C_LINE);
        } else if (!engine.savedRadioAddr.isEmpty()) {
            String nm = engine.savedRadioName.isEmpty() ? "Saved Radio" : engine.savedRadioName;
            radioPrimaryBtn.setText("Connect " + nm);
            radioPrimaryBtn.setTextColor(C_WHITE);
            styleRounded(radioPrimaryBtn, C_BLUE, dp(18), C_BLUE);
        } else {
            radioPrimaryBtn.setText("Find Heltec V4 Radio");
            radioPrimaryBtn.setTextColor(C_WHITE);
            styleRounded(radioPrimaryBtn, C_BLUE, dp(18), C_BLUE);
        }

        radioScanBtn.setText(engine.isScanning() ? "Stop Scan" : "Scan Nearby");
        radioDemoBtn.setText(engine.mode == MessagesRadioEngine.LinkMode.DEMO ? "Stop Demo" : "Try Demo");

        radioBgAlertsBtn.setText(engine.backgroundServiceActive
                ? "Background Alerts: On" : "Background Alerts: Off");
        radioBgAlertsBtn.setTextColor(engine.backgroundServiceActive ? C_EMERALD : C_MUTED);
        styleRounded(radioBgAlertsBtn, C_SURFACE, dp(16),
                engine.backgroundServiceActive ? C_EMERALD : C_LINE);

        radioClearDemoBtn.setVisibility(store.hasDemoData() ? View.VISIBLE : View.GONE);

        // Discovered BLE radios list
        radioScannedContainer.removeAllViews();
        List<MessagesRadioEngine.ScannedNode> nodes = engine.getScannedNodesSnapshot();
        for (MessagesRadioEngine.ScannedNode n : nodes) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(10), dp(7), dp(10), dp(7));
            styleRounded(row, C_SURFACE_HI, dp(14), n.isRNode ? C_EMERALD : C_LINE);

            TextView nm = new TextView(this);
            nm.setText(n.name);
            nm.setTextColor(C_WHITE);
            nm.setTextSize(11f);
            nm.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
            nm.setSingleLine(true);
            nm.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(nm, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView link = new TextView(this);
            link.setText("Connect ›");
            link.setTextColor(C_EMERALD);
            link.setTextSize(10.5f);
            link.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
            row.addView(link);

            row.setOnClickListener(v -> {
                engine.connect(n);
                toast("Connecting to " + n.name + "…");
            });
            radioScannedContainer.addView(row, fullWidthLp(dp(5)));
        }

        boolean radioInstalled = (getPackageManager().getLaunchIntentForPackage(OFFGRID_RADIO_PACKAGE) != null);
        radioManagerBtn.setText(radioInstalled ? "Open OffGrid Radio Manager" : "Get OffGrid Radio Manager");
    }

    // ------------------------------------------------------------------ Permissions & Service

    private String[] requiredBtPermissions() {
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN);
            perms.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        return perms.toArray(new String[0]);
    }

    private void requestScanRadios() {
        if (engine.hasScanPermissions()) {
            engine.startScan();
            return;
        }
        pendingScanAfterPerm = true;
        requestPermissions(requiredBtPermissions(), REQ_BT_PERMS);
    }

    private void requestConnectSavedRadio() {
        if (engine.hasConnectPermission()) {
            engine.connectByAddress(engine.savedRadioAddr, engine.savedRadioName);
            return;
        }
        pendingConnectAfterPerm = true;
        pendingConnectAddr = engine.savedRadioAddr;
        pendingConnectName = engine.savedRadioName;
        requestPermissions(requiredBtPermissions(), REQ_BT_PERMS);
    }

    private void toggleBackgroundService() {
        if (engine.backgroundServiceActive) {
            MessagesLinkService.stop(this);
            toast("Background alerts off");
            refreshRadioPane();
            return;
        }
        if (!engine.hasConnectPermission()) {
            pendingServiceAfterPerm = true;
            requestPermissions(requiredBtPermissions(), REQ_BT_PERMS);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{ Manifest.permission.POST_NOTIFICATIONS }, REQ_NOTIF_PERM);
        }
        if (MessagesLinkService.start(this)) {
            toast("Background alerts active");
        } else {
            toast("Unable to start background alerts");
        }
        refreshRadioPane();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BT_PERMS) {
            if (pendingScanAfterPerm) {
                pendingScanAfterPerm = false;
                if (engine.hasScanPermissions()) {
                    engine.startScan();
                } else {
                    toast("Grant Bluetooth permission to find your radio");
                }
            }
            if (pendingConnectAfterPerm) {
                pendingConnectAfterPerm = false;
                String addr = pendingConnectAddr;
                String name = pendingConnectName;
                pendingConnectAddr = "";
                pendingConnectName = "";
                if (engine.hasConnectPermission() && !addr.isEmpty()) {
                    engine.applyRadioHandoff(addr, name, null, null);
                } else {
                    toast("Grant Bluetooth permission to connect");
                }
            }
            if (pendingServiceAfterPerm) {
                pendingServiceAfterPerm = false;
                if (engine.hasConnectPermission()) {
                    if (MessagesLinkService.start(this)) toast("Background alerts active");
                    else toast("Unable to start background alerts");
                } else {
                    toast("Grant Bluetooth permission for background alerts");
                }
            }
            refreshActiveScreen();
        }
    }

    // ------------------------------------------------------------------ Engine Listener

    @Override
    public void onStateChanged() {
        runOnUiThread(this::refreshActiveScreen);
    }

    @Override
    public void onIncomingMessage(MessageStore.ChatMessage msg) {
        runOnUiThread(() -> {
            if (currentScreen == SCREEN_THREAD && msg != null && activeThreadId.equals(msg.threadId)) {
                refreshThreadPane(true);
            } else {
                refreshActiveScreen();
            }
        });
    }

    // ------------------------------------------------------------------ UI Helpers & Styling

    private LinearLayout buildCompactTopBar(String titleText, String rightGlyph, View.OnClickListener rightClick) {
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        int topSide = isRoundWatch ? dp(24) : dp(10);
        topBar.setPadding(topSide, isRoundWatch ? dp(14) : dp(8), topSide, dp(5));

        TextView back = new TextView(this);
        back.setText("←");
        back.setTextColor(C_MUTED);
        back.setTextSize(15f);
        back.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        back.setPadding(dp(4), dp(2), dp(6), dp(2));
        back.setOnClickListener(v -> navigateBack());
        topBar.addView(back);

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(C_WHITE);
        title.setTextSize(13.2f);
        title.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        topBar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView right = new TextView(this);
        right.setText(rightGlyph != null ? rightGlyph : " ");
        right.setTextColor(C_MUTED);
        right.setTextSize(14f);
        right.setPadding(dp(6), dp(2), dp(4), dp(2));
        if (rightClick != null) right.setOnClickListener(rightClick);
        topBar.addView(right);

        return topBar;
    }

    private View buildAvatarBadge(String monogram, int colorIdx, boolean onlineDot) {
        FrameLayout frame = new FrameLayout(this);
        TextView circle = new TextView(this);
        circle.setText(monogram);
        circle.setTextColor(C_WHITE);
        circle.setTextSize(13.5f);
        circle.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        circle.setGravity(Gravity.CENTER);
        int bg = AVATAR_COLORS[Math.floorMod(colorIdx, AVATAR_COLORS.length)];
        styleCircle(circle, bg, 0, 0);
        frame.addView(circle, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        if (onlineDot) {
            View dot = new View(this);
            styleCircle(dot, C_EMERALD, dp(1.5f), C_BG);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(9), dp(9));
            lp.gravity = Gravity.BOTTOM | Gravity.END;
            frame.addView(dot, lp);
        }
        return frame;
    }

    private void styleStatusDot(View dot) {
        if (dot == null) return;
        if (engine.mode == MessagesRadioEngine.LinkMode.BLE_RNODE) {
            styleCircle(dot, C_EMERALD, 0, 0);
        } else if (engine.mode == MessagesRadioEngine.LinkMode.DEMO) {
            styleCircle(dot, C_AMBER, 0, 0);
        } else if (engine.mode == MessagesRadioEngine.LinkMode.CONNECTING
                || engine.mode == MessagesRadioEngine.LinkMode.SCANNING) {
            styleCircle(dot, C_CYAN, 0, 0);
        } else {
            styleCircle(dot, C_BG, dp(1.5f), C_DIM);
        }
    }

    private ScrollView makeRoundScrollView() {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        sv.setFocusable(true);
        sv.setFocusableInTouchMode(true);
        sv.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        sv.setOnGenericMotionListener((v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_SCROLL
                    && ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
                float delta = -ev.getAxisValue(MotionEvent.AXIS_SCROLL)
                        * ViewConfiguration.get(this).getScaledVerticalScrollFactor();
                sv.scrollBy(0, Math.round(delta));
                return true;
            }
            return false;
        });
        return sv;
    }

    private EditText makeStyledInput(String hint, int inputType, int maxLen) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(C_DIM);
        et.setTextColor(C_WHITE);
        et.setTextSize(11.5f);
        et.setSingleLine(true);
        et.setInputType(inputType);
        et.setImeOptions(EditorInfo.IME_ACTION_DONE);
        et.setFilters(new InputFilter[]{ new InputFilter.LengthFilter(maxLen) });
        et.setPadding(dp(11), dp(8), dp(11), dp(8));
        styleRounded(et, C_SURFACE, dp(14), C_LINE);
        return et;
    }

    private TextView makeSubLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(C_MUTED);
        tv.setTextSize(10f);
        tv.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        tv.setPadding(dp(4), dp(2), dp(4), dp(4));
        return tv;
    }

    private Button makePillButton(String text, int bg, int fg, float textSp) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(textSp);
        b.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(10), dp(8), dp(10), dp(8));
        styleRounded(b, bg, dp(16), C_LINE);
        return b;
    }

    private void styleRounded(View v, int fill, int radiusPx, int strokeCol) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokeCol != fill) d.setStroke(dp(1), strokeCol);
        v.setBackground(d);
    }

    private void styleCircle(View v, int fill, int strokePx, int strokeCol) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fill);
        if (strokePx > 0) d.setStroke(strokePx, strokeCol);
        v.setBackground(d);
    }

    private void styleChatBubble(View v, int fill, boolean outgoing) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        float big = dp(16);
        float tail = dp(5);
        // Radii order: TL, TR, BR, BL
        if (outgoing) {
            d.setCornerRadii(new float[]{ big, big, big, big, tail, tail, big, big });
        } else {
            d.setCornerRadii(new float[]{ big, big, big, big, big, big, tail, tail });
        }
        v.setBackground(d);
    }

    private String formatShortTime(long timeMs, long nowMs) {
        long delta = Math.max(0L, nowMs - timeMs);
        if (delta < 60_000L) return "Now";
        if (delta < 3_600_000L) return (delta / 60_000L) + "m";
        Calendar cNow = Calendar.getInstance();
        cNow.setTimeInMillis(nowMs);
        Calendar cMsg = Calendar.getInstance();
        cMsg.setTimeInMillis(timeMs);
        if (cNow.get(Calendar.YEAR) == cMsg.get(Calendar.YEAR)
                && cNow.get(Calendar.DAY_OF_YEAR) == cMsg.get(Calendar.DAY_OF_YEAR)) {
            return hhmmFmt.format(new Date(timeMs));
        }
        return dayFmt.format(new Date(timeMs));
    }

    private static String suggestDisplayName(String callsign) {
        if (callsign == null || callsign.isEmpty()) return "";
        int dash = callsign.indexOf('-');
        String base = (dash > 0) ? callsign.substring(0, dash) : callsign;
        if (base.isEmpty()) return "";
        return base.substring(0, 1).toUpperCase(Locale.US)
                + (base.length() > 1 ? base.substring(1).toLowerCase(Locale.US) : "");
    }

    private void hideIme(View view) {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && view != null) {
                imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
            }
            if (view != null) view.clearFocus();
        } catch (Exception ignored) {}
    }

    private LinearLayout.LayoutParams fullWidthLp(int bottomMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, bottomMarginPx);
        return lp;
    }

    private LinearLayout.LayoutParams wrapCenteredLp(int bottomMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        lp.setMargins(0, 0, 0, bottomMarginPx);
        return lp;
    }

    private LinearLayout.LayoutParams weightMarginLp(float w, int sidePx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        lp.setMargins(sidePx, 0, sidePx, 0);
        return lp;
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
