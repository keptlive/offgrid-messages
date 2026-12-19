package com.iwearlink.messages;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import androidx.wear.tiles.TileService;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Standalone BLE LoRa Messaging Engine for OffGrid Messages.
 *
 * Manages direct Nordic UART (`6e400001-...`) BLE connections to Heltec WiFi LoRa 32 V4
 * (`0.4.1-mesh` / Croton Mesh) & RNode transceivers, routes Group Channel broadcasts and
 * Direct Messages into persistent {@link MessageStore} threads, auto-reconnects to the
 * saved radio silently on launch, and provides a full Demo Loopback mode.
 */
@SuppressLint("MissingPermission")
public final class MessagesRadioEngine {

    public static final UUID UUID_NUS_SERVICE   = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e");
    public static final UUID UUID_NUS_RX_WRITE  = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e");
    public static final UUID UUID_NUS_TX_NOTIFY = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e");
    public static final UUID UUID_CCCD          = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public static final String PREFS_NAME         = "offgrid_messages_prefs";
    private static final String KEY_RADIO_ADDR    = "savedRadioAddr";
    private static final String KEY_RADIO_NAME    = "savedRadioName";
    private static final String KEY_CALLSIGN      = "callsign";
    private static final String KEY_CHANNEL       = "channel";

    private static final int MAX_HEARD_NEARBY = 24;

    public enum LinkMode {
        DISCONNECTED("Offline"),
        SCANNING("Searching…"),
        CONNECTING("Connecting…"),
        BLE_RNODE("Connected"),
        DEMO("Demo");

        public final String label;
        LinkMode(String label) { this.label = label; }
    }

    public static final class ScannedNode {
        public final BluetoothDevice device;
        public volatile String name;
        public final String address;
        public volatile int rssi;
        int shownRssi;
        public volatile boolean isRNode;

        public ScannedNode(BluetoothDevice device, String name, int rssi, boolean isRNode) {
            this.device = device;
            this.name = name;
            this.address = device.getAddress();
            this.rssi = rssi;
            this.shownRssi = rssi;
            this.isRNode = isRNode;
        }
    }

    public interface Listener {
        void onStateChanged();
        default void onIncomingMessage(MessageStore.ChatMessage msg) {}
    }

    private static volatile MessagesRadioEngine instance;

