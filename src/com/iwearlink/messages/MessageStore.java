package com.iwearlink.messages;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-Java persistent Contacts & Conversation Thread store (ZERO Android dependencies).
 *
 * Persists contacts, threads, messages, and unread counts as UTF-8 JSON inside
 * `<filesDir>/messages/` using atomic `.tmp` + `fsync` + rename writes and a self-contained
 * RFC 8259 JSON parser/serializer (zero third-party libraries).
 */
public final class MessageStore {

    public static final String GROUP_THREAD_ID = "#group";
    public static final int MAX_MESSAGES_PER_THREAD = 100;
    public static final int AVATAR_COLOR_COUNT = 8;
    public static final String DEMO_ID_PREFIX = "demo-";

    private static final String CONTACTS_FILE = "contacts.json";
    private static final String THREADS_FILE  = "threads.json";

    private static final AtomicLong ID_SEQ = new AtomicLong(1L);

    // ------------------------------------------------------------------ Data Models

    public static final class Contact {
        public final String callsign;
        public final String displayName;
        public final boolean pinned;
        public final int colorIdx;
        public final long addedMs;
        public final long lastHeardMs;
        public final int lastRssi;

        public Contact(String callsign, String displayName, boolean pinned, int colorIdx,
                       long addedMs, long lastHeardMs, int lastRssi) {
            this.callsign = normalizeCallsign(callsign);
            String dn = (displayName == null) ? "" : displayName.trim();
            this.displayName = dn.isEmpty() ? this.callsign : dn;
            this.pinned = pinned;
            this.colorIdx = Math.floorMod(colorIdx, AVATAR_COLOR_COUNT);
            this.addedMs = addedMs;
            this.lastHeardMs = lastHeardMs;
            this.lastRssi = lastRssi;
        }

        public String threadId() {
            return callsign;
        }

        public String monogram() {
            String src = !displayName.isEmpty() ? displayName : callsign;
            for (int i = 0; i < src.length(); i++) {
                char c = src.charAt(i);
                if (Character.isLetterOrDigit(c)) {
                    return String.valueOf(Character.toUpperCase(c));
                }
            }
            return "?";
        }
    }

    public static final class ChatMessage {
        public final String id;
        public final String threadId;
        public final String senderCallsign;
        public final String senderName;
        public final String text;
        public final boolean outgoing;
        public final boolean delivered;
        public final int rssi;
        public final float snr;
        public final long timeMs;

        public ChatMessage(String id, String threadId, String senderCallsign, String senderName,
                           String text, boolean outgoing, boolean delivered,
                           int rssi, float snr, long timeMs) {
            this.id = (id == null || id.trim().isEmpty()) ? generateMessageId() : id.trim();
            this.threadId = normalizeThreadId(threadId);
            String sc = (senderCallsign == null) ? "" : senderCallsign.trim();
            this.senderCallsign = sc.isEmpty() ? "NODE" : normalizeCallsign(sc);
            String sn = (senderName == null) ? "" : senderName.trim();
            this.senderName = sn.isEmpty() ? this.senderCallsign : sn;
            this.text = (text == null) ? "" : text;
            this.outgoing = outgoing;
            this.delivered = delivered;
            this.rssi = rssi;
            this.snr = snr;
            this.timeMs = timeMs;
        }

        public boolean isDemo() {
            return id.startsWith(DEMO_ID_PREFIX);
        }
    }

    public static final class ConversationSummary {
        public final String threadId;
        public final String title;
        public final String subtitle;
        public final String monogram;
        public final String preview;
        public final long lastTimeMs;
        public final int unreadCount;
        public final boolean pinned;
        public final int colorIdx;
        public final boolean isGroup;
        public final boolean isSavedContact;
        public final long lastHeardMs;

