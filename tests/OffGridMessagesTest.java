import com.iwearlink.messages.LoraKissCodec;
import com.iwearlink.messages.MessageStore;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Host JVM unit test suite for OffGrid Messages pure-Java core:
 *   1. {@link LoraKissCodec} (KISS framing, Heltec V4 0.4.1-mesh Reticulum PLAIN CM Group & DM,
 *      oversized frame rejection, E2EE / non-chat filtering, C:/P:/UTF-8 fallback, PeerTable)
 *   2. {@link MessageStore} (Contacts CRUD, sorting, threads, 100-msg cap, unread tracking,
 *      unknown-DM auto-thread, name resolution, atomic JSON persistence, Demo seeding & clearing)
 *
 * Run:
 *   mkdir -p /tmp/ogm-test
 *   javac -d /tmp/ogm-test src/com/iwearlink/messages/LoraKissCodec.java \
 *         src/com/iwearlink/messages/MessageStore.java tests/OffGridMessagesTest.java
 *   java -cp /tmp/ogm-test OffGridMessagesTest
 */
public final class OffGridMessagesTest {

    private static int checks = 0;

    private static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
    }

    public static void main(String[] args) throws Exception {
        testLoraKissCodec();
        testMessageStore();
        System.out.println("OFFGRID_MESSAGES_TESTS_PASSED checks=" + checks);
    }

    // ------------------------------------------------------------------ 1. LoraKissCodec Tests

    private static void testLoraKissCodec() throws Exception {
        // KISS escaping & roundtrip
        byte[] tricky = new byte[]{
                0x01, LoraKissCodec.FEND, 0x02, LoraKissCodec.FESC, 0x03,
                LoraKissCodec.FESC, LoraKissCodec.FEND, LoraKissCodec.TFEND, LoraKissCodec.TFESC, 0x7F
        };
        byte[] wrapped = LoraKissCodec.wrapKissFrame(LoraKissCodec.CMD_DATA, tricky);
        check(wrapped[0] == LoraKissCodec.FEND && wrapped[wrapped.length - 1] == LoraKissCodec.FEND,
                "KISS outer FEND bytes");
        for (int i = 1; i < wrapped.length - 1; i++) {
            check(wrapped[i] != LoraKissCodec.FEND, "no unescaped FEND inside body at " + i);
        }
        LoraKissCodec.KissDecoder dec = new LoraKissCodec.KissDecoder();
        List<LoraKissCodec.KissFrame> single = dec.feed(wrapped);
        check(single.size() == 1 && single.get(0).cmd == LoraKissCodec.CMD_DATA
                && Arrays.equals(single.get(0).payload, tricky), "KISS escape roundtrip");

        // Chunked 7-byte BLE MTU reassembly + pre-FEND noise + shared-FEND back-to-back frames
        byte[] dmBytes = LoraKissCodec.encodeReticulumChatPacket("croton", "ALEX-V4", "WATCH", "Coffee at 4? \u2615");
        byte[] rxBlock = LoraKissCodec.buildRxStatAndDataBlock(-86, 8.75f, dmBytes);
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.write(new byte[]{ 0x55, 0x44 });
        stream.write(rxBlock, 0, rxBlock.length);
        byte[] pingFrame = LoraKissCodec.wrapKissFrame(LoraKissCodec.CMD_DATA, LoraKissCodec.encodePingPacket("MAYA-02"));
        stream.write(pingFrame, 1, pingFrame.length - 1); // shared FEND
        byte[] wire = stream.toByteArray();

        dec.reset();
        List<LoraKissCodec.KissFrame> frames = new ArrayList<>();
        for (int pos = 0; pos < wire.length; pos += 7) {
            frames.addAll(dec.feed(wire, pos, Math.min(7, wire.length - pos)));
        }
        check(frames.size() == 4, "chunked reassembly yielded 4 frames, got " + frames.size());
        check(frames.get(0).cmd == LoraKissCodec.CMD_STAT_RSSI
                && LoraKissCodec.decodeRssiDbm(frames.get(0).payload[0]) == -86, "RSSI -86 dBm");
        check(frames.get(1).cmd == LoraKissCodec.CMD_STAT_SNR
                && Math.abs(LoraKissCodec.decodeSnrDb(frames.get(1).payload[0]) - 8.75f) < 0.01f, "SNR +8.75 dB");

        LoraKissCodec.DecodedPacket dmForMe = LoraKissCodec.decodePayload(frames.get(2).payload, "croton", "watch");
        check(dmForMe != null && dmForMe.reticulumWrapped && dmForMe.kind == LoraKissCodec.PacketKind.CHAT
                && dmForMe.isDirectMessage()
                && "ALEX-V4".equals(dmForMe.sender)
                && "WATCH".equals(dmForMe.target)
                && "Coffee at 4? \u2615".equals(dmForMe.text), "Reticulum DM decoded & UTF-8 intact");
        check(LoraKissCodec.decodePayload(frames.get(2).payload, "croton", "OTHER") == null,
                "DM for another callsign filtered out");

        LoraKissCodec.DecodedPacket pingPkt = LoraKissCodec.decodePayload(frames.get(3).payload, "croton", "WATCH");
        check(pingPkt != null && pingPkt.kind == LoraKissCodec.PacketKind.PING
                && "MAYA-02".equals(pingPkt.sender), "shared-FEND P: ping decoded");

        // Group broadcast (target="") passes regardless of ownCallsign
        byte[] groupBytes = LoraKissCodec.encodeReticulumChatPacket("croton", "ATTIC", "Town net check-in");
        LoraKissCodec.DecodedPacket groupDec = LoraKissCodec.decodePayload(groupBytes, "croton", "WATCH");
        check(groupDec != null && groupDec.kind == LoraKissCodec.PacketKind.CHAT
                && !groupDec.isDirectMessage()
                && "".equals(groupDec.target)
                && "ATTIC".equals(groupDec.sender)
                && "Town net check-in".equals(groupDec.text), "Group broadcast CM decoded");

        // Channel isolation
        byte[] otherChan = LoraKissCodec.encodeReticulumChatPacket("summit", "PEAK-1", "Hi summit");
        check(LoraKissCodec.decodePayload(otherChan, "croton", "WATCH") == null,
                "other channel filtered out");
        LoraKissCodec.DecodedPacket summitOk = LoraKissCodec.decodePayload(otherChan, "SUMMIT", "WATCH");
        check(summitOk != null && "Hi summit".equals(summitOk.text), "matching custom channel decodes");

        // Non-chat Reticulum destinations (range, voice) & E2EE CE/KA/KQ filtered
        byte[] rangePkt = LoraKissCodec.encodeReticulumPlainPacket(
                LoraKissCodec.plainDestinationHash("loramidi.range.croton"),
                "RNG:100m".getBytes(StandardCharsets.UTF_8));
        byte[] voicePkt = LoraKissCodec.encodeReticulumPlainPacket(
                LoraKissCodec.plainDestinationHash("loramidi.voice.croton"),
                "VOICE:FRAME".getBytes(StandardCharsets.UTF_8));
        byte[] chatDest = LoraKissCodec.crotonChatDest("croton");
        byte[] cePkt = LoraKissCodec.encodeReticulumPlainPacket(chatDest, "CE\u0001cipher".getBytes(StandardCharsets.UTF_8));
        byte[] kaPkt = LoraKissCodec.encodeReticulumPlainPacket(chatDest, "KA:NODE:key".getBytes(StandardCharsets.UTF_8));
        byte[] kqPkt = LoraKissCodec.encodeReticulumPlainPacket(chatDest, "KQ:NODE:req".getBytes(StandardCharsets.UTF_8));
        check(LoraKissCodec.decodePayload(rangePkt, "croton") == null, "range destination ignored");
        check(LoraKissCodec.decodePayload(voicePkt, "croton") == null, "voice destination ignored");
        check(LoraKissCodec.decodePayload(cePkt, "croton") == null, "CE E2EE ignored");
        check(LoraKissCodec.decodePayload(kaPkt, "croton") == null, "KA control ignored");
        check(LoraKissCodec.decodePayload(kqPkt, "croton") == null, "KQ control ignored");

        // Oversized KISS frame dropped whole + recovery on next FEND
        byte[] tooBig = new byte[LoraKissCodec.MAX_FRAME_BYTES + 1];
        Arrays.fill(tooBig, (byte) 'X');
        tooBig[LoraKissCodec.MAX_FRAME_BYTES] = LoraKissCodec.FEND;
        ByteArrayOutputStream over = new ByteArrayOutputStream();
        byte[] bad = LoraKissCodec.wrapKissFrame(LoraKissCodec.CMD_DATA, tooBig);
        byte[] good = LoraKissCodec.wrapKissFrame(LoraKissCodec.CMD_DATA, LoraKissCodec.encodeChatPacket("REC", "Back online"));
        over.write(bad, 0, bad.length);
        over.write(good, 0, good.length);
        dec.reset();
        List<LoraKissCodec.KissFrame> recovered = dec.feed(over.toByteArray());
        check(recovered.size() == 1, "oversized KISS frame dropped, got " + recovered.size());
        LoraKissCodec.DecodedPacket recPkt = LoraKissCodec.decodePayload(recovered.get(0).payload);
        check(recPkt != null && "REC".equals(recPkt.sender) && "Back online".equals(recPkt.text),
                "clean recovery after oversized KISS drop");

        // Plain UTF-8 starting with 'H' (>= 35 bytes) & CROTON_INFO & PeerTable
        String longH = "Hello everyone on plain RNode text mode today!";
        LoraKissCodec.DecodedPacket plainH = LoraKissCodec.decodePayload(longH.getBytes(StandardCharsets.UTF_8));
        check(plainH != null && plainH.kind == LoraKissCodec.PacketKind.RAW_TEXT && longH.equals(plainH.text),
                "plain UTF-8 starting with H decoded");

        Map<String, String> info = LoraKissCodec.parseCrotonInfo(
                "fw=0.4.1-mesh;channel=riverdale;role=field;station=North;Base=2");
        check("0.4.1-mesh".equals(info.get("fw")) && "riverdale".equals(info.get("channel"))
                && "North;Base=2".equals(info.get("station")), "CROTON_INFO parsed");

        LoraKissCodec.PeerTable pt = new LoraKissCodec.PeerTable(2);
        check(pt.record("WATCH", "Self", -60, 10f, 100L, "watch") == null, "PeerTable ignores own callsign");
        pt.record("N1", "A", -90, 5f, 100L, "WATCH");
        pt.record("N2", "B", -80, 7f, 200L, "WATCH");
        pt.record("N3", "C", -70, 9f, 300L, "WATCH");
        check(pt.size() == 2 && "N3".equals(pt.snapshot().get(0).callsign), "PeerTable bounded & newest first");
    }

    // ------------------------------------------------------------------ 2. MessageStore Tests

    private static void testMessageStore() throws Exception {
        File tmpRoot = Files.createTempDirectory("offgrid-messages-test-").toFile();
        try {
            MessageStore store = new MessageStore(tmpRoot);
            File msgDir = new File(tmpRoot, "messages");
            check(msgDir.isDirectory(), "filesDir/messages/ directory created");
            check("#group".equals(MessageStore.GROUP_THREAD_ID), "GROUP_THREAD_ID is #group");

            // Contacts CRUD
            MessageStore.Contact cAlex = store.upsertContact("alex-v4", "Alex", false);
            check("ALEX-V4".equals(cAlex.callsign) && "Alex".equals(cAlex.displayName)
                    && !cAlex.pinned && "A".equals(cAlex.monogram()), "contact created & callsign normalized");

            MessageStore.Contact cZoe = store.upsertContact("ZOE-1", "Zoe", true);
            MessageStore.Contact cBen = store.upsertContact("BEN-2", "Ben", false);
            MessageStore.Contact cCara = store.upsertContact("CARA-3", "Cara", true);

            // Toggle pin & findContact
            check(store.findContact("alex-v4") != null, "findContact case-insensitive");
            MessageStore.Contact toggled = store.togglePin("zoe-1");
            check(toggled != null && !toggled.pinned, "togglePin unpinned Zoe");
            toggled = store.togglePin("ZOE-1");
            check(toggled != null && toggled.pinned, "togglePin re-pinned Zoe");

            // Sorting: pinned first (Cara, Zoe), then latest message time, then alphabetical (Alex, Ben)
            store.appendMessage(new MessageStore.ChatMessage(
                    "m1", "BEN-2", "BEN-2", "", "Hey from Ben", false, true, -88, 6.0f, 5_000L));
            store.appendMessage(new MessageStore.ChatMessage(
                    "m2", "ZOE-1", "ZOE-1", "", "Hi from Zoe", false, true, -79, 8.5f, 9_000L));

            List<MessageStore.Contact> sorted = store.listContactsSorted();
            check(sorted.size() == 4, "4 contacts saved");
            // Zoe is pinned AND has msg at 9000 -> #0; Cara is pinned with no msg -> #1;
            // Ben is unpinned with msg at 5000 -> #2; Alex is unpinned with no msg -> #3
            check("ZOE-1".equals(sorted.get(0).callsign)
                    && "CARA-3".equals(sorted.get(1).callsign)
                    && "BEN-2".equals(sorted.get(2).callsign)
                    && "ALEX-V4".equals(sorted.get(3).callsign),
                    "listContactsSorted: pinned -> latest msg time -> alphabetical");

            // Automatic senderName resolution from Contact list
            MessageStore.ChatMessage benLast = store.getLastMessage("BEN-2");
            check(benLast != null && "Ben".equals(benLast.senderName),
                    "appendMessage auto-resolved senderName from contact list");

            // Unread counts & markThreadRead
            check(store.getUnreadCount("BEN-2") == 1 && store.getUnreadCount("ZOE-1") == 1
                    && store.getTotalUnreadCount() == 2, "unread counts incremented on incoming");
            store.appendMessage(new MessageStore.ChatMessage(
                    "m3", "BEN-2", "WATCH", "You", "On my way!", true, false, 0, 0f, 6_000L));
            check(store.getUnreadCount("BEN-2") == 1, "outgoing message does not increment unread");
            check(store.markMessageDelivered("BEN-2", "m3"), "markMessageDelivered updates state");
            check(store.getLastMessage("BEN-2").delivered, "delivered flag persisted");

            store.markThreadRead("BEN-2");
            check(store.getUnreadCount("BEN-2") == 0 && store.getTotalUnreadCount() == 1,
                    "markThreadRead clears single thread unread");

            // Incoming DM from UNKNOWN callsign auto-creates thread & never loses message
            String trickyText = "Quote \"hi\" \\ slash\nLine2\tTab \uD83D\uDCAC";
            store.appendMessage(new MessageStore.ChatMessage(
                    "m-unk", "HIKER-9", "HIKER-9", "", trickyText, false, true, -101, 2.25f, 12_000L));
            check(store.getMessages("HIKER-9").size() == 1
                    && trickyText.equals(store.getLastMessage("HIKER-9").text)
                    && store.getUnreadCount("HIKER-9") == 1,
                    "unknown incoming DM auto-created thread with unread=1");
            check("HIKER-9".equals(store.resolveDisplayName("HIKER-9")), "unknown resolves to callsign");

            // Conversations list includes Town Group + active threads sorted newest-first
            List<MessageStore.ConversationSummary> convs = store.listConversationsSorted("croton");
            check(convs.size() == 4, "Town Group + 3 active DM threads in conversations");
            check("HIKER-9".equals(convs.get(0).threadId)
                    && "ZOE-1".equals(convs.get(1).threadId)
                    && "BEN-2".equals(convs.get(2).threadId)
                    && MessageStore.GROUP_THREAD_ID.equals(convs.get(3).threadId),
                    "conversations sorted newest-first with empty #group at end");

            // Saving unknown caller as contact immediately resolves display name everywhere
            store.upsertContact("HIKER-9", "Sam", false);
            check("Sam".equals(store.resolveDisplayName("HIKER-9")), "newly saved contact resolves display name");
            check("Sam".equals(store.listConversationsSorted("croton").get(0).title),
                    "conversation title updated to contact display name");

            // 100-message per-thread cap on #group
            for (int i = 1; i <= 115; i++) {
                store.appendMessage(new MessageStore.ChatMessage(
                        "g-" + i, MessageStore.GROUP_THREAD_ID, "ALEX-V4", "",
                        "Msg #" + i, false, true, -80, 7.5f, 20_000L + i));
            }
            List<MessageStore.ChatMessage> grpMsgs = store.getMessages(MessageStore.GROUP_THREAD_ID);
            check(grpMsgs.size() == 100, "thread capped at 100 messages, got " + grpMsgs.size());
            check("Msg #16".equals(grpMsgs.get(0).text) && "Msg #115".equals(grpMsgs.get(99).text),
                    "oldest 15 messages evicted, newest 100 retained");

            // Verify ZERO leftover .tmp files in filesDir/messages/
            File[] files = msgDir.listFiles();
            check(files != null && files.length >= 2, "JSON files persisted on disk");
            for (File f : files) {
                check(!f.getName().endsWith(".tmp"), "no stray .tmp file left behind: " + f.getName());
            }

            // Reload from disk in a brand-new MessageStore instance (full JSON roundtrip!)
            MessageStore reloaded = new MessageStore(tmpRoot);
            check(reloaded.listContactsSorted().size() == 5, "all 5 contacts reloaded from JSON");
            MessageStore.Contact rZoe = reloaded.findContact("ZOE-1");
            check(rZoe != null && rZoe.pinned && "Zoe".equals(rZoe.displayName), "pinned contact persisted");
            MessageStore.ChatMessage rUnk = reloaded.getLastMessage("HIKER-9");
            check(rUnk != null && trickyText.equals(rUnk.text) && rUnk.rssi == -101
                    && Math.abs(rUnk.snr - 2.25f) < 0.01f, "special JSON chars & emoji survived reload");
            check(reloaded.getMessages(MessageStore.GROUP_THREAD_ID).size() == 100,
                    "100 group messages survived reload");
            check(reloaded.getUnreadCount("HIKER-9") == 1 && reloaded.getUnreadCount("ZOE-1") == 1,
                    "unread counts survived reload");

            // Delete contact & clearThread
            check(reloaded.deleteContact("CARA-3") && reloaded.findContact("CARA-3") == null,
                    "deleteContact removed Cara");
            reloaded.clearThread(MessageStore.GROUP_THREAD_ID);
            check(reloaded.getMessages(MessageStore.GROUP_THREAD_ID).isEmpty()
                    && reloaded.getUnreadCount(MessageStore.GROUP_THREAD_ID) == 0,
                    "clearThread emptied group messages & unread");

            // seedDemoDataIfEmpty() must NOT overwrite existing non-empty store
            check(!reloaded.seedDemoDataIfEmpty(), "seedDemoDataIfEmpty is no-op on non-empty store");

            // Fresh store: seedDemoDataIfEmpty() populates Alex, Maya, Base Attic + 3 sample messages
            File demoRoot = Files.createTempDirectory("offgrid-messages-demo-").toFile();
            try {
                MessageStore demoStore = new MessageStore(demoRoot);
                check(demoStore.seedDemoDataIfEmpty(), "seedDemoDataIfEmpty seeded empty store");
                check(demoStore.hasDemoData(), "hasDemoData reports true");
                check(demoStore.findContact("ALEX-V4") != null
                        && demoStore.findContact("MAYA-02") != null
                        && demoStore.findContact("ATTIC") != null,
                        "demo contacts Alex, Maya, Base Attic present");
                check(demoStore.getTotalUnreadCount() == 3, "3 sample demo messages seeded");

                // Add a real user contact + real message, then clearDemoData() -> user data stays intact!
                demoStore.upsertContact("MOM-1", "Mom", true);
                demoStore.appendMessage(new MessageStore.ChatMessage(
                        "real-1", "MOM-1", "MOM-1", "Mom", "Dinner at 6", false, true, -72, 9f, 999_999L));
                demoStore.clearDemoData();
                check(!demoStore.hasDemoData(), "clearDemoData cleared demo flags");
                check(demoStore.findContact("ALEX-V4") == null && demoStore.findContact("MAYA-02") == null,
                        "untouched demo contacts removed");
                check(demoStore.findContact("MOM-1") != null
                        && "Dinner at 6".equals(demoStore.getLastMessage("MOM-1").text),
                        "user contact & message preserved across clearDemoData");
            } finally {
                deleteRec(demoRoot);
            }
        } finally {
            deleteRec(tmpRoot);
        }
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRec(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