    public static MessagesRadioEngine get(Context ctx) {
        if (instance == null) {
            synchronized (MessagesRadioEngine.class) {
                if (instance == null) {
                    instance = new MessagesRadioEngine(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private final Context appCtx;
    private final SharedPreferences prefs;
    private final MessageStore store;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService txExec = Executors.newSingleThreadExecutor();
    private final LoraKissCodec.KissDecoder kissDecoder = new LoraKissCodec.KissDecoder();
    private final LoraKissCodec.PeerTable heardNearby = new LoraKissCodec.PeerTable(MAX_HEARD_NEARBY);
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    // Persisted settings & live observable state
    public volatile LinkMode mode = LinkMode.DISCONNECTED;
    public volatile String statusText = "Setup Radio";
    public volatile String savedRadioAddr = "";
    public volatile String savedRadioName = "";
    public volatile String connectedName = "";
    public volatile String callsign = "WATCH";
    public volatile String channel = LoraKissCodec.DEFAULT_CROTON_CHANNEL;
    public volatile boolean rnodeDetected = false;
    public volatile boolean crotonMeshDetected = false;
    public volatile String firmwareVersion = "";
    public volatile int lastRssi = 0;
    public volatile float lastSnr = 0f;
    public volatile boolean backgroundServiceActive = false;

    // Foreground screen tracking (used to suppress buzz when viewing that exact thread)
    public volatile boolean uiInForeground = false;
    public volatile String activeVisibleThreadId = "";

    private final CopyOnWriteArrayList<ScannedNode> scannedNodes = new CopyOnWriteArrayList<>();

    private BluetoothLeScanner scanner;
    private volatile BluetoothGatt gatt;
    private volatile BluetoothGattCharacteristic nusWriteChar;
    private volatile int bleMtu = 20;
    private volatile boolean scanning = false;
    private final AtomicBoolean discoveryStarted = new AtomicBoolean(false);
    private final AtomicBoolean servicesHandled = new AtomicBoolean(false);
    private final AtomicBoolean handshakeSent = new AtomicBoolean(false);
    private volatile boolean cccdEnabled = false;
    private volatile int cccdErrorRetries = 0;
    private volatile CountDownLatch writeLatch = null;
    private volatile int lastWriteStatus = BluetoothGatt.GATT_SUCCESS;
    private volatile int connectRetryCount = 0;
    private volatile BluetoothDevice lastTargetDevice = null;
    private Runnable scanTimeoutTask = null;
    private Runnable connectRetryTask = null;
    private int demoReplySeq = 0;

    // Throttled Wear OS Tile updater tracking
    private static final long TILE_UPDATE_MIN_INTERVAL_MS = 3_000L;
    private LinkMode lastTileMode = null;
    private int lastTileUnread = -1;
    private String lastTilePinnedSig = "";
    private long lastTileUpdateMs = 0L;
    private boolean tileUpdatePending = false;

    private MessagesRadioEngine(Context ctx) {
        this.appCtx = ctx;
        this.prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.store = new MessageStore(ctx.getFilesDir());
        this.savedRadioAddr = safeTrim(prefs.getString(KEY_RADIO_ADDR, "")).toUpperCase(Locale.US);
        this.savedRadioName = safeTrim(prefs.getString(KEY_RADIO_NAME, ""));
        this.callsign = LoraKissCodec.sanitizeCallsign(prefs.getString(KEY_CALLSIGN, "WATCH"));
        this.channel = LoraKissCodec.normalizeAspect(prefs.getString(KEY_CHANNEL, LoraKissCodec.DEFAULT_CROTON_CHANNEL));
        if (!savedRadioName.isEmpty()) {
            this.statusText = "Saved: " + savedRadioName;
        }
    }

    // ------------------------------------------------------------------ Store & Accessors

    public MessageStore getStore() {
        return store;
    }

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) {
        if (l != null) listeners.remove(l);
    }

    public boolean isConnected() {
        return mode == LinkMode.BLE_RNODE || mode == LinkMode.DEMO;
    }

    public boolean isScanning() {
        return scanning;
    }

    public void setBackgroundServiceActive(boolean active) {
        this.backgroundServiceActive = active;
        notifyState();
    }

    public boolean isViewingThreadInForeground(String threadId) {
        if (!uiInForeground || threadId == null || activeVisibleThreadId == null) return false;
        return MessageStore.normalizeThreadId(threadId).equals(MessageStore.normalizeThreadId(activeVisibleThreadId));
    }

    public void setCallsign(String cs) {
        String clean = LoraKissCodec.sanitizeCallsign(cs);
        this.callsign = clean;
        prefs.edit().putString(KEY_CALLSIGN, clean).apply();
        notifyState();
    }

    public void setChannel(String ch) {
        String norm = LoraKissCodec.normalizeAspect(ch);
        this.channel = norm;
        prefs.edit().putString(KEY_CHANNEL, norm).apply();
        notifyState();
    }

    public String getFriendlyRadioLabel() {
        if (mode == LinkMode.DEMO) return "Demo";
        if (mode == LinkMode.BLE_RNODE) {
            return !connectedName.isEmpty() ? connectedName
                    : (!savedRadioName.isEmpty() ? savedRadioName : "Heltec V4");
        }
        if (mode == LinkMode.CONNECTING) return "Connecting…";
        if (mode == LinkMode.SCANNING) return "Searching…";
        return !savedRadioName.isEmpty() ? savedRadioName : "Setup Radio";
    }

    public List<ScannedNode> getScannedNodesSnapshot() {
        return new ArrayList<>(scannedNodes);
    }

    public List<LoraKissCodec.PeerInfo> getHeardNearbySnapshot() {
        return heardNearby.snapshot();
    }

    public void notifyStoreChanged() {
        notifyState();
    }

    // ------------------------------------------------------------------ Cross-App Handoff & Auto-Connect

    /**
     * Applies handoff extras from OffGrid Radio / iWear Link Suite: persists all non-empty
     * values and immediately auto-connects directly to `addr` when provided.
     */
    public void applyRadioHandoff(String addr, String name, String newCallsign, String newChannel) {
        SharedPreferences.Editor ed = prefs.edit();
        String normAddr = safeTrim(addr).toUpperCase(Locale.US);
        String cleanName = safeTrim(name);
        boolean hasValidAddr = !normAddr.isEmpty() && BluetoothAdapter.checkBluetoothAddress(normAddr);

        if (hasValidAddr) {
            this.savedRadioAddr = normAddr;
            ed.putString(KEY_RADIO_ADDR, normAddr);
        }
        if (!cleanName.isEmpty()) {
            this.savedRadioName = cleanName;
            ed.putString(KEY_RADIO_NAME, cleanName);
        }
        if (newCallsign != null && !newCallsign.trim().isEmpty()) {
            this.callsign = LoraKissCodec.sanitizeCallsign(newCallsign);
            ed.putString(KEY_CALLSIGN, this.callsign);
        }
        if (newChannel != null && !newChannel.trim().isEmpty()) {
            this.channel = LoraKissCodec.normalizeAspect(newChannel);
            ed.putString(KEY_CHANNEL, this.channel);
        }
        ed.apply();
        notifyState();

        if (hasValidAddr) {
            connectByAddress(normAddr, !cleanName.isEmpty() ? cleanName : savedRadioName);
        } else if (!isConnected() && mode != LinkMode.CONNECTING) {
            autoConnectSavedRadio();
        }
    }

    /**
     * Silently connects directly to `savedRadioAddr` without scanning when Bluetooth permission
     * is granted, falling back to a brief BLE scan if no radio is saved yet.
     */
    public void autoConnectSavedRadio() {
        if (isConnected() || mode == LinkMode.CONNECTING || scanning) return;
        BluetoothAdapter adapter = getBluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) return;

        if (!savedRadioAddr.isEmpty() && BluetoothAdapter.checkBluetoothAddress(savedRadioAddr)) {
            if (hasConnectPermission()) {
                connectByAddress(savedRadioAddr, savedRadioName);
            }
            return;
        }
        if (hasScanPermissions()) {
            startScan(6_000L);
        }
    }

    public boolean connectByAddress(String addr, String preferredName) {
        String normAddr = safeTrim(addr).toUpperCase(Locale.US);
        if (normAddr.isEmpty() || !BluetoothAdapter.checkBluetoothAddress(normAddr)) {
            return false;
        }
        if (!hasConnectPermission()) {
            statusText = "Bluetooth permission required";
            notifyState();
            return false;
        }
        BluetoothAdapter adapter = getBluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            statusText = "Enable Bluetooth first";
            notifyState();
            return false;
        }
        try {
            BluetoothDevice dev = adapter.getRemoteDevice(normAddr);
            connectInternal(dev, preferredName, 0);
            return true;
        } catch (Exception e) {
            mode = LinkMode.DISCONNECTED;
            statusText = "Unable to connect saved radio";
            notifyState();
            return false;
        }
    }

    // ------------------------------------------------------------------ BLE Scanning

    public void startScan() {
        startScan(10_000L);
    }

    public void startScan(long durationMs) {
        disconnectInternal(false);
        BluetoothAdapter adapter = getBluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            mode = LinkMode.DISCONNECTED;
            statusText = "Enable Bluetooth first";
            notifyState();
            return;
        }
        if (!hasScanPermissions()) {
            mode = LinkMode.DISCONNECTED;
            statusText = "Bluetooth permission required";
            notifyState();
            return;
        }
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            mode = LinkMode.DISCONNECTED;
            statusText = "BLE scanner unavailable";
            notifyState();
            return;
        }

        scannedNodes.clear();
        scanning = true;
        mode = LinkMode.SCANNING;
        statusText = "Searching for Heltec V4…";
        notifyState();

        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        try {
            scanner.startScan(null, settings, scanCallback);
            cancelScanTimeout();
            scanTimeoutTask = () -> {
                if (scanning && mode == LinkMode.SCANNING) {
                    stopScanInternal();
                    mode = LinkMode.DISCONNECTED;
                    statusText = scannedNodes.isEmpty()
                            ? "No radio found nearby"
                            : ("Found " + scannedNodes.size() + " radio(s) — tap to link");
                    notifyState();
                }
            };
            mainHandler.postDelayed(scanTimeoutTask, Math.max(3_000L, durationMs));
        } catch (SecurityException se) {
            scanning = false;
            mode = LinkMode.DISCONNECTED;
            statusText = "Bluetooth permission required";
            notifyState();
        } catch (Exception e) {
            scanning = false;
            mode = LinkMode.DISCONNECTED;
            statusText = "Scan failed";
            notifyState();
        }
    }