        public ConversationSummary(String threadId, String title, String subtitle, String monogram,
                                   String preview, long lastTimeMs, int unreadCount, boolean pinned,
                                   int colorIdx, boolean isGroup, boolean isSavedContact, long lastHeardMs) {
            this.threadId = threadId;
            this.title = title;
            this.subtitle = subtitle;
            this.monogram = monogram;
            this.preview = preview;
            this.lastTimeMs = lastTimeMs;
            this.unreadCount = unreadCount;
            this.pinned = pinned;
            this.colorIdx = colorIdx;
            this.isGroup = isGroup;
            this.isSavedContact = isSavedContact;
            this.lastHeardMs = lastHeardMs;
        }
    }

    // ------------------------------------------------------------------ Store State

    private final File storeDir;
    private final Map<String, Contact> contacts = new LinkedHashMap<>();
    private final Map<String, List<ChatMessage>> threads = new LinkedHashMap<>();
    private final Map<String, Integer> unreadCounts = new HashMap<>();
    private final Set<String> demoContactCallsigns = new LinkedHashSet<>();

    /**
     * Creates or loads a persistent store inside `<filesDir>/messages/`.
     */
    public MessageStore(File filesDir) {
        if (filesDir == null) {
            throw new IllegalArgumentException("filesDir must not be null");
        }
        this.storeDir = new File(filesDir, "messages");
        if (!storeDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            storeDir.mkdirs();
        }
        loadFromDisk();
    }

    public File getStoreDir() {
        return storeDir;
    }

    // ------------------------------------------------------------------ Normalization Utilities

    public static String generateMessageId() {
        return "m-" + System.currentTimeMillis() + "-" + ID_SEQ.getAndIncrement();
    }

    public static String normalizeCallsign(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        String clean = LoraKissCodec.sanitizeCallsign(raw).trim().toUpperCase(Locale.US);
        return clean;
    }

    public static String normalizeThreadId(String threadId) {
        if (threadId == null || threadId.trim().isEmpty()) return GROUP_THREAD_ID;
        String t = threadId.trim();
        if (GROUP_THREAD_ID.equalsIgnoreCase(t) || "group".equalsIgnoreCase(t) || "#".equals(t)) {
            return GROUP_THREAD_ID;
        }
        String norm = normalizeCallsign(t);
        return norm.isEmpty() ? GROUP_THREAD_ID : norm;
    }

    public static int colorIndexFor(String key) {
        if (key == null || key.isEmpty()) return 0;
        return Math.floorMod(key.toUpperCase(Locale.US).hashCode(), AVATAR_COLOR_COUNT);
    }