    public void stopScan() {
        stopScanInternal();
        if (mode == LinkMode.SCANNING) {
            mode = LinkMode.DISCONNECTED;
            statusText = scannedNodes.isEmpty() ? "Offline" : "Tap a radio to connect";
            notifyState();
        }
    }

    private void stopScanInternal() {
        cancelScanTimeout();
        if (scanning && scanner != null) {
            try { scanner.stopScan(scanCallback); } catch (Exception ignored) {}
        }
        scanning = false;
    }

    private void cancelScanTimeout() {
        if (scanTimeoutTask != null) {
            mainHandler.removeCallbacks(scanTimeoutTask);
            scanTimeoutTask = null;
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (!scanning || result == null || result.getDevice() == null) return;
            BluetoothDevice dev = result.getDevice();
            ScanRecord rec = result.getScanRecord();
            String name = (rec != null) ? rec.getDeviceName() : null;
            if (name == null || name.trim().isEmpty()) {
                try { name = dev.getName(); } catch (SecurityException ignored) { name = null; }
            }

            boolean hasNus = false;
            if (rec != null && rec.getServiceUuids() != null) {
                for (ParcelUuid pu : rec.getServiceUuids()) {
                    if (UUID_NUS_SERVICE.equals(pu.getUuid())) hasNus = true;
                }
            }

            String low = (name == null) ? "" : name.toLowerCase(Locale.US);
            boolean nameMatch = low.contains("heltec") || low.contains("croton")
                    || low.contains("rnode") || low.contains("lora")
                    || low.contains("v4") || low.contains("mesh");
            if (!hasNus && !nameMatch) return;

            String label = (name != null && !name.trim().isEmpty()) ? name.trim() : dev.getAddress();
            boolean isRNode = hasNus || low.contains("croton") || low.contains("rnode") || low.contains("heltec");
            if (upsertScannedNode(dev, label, result.getRssi(), isRNode)) {
                notifyState();
            }
        }
    };

    private boolean upsertScannedNode(BluetoothDevice dev, String label, int rssi, boolean isRNode) {
        String addr = dev.getAddress();
        for (ScannedNode existing : scannedNodes) {
            if (existing.address.equals(addr)) {
                boolean changed = false;
                existing.rssi = rssi;
                if (Math.abs(existing.shownRssi - rssi) >= 8) {
                    existing.shownRssi = rssi;
                    changed = true;
                }
                if (label != null && !label.isEmpty() && !label.equals(addr)
                        && (existing.name == null || existing.name.equals(addr) || !existing.name.equals(label))) {
                    existing.name = label;
                    changed = true;
                }
                if (isRNode && !existing.isRNode) {
                    existing.isRNode = true;
                    changed = true;
                }
                return changed;
            }
        }
        ScannedNode added = new ScannedNode(dev, label, rssi, isRNode);
        if (isRNode) scannedNodes.add(0, added);
        else scannedNodes.add(added);
        return true;
    }

    // ------------------------------------------------------------------ BLE GATT Connection

    public void connect(ScannedNode node) {
        if (node == null || node.device == null) return;
        connectInternal(node.device, node.name, 0);
    }

    private void connectInternal(BluetoothDevice dev, String preferredName, int retryAttempt) {
        if (dev == null) return;
        stopScanInternal();
        cancelConnectRetry();
        closeGattOnly();

        kissDecoder.reset();
        discoveryStarted.set(false);
        servicesHandled.set(false);
        handshakeSent.set(false);
        cccdEnabled = false;
        cccdErrorRetries = 0;
        rnodeDetected = false;
        crotonMeshDetected = false;
        firmwareVersion = "";
        bleMtu = 20;
        connectRetryCount = retryAttempt;
        lastTargetDevice = dev;

        String label = safeTrim(preferredName);
        if (label.isEmpty()) {
            try { label = safeTrim(dev.getName()); } catch (SecurityException ignored) { label = ""; }
            if (label.isEmpty()) label = dev.getAddress();
        }
        connectedName = label;
        mode = LinkMode.CONNECTING;
        statusText = (retryAttempt > 0)
                ? ("Retrying " + label + " (" + retryAttempt + "/2)…")
                : ("Connecting to " + label + "…");
        notifyState();

        try {
            BluetoothGatt opened = dev.connectGatt(appCtx, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            gatt = opened;
            if (opened == null) {
                mode = LinkMode.DISCONNECTED;
                statusText = "Unable to connect";
                notifyState();
            }
        } catch (SecurityException se) {
            mode = LinkMode.DISCONNECTED;
            statusText = "Bluetooth permission required";
            notifyState();
        } catch (Exception e) {
            mode = LinkMode.DISCONNECTED;
            statusText = "Connect error";
            notifyState();
        }
    }

    private void cancelConnectRetry() {
        if (connectRetryTask != null) {
            mainHandler.removeCallbacks(connectRetryTask);
            connectRetryTask = null;
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (g != gatt) {
                try { g.close(); } catch (Exception ignored) {}
                return;
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                cancelConnectRetry();
                connectRetryCount = 0;
                statusText = "Linking radio…";
                notifyState();
                boolean mtuReq = false;
                try { mtuReq = g.requestMtu(247); } catch (Exception ignored) {}
                final BluetoothGatt expected = g;
                mainHandler.postDelayed(() -> {
                    if (gatt == expected && discoveryStarted.compareAndSet(false, true)) {
                        try { expected.discoverServices(); } catch (Exception ignored) {}
                    }
                }, mtuReq ? 1200L : 150L);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                boolean wasConnecting = (mode == LinkMode.CONNECTING);
                BluetoothDevice retryDev = lastTargetDevice;
                String retryName = connectedName;

                gatt = null;
                nusWriteChar = null;
                releaseWriteLatch();
                try { g.close(); } catch (Exception ignored) {}
                rnodeDetected = false;
                crotonMeshDetected = false;
                cccdEnabled = false;

                if (wasConnecting && status != BluetoothGatt.GATT_SUCCESS
                        && retryDev != null && connectRetryCount < 2) {
                    final int nextRetry = connectRetryCount + 1;
                    connectRetryCount = nextRetry;
                    statusText = "Retrying radio (" + nextRetry + "/2)…";
                    notifyState();
                    cancelConnectRetry();
                    connectRetryTask = () -> {
                        if (mode == LinkMode.CONNECTING && lastTargetDevice == retryDev) {
                            connectInternal(retryDev, retryName, nextRetry);
                        }
                    };
                    mainHandler.postDelayed(connectRetryTask, 600L);
                    return;
                }

                mode = LinkMode.DISCONNECTED;
                statusText = (status == BluetoothGatt.GATT_SUCCESS)
                        ? "Disconnected"
                        : "Radio offline";
                notifyState();
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            if (g != gatt) return;
            if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                bleMtu = Math.max(20, mtu - 3);
            }
            if (discoveryStarted.compareAndSet(false, true)) {
                try { g.discoverServices(); } catch (Exception ignored) {}
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (g != gatt) return;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                closeGattOnly();
                mode = LinkMode.DISCONNECTED;
                statusText = "Radio link failed";
                notifyState();
                return;
            }
            if (!servicesHandled.compareAndSet(false, true)) return;

            BluetoothGattService nus = g.getService(UUID_NUS_SERVICE);
            if (nus != null) {
                BluetoothGattCharacteristic writeChar = nus.getCharacteristic(UUID_NUS_RX_WRITE);
                BluetoothGattCharacteristic notifyChar = nus.getCharacteristic(UUID_NUS_TX_NOTIFY);
                if (writeChar != null) {
                    nusWriteChar = writeChar;
                    mode = LinkMode.BLE_RNODE;
                    String addr = g.getDevice().getAddress().toUpperCase(Locale.US);
                    savedRadioAddr = addr;
                    if (!connectedName.isEmpty()) savedRadioName = connectedName;
                    prefs.edit()
                            .putString(KEY_RADIO_ADDR, savedRadioAddr)
                            .putString(KEY_RADIO_NAME, savedRadioName)
                            .apply();
                    statusText = "Connected · " + getFriendlyRadioLabel();
                    notifyState();

                    enableNotificationsWithRetry(g, notifyChar, 0);
                    final BluetoothGatt expected = g;
                    mainHandler.postDelayed(() -> {
                        if (gatt != expected || mode != LinkMode.BLE_RNODE) return;
                        if (!rnodeDetected) {
                            if (!cccdEnabled) {
                                enableNotificationsWithRetry(expected, notifyChar, 0);
                                mainHandler.postDelayed(() -> {
                                    if (gatt == expected && mode == LinkMode.BLE_RNODE && !rnodeDetected) {
                                        writeRawKiss(LoraKissCodec.buildRNodeDetectFrame(), null);
                                        writeRawKiss(LoraKissCodec.buildCrotonInfoRequestFrame(), null);
                                    }
                                }, 300L);
                            } else {
                                writeRawKiss(LoraKissCodec.buildRNodeDetectFrame(), null);
                                writeRawKiss(LoraKissCodec.buildCrotonInfoRequestFrame(), null);
                            }
                        } else if (!crotonMeshDetected) {
                            writeRawKiss(LoraKissCodec.buildCrotonInfoRequestFrame(), null);
                        }
                    }, 3000L);
                    return;
                }
            }

            closeGattOnly();
            mode = LinkMode.DISCONNECTED;
            statusText = "Unsupported BLE device";
            notifyState();
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            if (g != gatt) return;
            if (status == BluetoothGatt.GATT_SUCCESS) {
                cccdEnabled = true;
                cccdErrorRetries = 0;
                triggerHandshakeOnce(g);
                return;
            }
            if (descriptor != null && cccdErrorRetries < 5) {
                final int retry = ++cccdErrorRetries;
                final BluetoothGatt expected = g;
                mainHandler.postDelayed(() -> {
                    if (gatt == expected && mode == LinkMode.BLE_RNODE && !cccdEnabled) {
                        enableNotificationsWithRetry(expected, descriptor.getCharacteristic(), retry);
                    }
                }, 250L);
                return;
            }
            triggerHandshakeOnce(g);
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            if (g != gatt) return;
            lastWriteStatus = status;
            releaseWriteLatch();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            if (g == gatt && value != null) handleIncomingKissBytes(value, 0, value.length);
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            if (Build.VERSION.SDK_INT < 33 && g == gatt && ch != null) {
                byte[] val = ch.getValue();
                if (val != null) handleIncomingKissBytes(val, 0, val.length);
            }
        }
    };

    private void enableNotificationsWithRetry(final BluetoothGatt g,
                                              final BluetoothGattCharacteristic notifyChar,
                                              final int attempt) {
        if (g == null || g != gatt) return;
        if (notifyChar == null) {
            triggerHandshakeOnce(g);
            return;
        }
        try { g.setCharacteristicNotification(notifyChar, true); } catch (Exception ignored) {}
        BluetoothGattDescriptor cccd = notifyChar.getDescriptor(UUID_CCCD);
        if (cccd == null) {
            cccdEnabled = true;
            triggerHandshakeOnce(g);
            return;
        }
        boolean accepted;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                accepted = (g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == 0);
            } else {
                cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                accepted = g.writeDescriptor(cccd);
            }
        } catch (Exception e) {
            accepted = false;
        }
        final BluetoothGatt expected = g;
        if (accepted) {
            mainHandler.postDelayed(() -> {
                if (gatt == expected) triggerHandshakeOnce(expected);
            }, 650L);
        } else if (attempt < 5) {
            mainHandler.postDelayed(() -> {
                if (gatt == expected && !cccdEnabled) {
                    enableNotificationsWithRetry(expected, notifyChar, attempt + 1);
                }
            }, 250L);
        } else {
            triggerHandshakeOnce(expected);
        }
    }

    private void triggerHandshakeOnce(BluetoothGatt expected) {
        if (expected == null || gatt != expected) return;
        if (mode == LinkMode.BLE_RNODE && handshakeSent.compareAndSet(false, true)) {
            writeRawKiss(LoraKissCodec.buildRNodeDetectFrame(), null);
            writeRawKiss(LoraKissCodec.buildCrotonInfoRequestFrame(), null);
        }
    }

    public void disconnect() {
        disconnectInternal(true);
    }

    private void disconnectInternal(boolean notify) {
        boolean wasDemo = (mode == LinkMode.DEMO);
        stopScanInternal();
        cancelConnectRetry();
        closeGattOnly();
        lastTargetDevice = null;
        connectRetryCount = 0;
        if (wasDemo) {
            heardNearby.clear();
            lastRssi = 0;
            lastSnr = 0f;
        }
        rnodeDetected = false;
        crotonMeshDetected = false;
        cccdEnabled = false;
        cccdErrorRetries = 0;
        firmwareVersion = "";
        connectedName = "";
        mode = LinkMode.DISCONNECTED;
        statusText = !savedRadioName.isEmpty() ? ("Saved: " + savedRadioName) : "Offline";
        if (notify) notifyState();
    }

    private void closeGattOnly() {
        BluetoothGatt old = gatt;
        gatt = null;
        nusWriteChar = null;
        releaseWriteLatch();
        if (old != null) {
            try { old.disconnect(); } catch (Exception ignored) {}
            try { old.close(); } catch (Exception ignored) {}
        }
    }

    private void releaseWriteLatch() {
        CountDownLatch l = writeLatch;
        if (l != null) l.countDown();
    }

    // ------------------------------------------------------------------ Demo Loopback Mode

    public void enableDemoMode(boolean on) {
        if (!on) {
            if (mode == LinkMode.DEMO) disconnect();
            return;
        }
        disconnectInternal(false);
        kissDecoder.reset();
        heardNearby.clear();

        mode = LinkMode.DEMO;
        connectedName = "Demo Radio";
        statusText = "Demo Mode Active";
        rnodeDetected = true;
        crotonMeshDetected = true;
        firmwareVersion = "0.4.1-mesh";
        lastRssi = -76;
        lastSnr = 9.0f;

        store.seedDemoDataIfEmpty();
        long now = System.currentTimeMillis();
        heardNearby.record("ALEX-V4", "Handheld", -76, 9.0f, now - 45_000L, callsign);
        heardNearby.record("MAYA-02", "Handheld", -84, 7.25f, now - 120_000L, callsign);
        heardNearby.record("ATTIC", "Base", -68, 10.5f, now - 20_000L, callsign);
        heardNearby.record("TRAIL-07", "Nearby", -93, 4.5f, now - 10_000L, callsign);
        notifyState();
    }

    // ------------------------------------------------------------------ Outgoing Messages

    /**
     * Sends a text message to the specified thread:
     *   - `#group` -> Group Channel broadcast (`target = ""`)
     *   - Contact callsign -> Direct Message (`target = threadId`)
     */
    public boolean sendToThread(String threadId, String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String clean = text.trim();
        String normTid = MessageStore.normalizeThreadId(threadId);
        boolean isGroup = MessageStore.GROUP_THREAD_ID.equals(normTid);
        String target = isGroup ? "" : normTid;

        if (!isConnected()) {
            statusText = "Connect radio or try Demo";
            notifyState();
            return false;
        }

        long now = System.currentTimeMillis();
        String msgId = MessageStore.generateMessageId();
        boolean instantDelivered = (mode == LinkMode.DEMO);
        MessageStore.ChatMessage outgoing = new MessageStore.ChatMessage(
                msgId, normTid, callsign, "You", clean, true, instantDelivered, 0, 0f, now);
        store.appendMessage(outgoing);
        notifyState();

        if (mode == LinkMode.DEMO) {
            final int seq = demoReplySeq++;
            final String replyCallsign = isGroup
                    ? ((seq % 2 == 0) ? "ALEX-V4" : "ATTIC")
                    : normTid;
            final String replyTarget = isGroup ? "" : callsign;
            final int simRssi = -74 - (seq % 12);
            final float simSnr = 9.25f - (seq % 4) * 0.75f;
            final String replyText = buildDemoReply(clean, isGroup, store.resolveDisplayName(replyCallsign));

            // Exercise real Reticulum PLAIN "CM" + KISS framing + chunked BLE RX decoder
            mainHandler.postDelayed(() -> {
                if (mode != LinkMode.DEMO) return;
                byte[] rns = LoraKissCodec.encodeReticulumChatPacket(channel, replyCallsign, replyTarget, replyText);
                byte[] block = LoraKissCodec.buildRxStatAndDataBlock(simRssi, simSnr, rns);
                feedInChunks(block, 20);
            }, 680L);
            return true;
        }

        byte[] payload = (crotonMeshDetected || !isGroup)
                ? LoraKissCodec.encodeReticulumChatPacket(channel, callsign, target, clean)
                : LoraKissCodec.encodeChatPacket(callsign, clean);
        byte[] frame = LoraKissCodec.wrapKissFrame(LoraKissCodec.CMD_DATA, payload);
        writeRawKiss(frame, () -> {
            store.markMessageDelivered(normTid, msgId);
            notifyState();
        });
        return true;
    }

    private void writeRawKiss(byte[] framed, Runnable onSuccess) {
        if (framed == null || framed.length == 0) return;
        if (mode != LinkMode.BLE_RNODE || gatt == null || nusWriteChar == null) return;

        txExec.execute(() -> {
            int step = Math.max(20, Math.min(180, bleMtu));
            for (int off = 0; off < framed.length; off += step) {
                BluetoothGatt g = gatt;
                BluetoothGattCharacteristic ch = nusWriteChar;
                if (g == null || ch == null || mode != LinkMode.BLE_RNODE) return;
                byte[] slice = Arrays.copyOfRange(framed, off, Math.min(framed.length, off + step));
                int writeType = ((ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                        ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
                boolean chunkOk = false;
                for (int attempt = 0; attempt < 3; attempt++) {
                    if (gatt != g || nusWriteChar == null || mode != LinkMode.BLE_RNODE) return;
                    CountDownLatch latch = new CountDownLatch(1);
                    lastWriteStatus = -1;
                    writeLatch = latch;
                    boolean accepted;
                    try {
                        if (Build.VERSION.SDK_INT >= 33) {
                            accepted = (g.writeCharacteristic(ch, slice, writeType) == 0);
                        } else {
                            ch.setWriteType(writeType);
                            ch.setValue(slice);
                            accepted = g.writeCharacteristic(ch);
                        }
                        if (accepted) {
                            boolean signaled = latch.await(300L, TimeUnit.MILLISECONDS);
                            if (gatt != g || mode != LinkMode.BLE_RNODE) return;
                            if (signaled && lastWriteStatus == BluetoothGatt.GATT_SUCCESS) {
                                chunkOk = true;
                                break;
                            }
                        }
                        Thread.sleep(30L);
                    } catch (Exception ignored) {
                        return;
                    } finally {
                        writeLatch = null;
                    }
                }
                if (!chunkOk) {
                    // Abort remaining slices to avoid sending a corrupted partial KISS frame
                    return;
                }
            }
            if (onSuccess != null) {
                mainHandler.post(onSuccess);
            }
        });
    }

    // ------------------------------------------------------------------ Incoming KISS Dispatch

    private void feedInChunks(byte[] bytes, int chunkSize) {
        for (int pos = 0; pos < bytes.length; pos += chunkSize) {
            handleIncomingKissBytes(bytes, pos, Math.min(chunkSize, bytes.length - pos));
        }
    }

    private void handleIncomingKissBytes(byte[] data, int offset, int len) {
        List<LoraKissCodec.KissFrame> frames = kissDecoder.feed(data, offset, len);
        if (frames.isEmpty()) return;

        boolean needNotify = false;
        for (LoraKissCodec.KissFrame f : frames) {
            if (f.cmd == LoraKissCodec.CMD_DETECT && f.payload.length >= 1
                    && f.payload[0] == LoraKissCodec.DETECT_RESP) {
                rnodeDetected = true;
                statusText = "Connected · " + getFriendlyRadioLabel();
                needNotify = true;
            } else if (f.cmd == LoraKissCodec.CMD_CROTON_INFO && f.payload.length > 0) {
                crotonMeshDetected = true;
                rnodeDetected = true;
                String raw = new String(f.payload, StandardCharsets.UTF_8);
                Map<String, String> info = LoraKissCodec.parseCrotonInfo(raw);
                String fw = info.get("fw");
                if (fw != null && !fw.isEmpty()) firmwareVersion = fw;
                String boardCh = info.get("channel");
                if (boardCh != null && !boardCh.trim().isEmpty()) {
                    channel = LoraKissCodec.normalizeAspect(boardCh);
                    prefs.edit().putString(KEY_CHANNEL, channel).apply();
                }
                statusText = "Connected · " + getFriendlyRadioLabel();
                needNotify = true;
            } else if (f.cmd == LoraKissCodec.CMD_STAT_RSSI && f.payload.length >= 1) {
                lastRssi = LoraKissCodec.decodeRssiDbm(f.payload[0]);
            } else if (f.cmd == LoraKissCodec.CMD_STAT_SNR && f.payload.length >= 1) {
                lastSnr = LoraKissCodec.decodeSnrDb(f.payload[0]);
            } else if (f.cmd == LoraKissCodec.CMD_DATA && f.payload.length > 0) {
                if (handleIncomingDataPayload(f.payload)) {
                    needNotify = false;
                } else {
                    needNotify = true;
                }
            }
        }
        if (needNotify) notifyState();
    }

    private boolean handleIncomingDataPayload(byte[] payload) {
        LoraKissCodec.DecodedPacket pkt = LoraKissCodec.decodePayload(payload, channel, callsign);
        if (pkt == null) return false;
        if (pkt.sender.equalsIgnoreCase(callsign)) return false;

        long now = System.currentTimeMillis();
        String senderNorm = MessageStore.normalizeCallsign(pkt.sender);

        // Always record heard callsigns for 1-tap "Nearby" Add Contact chips
        if (!senderNorm.isEmpty() && !"LORA".equals(senderNorm) && !"NODE".equals(senderNorm)) {
            String tag = (pkt.kind == LoraKissCodec.PacketKind.PEER_BEACON) ? pkt.text : "Nearby";
            heardNearby.record(senderNorm, tag, lastRssi, lastSnr, now, callsign);
            store.recordHeard(senderNorm, now, lastRssi);
        }

        if (pkt.kind == LoraKissCodec.PacketKind.PEER_BEACON) {
            return false;
        }

        String body = pkt.text.trim();
        if (body.isEmpty()) return false;

        // Route Direct Messages to sender's 1-on-1 thread; group broadcasts to `#group`
        String threadId = pkt.isDirectMessage()
                ? MessageStore.normalizeThreadId(senderNorm)
                : MessageStore.GROUP_THREAD_ID;
        String senderName = store.resolveDisplayName(senderNorm);

        String id = (mode == LinkMode.DEMO)
                ? (MessageStore.DEMO_ID_PREFIX + "rx-" + now + "-" + demoReplySeq)
                : MessageStore.generateMessageId();
        MessageStore.ChatMessage msg = new MessageStore.ChatMessage(
                id, threadId, senderNorm, senderName, body, false, true, lastRssi, lastSnr, now);
        MessageStore.ChatMessage saved = store.appendMessage(msg);

        if (isViewingThreadInForeground(threadId)) {
            store.markThreadRead(threadId);
        }

        maybeRequestTileUpdate();
        for (Listener l : listeners) {
            mainHandler.post(() -> {
                l.onIncomingMessage(saved);
                l.onStateChanged();
            });
        }
        return true;
    }

    private static String buildDemoReply(String sent, boolean isGroup, String speakerName) {
        String low = sent.toLowerCase(Locale.US);
        if (low.contains("help")) return "On my way right now — stay where you are!";
        if (low.contains("way")) return "Awesome, see you in a few!";
        if (low.contains("here")) return "Great, I'll step outside now.";
        if (low.contains("call")) return "Got it — free to talk in 5 minutes.";
        if (low.contains("check")) return isGroup ? "All good over here!" : "All clear on my end!";
        if (low.equals("ok") || low.equals("yes")) return "Sounds good!";
        String clip = (sent.length() > 28) ? (sent.substring(0, 28) + "…") : sent;
        return "Got it: \"" + clip + "\"";
    }

    // ------------------------------------------------------------------ Permissions & Notifications

    private BluetoothAdapter getBluetoothAdapter() {
        BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
        return (bm != null) ? bm.getAdapter() : null;
    }

    public boolean hasConnectPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    public boolean hasScanPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return appCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void notifyState() {
        maybeRequestTileUpdate();
        for (Listener l : listeners) {
            mainHandler.post(l::onStateChanged);
        }
    }

    private String computePinnedSignature() {
        List<MessageStore.Contact> contacts = store.listContactsSorted();
        StringBuilder sb = new StringBuilder();
        int n = Math.min(2, contacts.size());
        for (int i = 0; i < n; i++) {
            MessageStore.Contact c = contacts.get(i);
            sb.append(c.callsign).append(':').append(c.displayName).append(':').append(c.pinned).append('|');
        }
        sb.append(channel);
        return sb.toString();
    }

    private synchronized void maybeRequestTileUpdate() {
        LinkMode curMode = mode;
        int curUnread = store.getTotalUnreadCount();
        String curPinned = computePinnedSignature();

        boolean modeChanged = (curMode != lastTileMode);
        boolean unreadChanged = (curUnread != lastTileUnread);
        boolean pinnedChanged = !curPinned.equals(lastTilePinnedSig);
        if (!modeChanged && !unreadChanged && !pinnedChanged) return;

        long now = System.currentTimeMillis();
        long elapsed = now - lastTileUpdateMs;
        if (modeChanged || unreadChanged || elapsed >= TILE_UPDATE_MIN_INTERVAL_MS) {
            dispatchTileUpdateNow(curMode, curUnread, curPinned, now);
        } else if (!tileUpdatePending) {
            tileUpdatePending = true;
            long delay = TILE_UPDATE_MIN_INTERVAL_MS - elapsed;
            mainHandler.postDelayed(() -> {
                synchronized (MessagesRadioEngine.this) {
                    tileUpdatePending = false;
                    LinkMode m = mode;
                    int u = store.getTotalUnreadCount();
                    String p = computePinnedSignature();
                    if (m != lastTileMode || u != lastTileUnread || !p.equals(lastTilePinnedSig)) {
                        dispatchTileUpdateNow(m, u, p, System.currentTimeMillis());
                    }
                }
            }, delay);
        }
    }

    private void dispatchTileUpdateNow(LinkMode curMode, int curUnread, String curPinned, long now) {
        lastTileMode = curMode;
        lastTileUnread = curUnread;
        lastTilePinnedSig = curPinned;
        lastTileUpdateMs = now;
        try {
            TileService.getUpdater(appCtx).requestUpdate(MessagesTileService.class);
        } catch (Throwable ignored) {}
    }

    private static String safeTrim(String s) {
        return (s == null) ? "" : s.trim();
    }
}