    public static String monogramFor(String nameOrCallsign) {
        if (nameOrCallsign == null || nameOrCallsign.trim().isEmpty()) return "?";
        String s = nameOrCallsign.trim();
        if (GROUP_THREAD_ID.equalsIgnoreCase(s) || s.startsWith("#")) return "#";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                return String.valueOf(Character.toUpperCase(c));
            }
        }
        return "?";
    }

    // ------------------------------------------------------------------ Contacts CRUD

    public synchronized Contact upsertContact(String callsign, String displayName, boolean pinned) {
        String norm = normalizeCallsign(callsign);
        if (norm.isEmpty()) {
            throw new IllegalArgumentException("Callsign must not be empty");
        }
        long now = System.currentTimeMillis();
        Contact prev = contacts.get(norm);
        String name = (displayName == null || displayName.trim().isEmpty())
                ? (prev != null ? prev.displayName : norm)
                : displayName.trim();
        int colorIdx = (prev != null) ? prev.colorIdx : colorIndexFor(norm);
        long addedMs = (prev != null) ? prev.addedMs : now;
        long lastHeardMs = (prev != null) ? prev.lastHeardMs : 0L;
        int lastRssi = (prev != null) ? prev.lastRssi : 0;

        Contact updated = new Contact(norm, name, pinned, colorIdx, addedMs, lastHeardMs, lastRssi);
        contacts.put(norm, updated);
        demoContactCallsigns.remove(norm); // User edited/saved contact becomes permanent
        saveContacts();
        return updated;
    }

    public synchronized boolean deleteContact(String callsign) {
        String norm = normalizeCallsign(callsign);
        if (norm.isEmpty()) return false;
        Contact removed = contacts.remove(norm);
        demoContactCallsigns.remove(norm);
        if (removed != null) {
            saveContacts();
            return true;
        }
        return false;
    }

    public synchronized Contact togglePin(String callsign) {
        String norm = normalizeCallsign(callsign);
        Contact existing = contacts.get(norm);
        if (existing == null) return null;
        Contact updated = new Contact(
                existing.callsign, existing.displayName, !existing.pinned,
                existing.colorIdx, existing.addedMs, existing.lastHeardMs, existing.lastRssi);
        contacts.put(norm, updated);
        saveContacts();
        return updated;
    }

    public synchronized Contact findContact(String callsign) {
        String norm = normalizeCallsign(callsign);
        if (norm.isEmpty()) return null;
        return contacts.get(norm);
    }

    public synchronized void recordHeard(String callsign, long heardMs, int rssi) {
        String norm = normalizeCallsign(callsign);
        if (norm.isEmpty()) return;
        Contact existing = contacts.get(norm);
        if (existing == null) return;
        int newRssi = (rssi != 0) ? rssi : existing.lastRssi;
        long newHeard = Math.max(existing.lastHeardMs, heardMs);
        Contact updated = new Contact(
                existing.callsign, existing.displayName, existing.pinned,
                existing.colorIdx, existing.addedMs, newHeard, newRssi);
        contacts.put(norm, updated);
        saveContacts();
    }

    /**
     * Lists all saved contacts sorted:
     *   1. Pinned contacts first
     *   2. Latest message time descending
     *   3. Alphabetical by display name (case-insensitive), then callsign
     */
    public synchronized List<Contact> listContactsSorted() {
        List<Contact> list = new ArrayList<>(contacts.values());
        list.sort((a, b) -> {
            if (a.pinned != b.pinned) return a.pinned ? -1 : 1;
            long ta = getLastMessageTimeMs(a.callsign);
            long tb = getLastMessageTimeMs(b.callsign);
            if (ta != tb) return Long.compare(tb, ta);
            int cmp = a.displayName.compareToIgnoreCase(b.displayName);
            if (cmp != 0) return cmp;
            return a.callsign.compareToIgnoreCase(b.callsign);
        });
        return list;
    }

    public synchronized String resolveDisplayName(String callsign) {
        String norm = normalizeCallsign(callsign);
        if (norm.isEmpty()) return "Unknown";
        Contact c = contacts.get(norm);
        return (c != null) ? c.displayName : norm;
    }

    public synchronized String resolveThreadTitle(String threadId, String channelName) {
        String tid = normalizeThreadId(threadId);
        if (GROUP_THREAD_ID.equals(tid)) {
            String ch = LoraKissCodec.normalizeAspect(channelName);
            return "#" + ch;
        }
        Contact c = contacts.get(tid);
        return (c != null) ? c.displayName : tid;
    }

    // ------------------------------------------------------------------ Threads & Messages

    public synchronized ChatMessage appendMessage(ChatMessage msg) {
        if (msg == null) return null;
        String tid = normalizeThreadId(msg.threadId);

        // Auto-resolve senderName from Contact list whenever available
        String resolvedName = msg.senderName;
        if (!msg.outgoing) {
            Contact senderContact = contacts.get(msg.senderCallsign);
            if (senderContact != null) {
                resolvedName = senderContact.displayName;
            }
        }

        ChatMessage stored = new ChatMessage(
                msg.id, tid, msg.senderCallsign, resolvedName,
                msg.text, msg.outgoing, msg.delivered, msg.rssi, msg.snr, msg.timeMs);

        List<ChatMessage> list = threads.computeIfAbsent(tid, k -> new ArrayList<>());
        list.add(stored);
        while (list.size() > MAX_MESSAGES_PER_THREAD) {
            list.remove(0);
        }

        if (!stored.outgoing) {
            int prevUnread = unreadCounts.getOrDefault(tid, 0);
            unreadCounts.put(tid, prevUnread + 1);
            // Refresh lastHeardMs if sender is a saved contact
            Contact c = contacts.get(stored.senderCallsign);
            if (c != null) {
                int rssi = (stored.rssi != 0) ? stored.rssi : c.lastRssi;
                long heard = Math.max(c.lastHeardMs, stored.timeMs);
                contacts.put(c.callsign, new Contact(
                        c.callsign, c.displayName, c.pinned, c.colorIdx, c.addedMs, heard, rssi));
                saveContacts();
            }
        }

        saveThreads();
        return stored;
    }

    public synchronized List<ChatMessage> getMessages(String threadId) {
        String tid = normalizeThreadId(threadId);
        List<ChatMessage> list = threads.get(tid);
        if (list == null || list.isEmpty()) return Collections.emptyList();
        return new ArrayList<>(list);
    }

    public synchronized ChatMessage getLastMessage(String threadId) {
        String tid = normalizeThreadId(threadId);
        List<ChatMessage> list = threads.get(tid);
        if (list == null || list.isEmpty()) return null;
        return list.get(list.size() - 1);
    }

    private long getLastMessageTimeMs(String threadId) {
        ChatMessage last = getLastMessage(threadId);
        return (last != null) ? last.timeMs : 0L;
    }

    public synchronized int getUnreadCount(String threadId) {
        String tid = normalizeThreadId(threadId);
        return Math.max(0, unreadCounts.getOrDefault(tid, 0));
    }

    public synchronized int getTotalUnreadCount() {
        int total = 0;
        for (Integer count : unreadCounts.values()) {
            if (count != null && count > 0) total += count;
        }
        return total;
    }

    public synchronized void markThreadRead(String threadId) {
        String tid = normalizeThreadId(threadId);
        Integer prev = unreadCounts.get(tid);
        if (prev != null && prev > 0) {
            unreadCounts.put(tid, 0);
            saveThreads();
        }
    }

    public synchronized void clearThread(String threadId) {
        String tid = normalizeThreadId(threadId);
        boolean changed = (threads.remove(tid) != null);
        Integer prev = unreadCounts.remove(tid);
        if (prev != null && prev > 0) changed = true;
        if (changed) {
            saveThreads();
        }
    }

    public synchronized boolean markMessageDelivered(String threadId, String msgId) {
        String tid = normalizeThreadId(threadId);
        List<ChatMessage> list = threads.get(tid);
        if (list == null || msgId == null) return false;
        for (int i = list.size() - 1; i >= 0; i--) {
            ChatMessage m = list.get(i);
            if (msgId.equals(m.id)) {
                if (m.delivered) return false;
                list.set(i, new ChatMessage(
                        m.id, m.threadId, m.senderCallsign, m.senderName,
                        m.text, m.outgoing, true, m.rssi, m.snr, m.timeMs));
                saveThreads();
                return true;
            }
        }
        return false;
    }

    /**
     * Builds the Inbox conversation list (Town Group + all active 1-on-1 threads sorted newest-first).
     * Town Group (`#group`) is always present so a first-time user immediately sees the group thread.
     */
    public synchronized List<ConversationSummary> listConversationsSorted(String channelName) {
        String normCh = LoraKissCodec.normalizeAspect(channelName);
        Set<String> activeThreadIds = new LinkedHashSet<>();
        activeThreadIds.add(GROUP_THREAD_ID);
        for (Map.Entry<String, List<ChatMessage>> e : threads.entrySet()) {
            if (e.getValue() != null && !e.getValue().isEmpty()) {
                activeThreadIds.add(e.getKey());
            }
        }

        List<ConversationSummary> summaries = new ArrayList<>();
        for (String tid : activeThreadIds) {
            boolean isGroup = GROUP_THREAD_ID.equals(tid);
            Contact c = isGroup ? null : contacts.get(tid);
            ChatMessage last = getLastMessage(tid);
            int unread = getUnreadCount(tid);

            String title = isGroup ? ("Town · #" + normCh) : (c != null ? c.displayName : tid);
            String subtitle = isGroup ? ("#" + normCh + " group") : ("@" + tid);
            String monogram = isGroup ? "#" : (c != null ? c.monogram() : monogramFor(tid));

            String preview;
            if (last == null) {
                preview = isGroup ? ("Tap to message #" + normCh) : "No messages yet";
            } else if (last.outgoing) {
                preview = "You: " + last.text;
            } else if (isGroup) {
                String who = resolveDisplayName(last.senderCallsign);
                preview = who + ": " + last.text;
            } else {
                preview = last.text;
            }

            long lastTime = (last != null) ? last.timeMs : 0L;
            boolean pinned = isGroup || (c != null && c.pinned);
            int colorIdx = isGroup ? 0 : (c != null ? c.colorIdx : colorIndexFor(tid));
            long lastHeard = (c != null) ? c.lastHeardMs : 0L;

            summaries.add(new ConversationSummary(
                    tid, title, subtitle, monogram, preview, lastTime, unread,
                    pinned, colorIdx, isGroup, c != null, lastHeard));
        }

        summaries.sort(new Comparator<ConversationSummary>() {
            @Override
            public int compare(ConversationSummary a, ConversationSummary b) {
                boolean aHasMsg = a.lastTimeMs > 0L;
                boolean bHasMsg = b.lastTimeMs > 0L;
                if (aHasMsg != bHasMsg) return aHasMsg ? -1 : 1;
                if (a.lastTimeMs != b.lastTimeMs) return Long.compare(b.lastTimeMs, a.lastTimeMs);
                if (a.isGroup != b.isGroup) return a.isGroup ? -1 : 1;
                return a.title.compareToIgnoreCase(b.title);
            }
        });
        return summaries;
    }

    // ------------------------------------------------------------------ Demo Data Seeding

    /**
     * Seeds realistic sample contacts and messages ONLY if the store is currently empty.
     * All demo messages are tagged with `demo-` IDs and can be cleared via `clearDemoData()`.
     */
    public synchronized boolean seedDemoDataIfEmpty() {
        if (!contacts.isEmpty() || hasAnyMessages()) {
            return false;
        }
        long now = System.currentTimeMillis();

        putDemoContact("ALEX-V4", "Alex", true, 1, now - 300_000L, now - 45_000L, -76);
        putDemoContact("MAYA-02", "Maya", true, 3, now - 240_000L, now - 120_000L, -84);
        putDemoContact("ATTIC", "Base Attic", false, 5, now - 180_000L, now - 20_000L, -68);

        appendDemoMsg(DEMO_ID_PREFIX + "grp-1", GROUP_THREAD_ID, "ATTIC", "Base Attic",
                "All clear across town — community channel is live.", -68, 10.5f, now - 180_000L);
        appendDemoMsg(DEMO_ID_PREFIX + "dm-maya-1", "MAYA-02", "MAYA-02", "Maya",
                "Charged my handheld and ready for the walk!", -84, 7.25f, now - 120_000L);
        appendDemoMsg(DEMO_ID_PREFIX + "dm-alex-1", "ALEX-V4", "ALEX-V4", "Alex",
                "Hey! Meet by the coffee shop at 4?", -76, 9.0f, now - 45_000L);

        saveContacts();
        saveThreads();
        return true;
    }

    private void putDemoContact(String callsign, String name, boolean pinned, int colorIdx,
                                long addedMs, long lastHeardMs, int lastRssi) {
        String norm = normalizeCallsign(callsign);
        contacts.put(norm, new Contact(norm, name, pinned, colorIdx, addedMs, lastHeardMs, lastRssi));
        demoContactCallsigns.add(norm);
    }

    private void appendDemoMsg(String id, String threadId, String senderCall, String senderName,
                               String text, int rssi, float snr, long timeMs) {
        String tid = normalizeThreadId(threadId);
        List<ChatMessage> list = threads.computeIfAbsent(tid, k -> new ArrayList<>());
        list.add(new ChatMessage(id, tid, senderCall, senderName, text, false, true, rssi, snr, timeMs));
        unreadCounts.put(tid, unreadCounts.getOrDefault(tid, 0) + 1);
    }

    public synchronized boolean hasDemoData() {
        if (!demoContactCallsigns.isEmpty()) return true;
        for (List<ChatMessage> list : threads.values()) {
            for (ChatMessage m : list) {
                if (m.isDemo()) return true;
            }
        }
        return false;
    }

    /** Clears demo-tagged messages and untouched demo contacts without touching user data. */
    public synchronized void clearDemoData() {
        boolean contactsChanged = false;
        for (String cs : new ArrayList<>(demoContactCallsigns)) {
            if (contacts.remove(cs) != null) contactsChanged = true;
        }
        demoContactCallsigns.clear();

        boolean threadsChanged = false;
        List<String> emptyThreads = new ArrayList<>();
        for (Map.Entry<String, List<ChatMessage>> e : threads.entrySet()) {
            List<ChatMessage> list = e.getValue();
            int before = list.size();
            list.removeIf(ChatMessage::isDemo);
            if (list.size() != before) {
                threadsChanged = true;
                if (list.isEmpty()) {
                    emptyThreads.add(e.getKey());
                    unreadCounts.remove(e.getKey());
                } else {
                    int u = unreadCounts.getOrDefault(e.getKey(), 0);
                    if (u > list.size()) unreadCounts.put(e.getKey(), list.size());
                }
            }
        }
        for (String tid : emptyThreads) {
            threads.remove(tid);
        }

        if (contactsChanged) saveContacts();
        if (threadsChanged) saveThreads();
    }

    private boolean hasAnyMessages() {
        for (List<ChatMessage> list : threads.values()) {
            if (list != null && !list.isEmpty()) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ Atomic JSON Persistence

    private void loadFromDisk() {
        loadContacts();
        loadThreads();
    }

    private void loadContacts() {
        File f = new File(storeDir, CONTACTS_FILE);
        String raw = readTextFile(f);
        if (raw == null || raw.trim().isEmpty()) return;
        try {
            Object parsed = new JsonParser(raw).parseValue();
            if (!(parsed instanceof Map)) return;
            @SuppressWarnings("unchecked")
            Map<String, Object> root = (Map<String, Object>) parsed;

            Object demoArr = root.get("demoContacts");
            if (demoArr instanceof List) {
                for (Object o : (List<?>) demoArr) {
                    if (o instanceof String) {
                        String norm = normalizeCallsign((String) o);
                        if (!norm.isEmpty()) demoContactCallsigns.add(norm);
                    }
                }
            }

            Object arr = root.get("contacts");
            if (arr instanceof List) {
                for (Object item : (List<?>) arr) {
                    if (!(item instanceof Map)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) item;
                    String cs = asString(m.get("callsign"), "");
                    if (cs.isEmpty()) continue;
                    Contact c = new Contact(
                            cs,
                            asString(m.get("displayName"), cs),
                            asBool(m.get("pinned"), false),
                            (int) asLong(m.get("colorIdx"), colorIndexFor(cs)),
                            asLong(m.get("addedMs"), 0L),
                            asLong(m.get("lastHeardMs"), 0L),
                            (int) asLong(m.get("lastRssi"), 0L));
                    contacts.put(c.callsign, c);
                }
            }
        } catch (Exception ignored) {
            // Corrupt JSON ignored safely without crashing app launch
        }
    }

    private void loadThreads() {
        File f = new File(storeDir, THREADS_FILE);
        String raw = readTextFile(f);
        if (raw == null || raw.trim().isEmpty()) return;
        try {
            Object parsed = new JsonParser(raw).parseValue();
            if (!(parsed instanceof Map)) return;
            @SuppressWarnings("unchecked")
            Map<String, Object> root = (Map<String, Object>) parsed;

            Object unreadObj = root.get("unread");
            if (unreadObj instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> um = (Map<String, Object>) unreadObj;
                for (Map.Entry<String, Object> e : um.entrySet()) {
                    int val = (int) asLong(e.getValue(), 0L);
                    if (val > 0) unreadCounts.put(normalizeThreadId(e.getKey()), val);
                }
            }

            Object threadsObj = root.get("threads");
            if (threadsObj instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> tm = (Map<String, Object>) threadsObj;
                for (Map.Entry<String, Object> e : tm.entrySet()) {
                    String tid = normalizeThreadId(e.getKey());
                    if (!(e.getValue() instanceof List)) continue;
                    List<ChatMessage> msgs = new ArrayList<>();
                    for (Object item : (List<?>) e.getValue()) {
                        if (!(item instanceof Map)) continue;
                        @SuppressWarnings("unchecked")
                        Map<String, Object> m = (Map<String, Object>) item;
                        ChatMessage cm = new ChatMessage(
                                asString(m.get("id"), generateMessageId()),
                                tid,
                                asString(m.get("senderCallsign"), "NODE"),
                                asString(m.get("senderName"), ""),
                                asString(m.get("text"), ""),
                                asBool(m.get("outgoing"), false),
                                asBool(m.get("delivered"), false),
                                (int) asLong(m.get("rssi"), 0L),
                                (float) asDouble(m.get("snr"), 0.0),
                                asLong(m.get("timeMs"), 0L));
                        msgs.add(cm);
                    }
                    while (msgs.size() > MAX_MESSAGES_PER_THREAD) {
                        msgs.remove(0);
                    }
                    if (!msgs.isEmpty()) {
                        threads.put(tid, msgs);
                    }
                }
            }
        } catch (Exception ignored) {
            // Corrupt JSON ignored safely
        }
    }

    private void saveContacts() {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"version\":1,\"demoContacts\":[");
        boolean firstDemo = true;
        for (String dc : demoContactCallsigns) {
            if (!firstDemo) sb.append(',');
            firstDemo = false;
            appendJsonString(sb, dc);
        }
        sb.append("],\"contacts\":[");
        boolean first = true;
        for (Contact c : contacts.values()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('{');
            sb.append("\"callsign\":"); appendJsonString(sb, c.callsign);
            sb.append(",\"displayName\":"); appendJsonString(sb, c.displayName);
            sb.append(",\"pinned\":").append(c.pinned);
            sb.append(",\"colorIdx\":").append(c.colorIdx);
            sb.append(",\"addedMs\":").append(c.addedMs);
            sb.append(",\"lastHeardMs\":").append(c.lastHeardMs);
            sb.append(",\"lastRssi\":").append(c.lastRssi);
            sb.append('}');
        }
        sb.append("]}");
        writeAtomic(new File(storeDir, CONTACTS_FILE), sb.toString());
    }

    private void saveThreads() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"version\":1,\"unread\":{");
        boolean firstU = true;
        for (Map.Entry<String, Integer> e : unreadCounts.entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0) continue;
            if (!firstU) sb.append(',');
            firstU = false;
            appendJsonString(sb, e.getKey());
            sb.append(':').append(e.getValue());
        }
        sb.append("},\"threads\":{");
        boolean firstT = true;
        for (Map.Entry<String, List<ChatMessage>> e : threads.entrySet()) {
            if (e.getValue() == null || e.getValue().isEmpty()) continue;
            if (!firstT) sb.append(',');
            firstT = false;
            appendJsonString(sb, e.getKey());
            sb.append(":[");
            boolean firstM = true;
            for (ChatMessage m : e.getValue()) {
                if (!firstM) sb.append(',');
                firstM = false;
                sb.append('{');
                sb.append("\"id\":"); appendJsonString(sb, m.id);
                sb.append(",\"threadId\":"); appendJsonString(sb, m.threadId);
                sb.append(",\"senderCallsign\":"); appendJsonString(sb, m.senderCallsign);
                sb.append(",\"senderName\":"); appendJsonString(sb, m.senderName);
                sb.append(",\"text\":"); appendJsonString(sb, m.text);
                sb.append(",\"outgoing\":").append(m.outgoing);
                sb.append(",\"delivered\":").append(m.delivered);
                sb.append(",\"rssi\":").append(m.rssi);
                sb.append(",\"snr\":").append(Float.isFinite(m.snr) ? m.snr : 0f);
                sb.append(",\"timeMs\":").append(m.timeMs);
                sb.append('}');
            }
            sb.append(']');
        }
        sb.append("}}");
        writeAtomic(new File(storeDir, THREADS_FILE), sb.toString());
    }

    private void writeAtomic(File target, String content) {
        if (!storeDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            storeDir.mkdirs();
        }
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(bytes);
            fos.flush();
            try { fos.getFD().sync(); } catch (Exception ignored) {}
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(target)) {
            // Fallback on filesystems where rename over existing fails
            if (target.exists()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            if (!tmp.renameTo(target)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private static String readTextFile(File f) {
        if (f == null || !f.isFile()) return null;
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ Self-Contained JSON Codec

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"':  sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
        }
        sb.append('"');
    }

    private static String asString(Object o, String def) {
        return (o instanceof String) ? (String) o : def;
    }

    private static boolean asBool(Object o, boolean def) {
        return (o instanceof Boolean) ? (Boolean) o : def;
    }

    private static long asLong(Object o, long def) {
        if (o instanceof Number) return ((Number) o).longValue();
        return def;
    }

    private static double asDouble(Object o, double def) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        return def;
    }

    private static final class JsonParser {
        private final String s;
        private int pos = 0;

        JsonParser(String s) {
            this.s = s;
        }

        Object parseValue() {
            skipWs();
            if (pos >= s.length()) throw new IllegalArgumentException("Unexpected EOF");
            char c = s.charAt(pos);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't') { expect("true"); return Boolean.TRUE; }
            if (c == 'f') { expect("false"); return Boolean.FALSE; }
            if (c == 'n') { expect("null"); return null; }
            if (c == '-' || (c >= '0' && c <= '9')) return parseNumber();
            throw new IllegalArgumentException("Unexpected char '" + c + "' at " + pos);
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (pos < s.length()) {
                skipWs();
                String key = parseString();
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':' at " + pos);
                }
                pos++;
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (pos < s.length() && s.charAt(pos) == '}') {
                    pos++;
                    return map;
                }
                throw new IllegalArgumentException("Expected ',' or '}' at " + pos);
            }
            throw new IllegalArgumentException("Unterminated object");
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (pos < s.length()) {
                list.add(parseValue());
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (pos < s.length() && s.charAt(pos) == ']') {
                    pos++;
                    return list;
                }
                throw new IllegalArgumentException("Expected ',' or ']' at " + pos);
            }
            throw new IllegalArgumentException("Unterminated array");
        }

        private String parseString() {
            if (pos >= s.length() || s.charAt(pos) != '"') {
                throw new IllegalArgumentException("Expected '\"' at " + pos);
            }
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= s.length()) throw new IllegalArgumentException("Unterminated escape");
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"':  sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/':  sb.append('/'); break;
                        case 'b':  sb.append('\b'); break;
                        case 'f':  sb.append('\f'); break;
                        case 'n':  sb.append('\n'); break;
                        case 'r':  sb.append('\r'); break;
                        case 't':  sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) throw new IllegalArgumentException("Bad unicode escape");
                            int code = Integer.parseInt(s.substring(pos, pos + 4), 16);
                            sb.append((char) code);
                            pos += 4;
                            break;
                        default:
                            sb.append(esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Number parseNumber() {
            int start = pos;
            if (pos < s.length() && s.charAt(pos) == '-') pos++;
            boolean isFloat = false;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    if ((c == '+' || c == '-') && pos > start
                            && s.charAt(pos - 1) != 'e' && s.charAt(pos - 1) != 'E') {
                        break;
                    }
                    isFloat = true;
                    pos++;
                } else {
                    break;
                }
            }
            String token = s.substring(start, pos);
            return isFloat ? Double.parseDouble(token) : Long.parseLong(token);
        }

        private void expect(String lit) {
            if (!s.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Expected " + lit + " at " + pos);
            }
            pos += lit.length();
        }

        private void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }
    }
}
