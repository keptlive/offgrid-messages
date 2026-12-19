package com.iwearlink.messages;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java RNode KISS + Reticulum PLAIN ("CM") LoRa Wire Codec (ZERO Android dependencies).
 *
 * Byte-for-byte compatible with:
 *   - Heltec WiFi LoRa 32 V4 running Croton Mesh `0.4.1-mesh` BLE/RNode firmware
 *   - OffGrid Watch / OffGrid Radio (`com.iwearlink.offgrid`)
 *   - Standard RNode_Firmware BLE Nordic UART KISS frames (`C:` / `P:` / UTF-8 fallback)
 *
 * Supports both Group Channel broadcasts (`target = ""`) and Direct Messages (`target = callsign`),
 * rejects oversized KISS frames cleanly, and filters out non-chat Reticulum & E2EE control packets.
 */
public final class LoraKissCodec {

    // --- Standard RNode KISS Framing Bytes ---
    public static final byte FEND  = (byte) 0xC0;
    public static final byte FESC  = (byte) 0xDB;
    public static final byte TFEND = (byte) 0xDC;
    public static final byte TFESC = (byte) 0xDD;

    // --- RNode KISS Command Bytes ---
    public static final byte CMD_DATA        = 0x00;
    public static final byte CMD_FREQUENCY   = 0x01;
    public static final byte CMD_BANDWIDTH   = 0x02;
    public static final byte CMD_TXPOWER     = 0x03;
    public static final byte CMD_SF          = 0x04;
    public static final byte CMD_CR          = 0x05;
    public static final byte CMD_RADIO_STATE = 0x06;
    public static final byte CMD_DETECT      = 0x08;
    public static final byte CMD_STAT_RSSI   = 0x23;
    public static final byte CMD_STAT_SNR    = 0x24;
    public static final byte CMD_CROTON_INFO = (byte) 0xE2;

    public static final byte DETECT_REQ  = 0x73;
    public static final byte DETECT_RESP = 0x46;

    // --- FCC Part 15.247(a)(2) Unlicensed US 915 MHz DTS Preset Metadata ---
    public static final String FCC_DTS_PRESET_LABEL = "918.5 MHz · SF12 / 500 kHz DTS";
    public static final int FCC_DTS_FREQ_HZ  = 918_500_000;
    public static final int FCC_DTS_BW_HZ    = 500_000;
    public static final int FCC_DTS_SF       = 12;
    public static final int FCC_DTS_CR       = 6;
    public static final int FCC_DTS_TX_POWER = 22;

    // --- Reticulum PLAIN Packet Constants (Heltec V4 0.4.1-mesh interop) ---
    public static final String DEFAULT_CROTON_CHANNEL = "croton";
    public static final int HEADER_TYPE_1   = 0x00;
    public static final int PROP_BROADCAST  = 0x00;
    public static final int DEST_PLAIN      = 0x02;
    public static final int PKT_DATA        = 0x00;
    public static final int PKT_ANNOUNCE    = 0x01;
    public static final int CTX_NONE        = 0x00;
    public static final int MAX_FRAME_BYTES = 560;
    public static final int MAX_TEXT_BYTES  = 200;

    private static final byte[] CROTON_CHAT_DEST = crotonChatDest(DEFAULT_CROTON_CHANNEL);
    private static final byte[] CROTON_PEER_DEST = crotonPeerDest(DEFAULT_CROTON_CHANNEL);

    private LoraKissCodec() {}

    // ------------------------------------------------------------------ KISS Framing

    /**
     * Wraps a KISS command byte and raw payload into a framed byte sequence:
     * `FEND | cmd | escaped(payload) | FEND`.
     */
    public static byte[] wrapKissFrame(byte cmd, byte[] payload) {
        int cap = (payload == null ? 0 : payload.length) + 8;
        ByteArrayOutputStream out = new ByteArrayOutputStream(cap);
        out.write(FEND & 0xFF);
        out.write(cmd & 0xFF);
        if (payload != null) {
            for (byte b : payload) {
                if (b == FEND) {
                    out.write(FESC & 0xFF);
                    out.write(TFEND & 0xFF);
                } else if (b == FESC) {
                    out.write(FESC & 0xFF);
                    out.write(TFESC & 0xFF);
                } else {
                    out.write(b & 0xFF);
                }
            }
        }
        out.write(FEND & 0xFF);
        return out.toByteArray();
    }

    /** Builds the standard RNode DETECT request frame (`C0 08 73 C0`). */
    public static byte[] buildRNodeDetectFrame() {
        return wrapKissFrame(CMD_DETECT, new byte[]{ DETECT_REQ });
    }

    /** Builds the Croton V4 `0.4.1-mesh` board info telemetry request (`C0 E2 C0`). */
    public static byte[] buildCrotonInfoRequestFrame() {
        return wrapKissFrame(CMD_CROTON_INFO, null);
    }

    /** Decodes an RNode `CMD_STAT_RSSI` payload byte into dBm (`(raw & 0xFF) - 157`). */
    public static int decodeRssiDbm(byte raw) {
        return (raw & 0xFF) - 157;
    }

    /** Encodes an RSSI value (dBm) into an RNode `CMD_STAT_RSSI` byte. */
    public static byte encodeRssiByte(int rssiDbm) {
        return (byte) Math.max(0, Math.min(255, rssiDbm + 157));
    }

    /** Decodes an RNode `CMD_STAT_SNR` signed payload byte into dB (`raw * 0.25f`). */
    public static float decodeSnrDb(byte raw) {
        return raw * 0.25f;
    }

    /** Encodes an SNR value (dB) into an RNode `CMD_STAT_SNR` signed byte. */
    public static byte encodeSnrByte(float snrDb) {
        return (byte) Math.max(-128, Math.min(127, Math.round(snrDb * 4.0f)));
    }

    /** Builds a combined RSSI + SNR + DATA KISS block matching Heltec V4 RX framing. */
    public static byte[] buildRxStatAndDataBlock(int rssiDbm, float snrDb, byte[] dataPayload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream((dataPayload == null ? 0 : dataPayload.length) + 16);
        writeAll(out, wrapKissFrame(CMD_STAT_RSSI, new byte[]{ encodeRssiByte(rssiDbm) }));
        writeAll(out, wrapKissFrame(CMD_STAT_SNR, new byte[]{ encodeSnrByte(snrDb) }));
        writeAll(out, wrapKissFrame(CMD_DATA, dataPayload));
        return out.toByteArray();
    }

    /** Represents a single decoded KISS frame. */
    public static final class KissFrame {
        public final byte cmd;
        public final byte[] payload;

        public KissFrame(byte cmd, byte[] payload) {
            this.cmd = cmd;
            this.payload = (payload == null) ? new byte[0] : payload;
        }

        public int cmdUnsigned() {
            return cmd & 0xFF;
        }
    }

    /**
     * Streaming KISS frame decoder supporting arbitrary BLE 20-byte MTU splits,
     * shared or double FEND delimiters, back-to-back frames, FESC escapes,
     * and whole-frame rejection when exceeding `MAX_FRAME_BYTES`.
     */
    public static final class KissDecoder {
        private boolean inFrame = false;
        private boolean escaped = false;
        private boolean overflow = false;
        private int cmd = -1;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        public synchronized List<KissFrame> feed(byte[] chunk) {
            if (chunk == null || chunk.length == 0) return Collections.emptyList();
            return feed(chunk, 0, chunk.length);
        }

        public synchronized List<KissFrame> feed(byte[] chunk, int offset, int length) {
            if (chunk == null || length <= 0) return Collections.emptyList();
            int end = Math.min(chunk.length, offset + length);
            List<KissFrame> frames = new ArrayList<>();

            for (int i = Math.max(0, offset); i < end; i++) {
                byte b = chunk[i];
                if (b == FEND) {
                    if (inFrame && cmd >= 0 && !overflow) {
                        frames.add(new KissFrame((byte) cmd, buf.toByteArray()));
                    }
                    inFrame = true;
                    escaped = false;
                    overflow = false;
                    cmd = -1;
                    buf.reset();
                    continue;
                }
                if (!inFrame) {
                    continue;
                }
                if (cmd < 0) {
                    cmd = b & 0xFF;
                    continue;
                }
                if (escaped) {
                    escaped = false;
                    if (overflow) continue;
                    if (buf.size() < MAX_FRAME_BYTES) {
                        if (b == TFEND) {
                            buf.write(FEND & 0xFF);
                        } else if (b == TFESC) {
                            buf.write(FESC & 0xFF);
                        } else {
                            buf.write(b & 0xFF);
                        }
                    } else {
                        overflow = true;
                    }
                } else if (b == FESC) {
                    escaped = true;
                } else if (!overflow) {
                    if (buf.size() < MAX_FRAME_BYTES) {
                        buf.write(b & 0xFF);
                    } else {
                        overflow = true;
                    }
                }
            }
            return frames;
        }

        public synchronized void reset() {
            inFrame = false;
            escaped = false;
            overflow = false;
            cmd = -1;
            buf.reset();
        }
    }

    // ------------------------------------------------------------------ Croton/OffGrid Packet Codec

    public enum PacketKind {
        CHAT,
        PING,
        PEER_BEACON,
        RAW_TEXT
    }

    public static final class DecodedPacket {
        public final PacketKind kind;
        public final String sender;
        public final String target;
        public final String text;
        public final boolean reticulumWrapped;

        public DecodedPacket(PacketKind kind, String sender, String text, boolean reticulumWrapped) {
            this(kind, sender, "", text, reticulumWrapped);
        }

        public DecodedPacket(PacketKind kind, String sender, String target, String text, boolean reticulumWrapped) {
            this.kind = kind;
            this.sender = (sender == null || sender.isEmpty()) ? "Node" : sender;
            this.target = (target == null) ? "" : target.trim();
            this.text = (text == null) ? "" : text;
            this.reticulumWrapped = reticulumWrapped;
        }

        public boolean isDirectMessage() {
            return !target.isEmpty() && !"*".equals(target) && !"all".equalsIgnoreCase(target);
        }
    }

    /** Cleans a callsign for compact wire encoding (max 16 chars, no colons/pipes/semicolons/newlines). */
    public static String sanitizeCallsign(String raw) {
        if (raw == null) return "WATCH";
        StringBuilder sb = new StringBuilder();
        String trimmed = raw.trim();
        for (int i = 0; i < trimmed.length() && sb.length() < 16; i++) {
            char c = trimmed.charAt(i);
            if (c >= 0x20 && c < 0x7F && c != ':' && c != '|' && c != ';') {
                sb.append(c);
            }
        }
        return sb.length() == 0 ? "WATCH" : sb.toString();
    }

    /** Encodes a compact OffGrid UTF-8 chat packet: `C:<callsign>:<text>`. */
    public static byte[] encodeChatPacket(String callsign, String text) {
        String cs = sanitizeCallsign(callsign);
        String msg = (text == null) ? "" : text.trim();
        String prefix = "C:" + cs + ":";
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        int avail = Math.max(0, MAX_TEXT_BYTES - prefixBytes.length);
        byte[] textBytes = clipUtf8(msg, avail);
        byte[] out = new byte[prefixBytes.length + textBytes.length];
        System.arraycopy(prefixBytes, 0, out, 0, prefixBytes.length);
        System.arraycopy(textBytes, 0, out, prefixBytes.length, textBytes.length);
        return out;
    }

    /** Encodes a compact OffGrid UTF-8 ping packet: `P:<callsign>`. */
    public static byte[] encodePingPacket(String callsign) {
        String cs = sanitizeCallsign(callsign);
        return ("P:" + cs).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Encodes a Heltec V4 `0.4.1-mesh` Reticulum PLAIN group chat packet (`target = ""`).
     */
    public static byte[] encodeReticulumChatPacket(String channel, String callsign, String text) {
        return encodeReticulumChatPacket(channel, callsign, "", text);
    }

    /**
     * Encodes a Heltec V4 `0.4.1-mesh` Reticulum PLAIN group broadcast (`target = ""`)
     * or Direct Message (`target = contactCallsign`) using the `"CM"` Croton ChatEnvelope.
     */
    public static byte[] encodeReticulumChatPacket(String channel, String callsign, String target, String text) {
        String cleanTarget = (target == null || target.trim().isEmpty()) ? "" : sanitizeCallsign(target);
        byte[] env = encodeCrotonChatEnvelope(sanitizeCallsign(callsign), cleanTarget, text == null ? "" : text.trim());
        return encodeReticulumPlainPacket(crotonChatDest(channel), env);
    }

    /** Encodes a Heltec V4 `0.4.1-mesh` Reticulum PLAIN `!ping` chat packet. */
    public static byte[] encodeReticulumPingPacket(String channel, String callsign) {
        return encodeReticulumChatPacket(channel, callsign, "!ping");
    }

    /** Encodes a Heltec V4 `0.4.1-mesh` Reticulum PLAIN peer beacon (`<callsign>|<tag>`). */
    public static byte[] encodeReticulumPeerBeacon(String channel, String callsign, String tag) {
        String cleanTag = (tag == null || tag.trim().isEmpty()) ? "OffGrid-Messages" : tag.trim();
        String body = sanitizeCallsign(callsign) + "|" + cleanTag;
        return encodeReticulumPlainPacket(crotonPeerDest(channel), body.getBytes(StandardCharsets.UTF_8));
    }

    public static DecodedPacket decodePayload(byte[] payload) {
        return decodePayload(payload, DEFAULT_CROTON_CHANNEL, null);
    }

    public static DecodedPacket decodePayload(byte[] payload, String channel) {
        return decodePayload(payload, channel, null);
    }

    /**
     * Decodes an incoming `CMD_DATA` payload from either:
     *   1. Heltec V4 `0.4.1-mesh` Reticulum PLAIN packet (`CM` group or DM envelope, `C:`/`P:`, or peer beacon)
     *   2. Raw Croton `"CM"` envelope
     *   3. Compact OffGrid UTF-8 `C:<sender>:<text>` chat or `P:<sender>` ping packet
     *   4. Generic RNode plain UTF-8 text frame fallback
     *
     * Non-chat Reticulum destinations (`loramidi.range.*`, `loramidi.voice.*`, other channels)
     * and Croton E2EE control envelopes (`"CE"`, `"KA"`, `"KQ"`) return `null`.
     * When `ownCallsign` is non-empty, DMs addressed to another callsign are filtered out (`null`).
     */
    public static DecodedPacket decodePayload(byte[] payload, String channel, String ownCallsign) {
        if (payload == null || payload.length == 0) return null;

        String normChan = normalizeAspect(channel);
        byte[] chatDest = DEFAULT_CROTON_CHANNEL.equals(normChan)
                ? CROTON_CHAT_DEST : crotonChatDest(normChan);
        byte[] peerDest = DEFAULT_CROTON_CHANNEL.equals(normChan)
                ? CROTON_PEER_DEST : crotonPeerDest(normChan);

        // 1. Reticulum PLAIN packet first (matching Heltec V4 0.4.1-mesh)
        ReticulumPacket rns = decodeReticulumPacket(payload);
        if (rns != null) {
            if (Arrays.equals(rns.destHash, chatDest)) {
                if (isCrotonControlEnvelope(rns.data)) {
                    return null;
                }
                if (isCrotonCmEnvelope(rns.data)) {
                    DecodedPacket cm = decodeCrotonCmEnvelope(rns.data);
                    return filterByOwnCallsign(cm, ownCallsign);
                }
                return decodeTextWire(rns.data, true);
            }
            if (Arrays.equals(rns.destHash, peerDest)) {
                String raw = new String(rns.data, StandardCharsets.UTF_8).trim();
                if (!raw.isEmpty()) {
                    int bar = raw.indexOf('|');
                    String call = (bar >= 0) ? raw.substring(0, bar).trim() : raw;
                    String info = (bar >= 0) ? raw.substring(bar + 1).trim() : "RNS";
                    return new DecodedPacket(PacketKind.PEER_BEACON, call, info, true);
                }
                return null;
            }
            if (rns.pktType == PKT_ANNOUNCE && rns.destHash != null) {
                return new DecodedPacket(PacketKind.PEER_BEACON, "rns-" + toHex(rns.destHash, 3), "Announce", true);
            }
            return null;
        }

        // 2. Raw Croton "CM" envelope without Reticulum wrapper
        if (isCrotonCmEnvelope(payload)) {
            DecodedPacket cm = decodeCrotonCmEnvelope(payload);
            if (cm != null) {
                DecodedPacket unwrapped = new DecodedPacket(cm.kind, cm.sender, cm.target, cm.text, false);
                return filterByOwnCallsign(unwrapped, ownCallsign);
            }
        }

        // 3. Compact OffGrid `C:` / `P:` or generic plain UTF-8 fallback
        return decodeTextWire(payload, false);
    }

    private static DecodedPacket filterByOwnCallsign(DecodedPacket pkt, String ownCallsign) {
        if (pkt == null) return null;
        if (!pkt.isDirectMessage()) return pkt;
        if (ownCallsign == null || ownCallsign.trim().isEmpty()) return pkt;
        return pkt.target.equalsIgnoreCase(ownCallsign.trim()) ? pkt : null;
    }

    private static DecodedPacket decodeTextWire(byte[] data, boolean rnsWrapped) {
        if (data == null || data.length == 0) return null;
        String str = new String(data, StandardCharsets.UTF_8).trim();
        if (str.isEmpty()) return null;

        if (str.startsWith("C:")) {
            String rest = str.substring(2);
            int sep = rest.indexOf(':');
            if (sep >= 0) {
                String sender = rest.substring(0, sep).trim();
                String msg = rest.substring(sep + 1).trim();
                if ("!ping".equalsIgnoreCase(msg)) {
                    return new DecodedPacket(PacketKind.PING, sender.isEmpty() ? "Node" : sender, "Ping", rnsWrapped);
                }
                return new DecodedPacket(PacketKind.CHAT, sender.isEmpty() ? "Node" : sender, msg, rnsWrapped);
            }
            return new DecodedPacket(PacketKind.CHAT, "Node", rest.trim(), rnsWrapped);
        }

        if (str.startsWith("P:")) {
            String rest = str.substring(2).trim();
            int sep = rest.indexOf(':');
            String sender = (sep >= 0) ? rest.substring(0, sep).trim() : rest;
            String note = (sep >= 0) ? rest.substring(sep + 1).trim() : "Ping";
            if (note.isEmpty()) note = "Ping";
            return new DecodedPacket(PacketKind.PING, sender.isEmpty() ? "Node" : sender, note, rnsWrapped);
        }

        int printable = 0;
        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t' || (c >= 0x20 && c != 0x7F && c != '\uFFFD')) {
                printable++;
            }
        }
        if (printable * 100 < str.length() * 75) {
            return null;
        }
        return new DecodedPacket(PacketKind.RAW_TEXT, "LoRa", str, rnsWrapped);
    }

    // ------------------------------------------------------------------ Reticulum & Croton Helpers

    public static byte[] sha256(byte[] input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(input);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static String normalizeAspect(String raw) {
        if (raw == null) return DEFAULT_CROTON_CHANNEL;
        StringBuilder sb = new StringBuilder();
        String low = raw.trim().toLowerCase(Locale.US);
        for (int i = 0; i < low.length(); i++) {
            char c = low.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        return sb.length() == 0 ? DEFAULT_CROTON_CHANNEL : sb.toString();
    }

    /** Exact Reticulum PLAIN destination hash: sha256(sha256(expandedName)[:10])[:16]. */
    public static byte[] plainDestinationHash(String expandedName) {
        byte[] nameFull = sha256(expandedName.getBytes(StandardCharsets.UTF_8));
        byte[] name10 = Arrays.copyOf(nameFull, 10);
        byte[] destFull = sha256(name10);
        return Arrays.copyOf(destFull, 16);
    }

    public static byte[] crotonChatDest(String channel) {
        return plainDestinationHash("loramidi.chat." + normalizeAspect(channel));
    }

    public static byte[] crotonPeerDest(String channel) {
        return plainDestinationHash("loramidi.peer." + normalizeAspect(channel));
    }

    public static byte[] encodeReticulumPlainPacket(byte[] destHash, byte[] payload) {
        if (destHash == null || destHash.length != 16 || payload == null) return new byte[0];
        if (19 + payload.length > 500) return new byte[0];
        byte[] out = new byte[19 + payload.length];
        out[0] = (byte) (((HEADER_TYPE_1 & 1) << 6) | ((PROP_BROADCAST & 1) << 4)
                | ((DEST_PLAIN & 3) << 2) | (PKT_DATA & 3));
        out[1] = 0;
        System.arraycopy(destHash, 0, out, 2, 16);
        out[18] = CTX_NONE;
        System.arraycopy(payload, 0, out, 19, payload.length);
        return out;
    }

    private static final class ReticulumPacket {
        int headerType;
        int destType;
        int pktType;
        byte[] destHash;
        byte[] data;
    }

    private static ReticulumPacket decodeReticulumPacket(byte[] raw) {
        if (raw == null || raw.length < 19) return null;
        int flags = raw[0] & 0xFF;
        if ((flags & 0x80) != 0) return null;
        int hops = raw[1] & 0xFF;
        if (hops > 128) return null;
        int headerType = (flags >> 6) & 0x01;
        int propType = (flags >> 4) & 0x01;
        int destType = (flags >> 2) & 0x03;
        int pktType = flags & 0x03;
        if (headerType == 1 && propType == 0) return null;
        if (destType != DEST_PLAIN && pktType != PKT_ANNOUNCE) return null;

        ReticulumPacket p = new ReticulumPacket();
        p.headerType = headerType;
        p.destType = destType;
        p.pktType = pktType;
        if (headerType == HEADER_TYPE_1) {
            p.destHash = Arrays.copyOfRange(raw, 2, 18);
            p.data = Arrays.copyOfRange(raw, 19, raw.length);
            return p;
        }
        if (raw.length < 35) return null;
        p.destHash = Arrays.copyOfRange(raw, 18, 34);
        p.data = Arrays.copyOfRange(raw, 35, raw.length);
        return p;
    }

    public static byte[] encodeCrotonChatEnvelope(String sender, String target, String text) {
        byte[] s = clipUtf8(sender == null ? "WATCH" : sender, 16);
        byte[] t = clipUtf8(target == null ? "" : target, 16);
        int textLimit = Math.min(220, 231 - s.length - t.length);
        byte[] m = clipUtf8(text == null ? "" : text, textLimit);
        byte[] out = new byte[4 + s.length + t.length + m.length];
        out[0] = 'C';
        out[1] = 'M';
        out[2] = (byte) s.length;
        out[3] = (byte) t.length;
        int pos = 4;
        System.arraycopy(s, 0, out, pos, s.length); pos += s.length;
        System.arraycopy(t, 0, out, pos, t.length); pos += t.length;
        System.arraycopy(m, 0, out, pos, m.length);
        return out;
    }

    private static boolean isCrotonControlEnvelope(byte[] data) {
        if (data == null || data.length < 2) return false;
        byte b0 = data[0];
        byte b1 = data[1];
        return (b0 == 'C' && b1 == 'E') || (b0 == 'K' && (b1 == 'A' || b1 == 'Q'));
    }

    private static boolean isCrotonCmEnvelope(byte[] data) {
        if (data == null || data.length < 4) return false;
        if (data[0] != 'C' || data[1] != 'M') return false;
        int sLen = data[2] & 0xFF;
        int tLen = data[3] & 0xFF;
        return sLen <= 32 && tLen <= 32 && (4 + sLen + tLen <= data.length);
    }

    private static DecodedPacket decodeCrotonCmEnvelope(byte[] data) {
        if (!isCrotonCmEnvelope(data)) return null;
        int sLen = data[2] & 0xFF;
        int tLen = data[3] & 0xFF;
        String sender = new String(data, 4, sLen, StandardCharsets.UTF_8).trim();
        String target = (tLen > 0) ? new String(data, 4 + sLen, tLen, StandardCharsets.UTF_8).trim() : "";
        String text = new String(data, 4 + sLen + tLen, data.length - (4 + sLen + tLen), StandardCharsets.UTF_8);
        if (sender.isEmpty()) sender = "Node";
        PacketKind kind = "!ping".equalsIgnoreCase(text.trim()) ? PacketKind.PING : PacketKind.CHAT;
        return new DecodedPacket(kind, sender, target, kind == PacketKind.PING ? "Ping" : text, true);
    }

    /** Parses Heltec V4 `0.4.1-mesh` `CMD_CROTON_INFO` (`key=value;...;station=<rest>`). */
    public static Map<String, String> parseCrotonInfo(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        int pos = 0;
        int n = raw.length();
        while (pos < n) {
            int eq = raw.indexOf('=', pos);
            if (eq <= pos) break;
            String key = raw.substring(pos, eq).trim();
            if ("station".equals(key)) {
                out.put(key, raw.substring(eq + 1));
                break;
            }
            int semi = raw.indexOf(';', eq + 1);
            if (semi < 0) {
                out.put(key, raw.substring(eq + 1));
                break;
            }
            out.put(key, raw.substring(eq + 1, semi));
            pos = semi + 1;
        }
        return out;
    }

    // ------------------------------------------------------------------ Pure-Java Peer Tracker

    public static final class PeerInfo {
        public final String callsign;
        public volatile String tag;
        public volatile int rssi;
        public volatile float snr;
        public volatile long lastSeenMs;

        public PeerInfo(String callsign, String tag, int rssi, float snr, long lastSeenMs) {
            this.callsign = callsign;
            this.tag = (tag == null || tag.isEmpty()) ? "LoRa" : tag;
            this.rssi = rssi;
            this.snr = snr;
            this.lastSeenMs = lastSeenMs;
        }
    }

    /** Thread-safe bounded table of heard off-grid LoRa peers, ordered most-recent first. */
    public static final class PeerTable {
        private final int maxPeers;
        private final List<PeerInfo> peers = new ArrayList<>();

        public PeerTable(int maxPeers) {
            this.maxPeers = Math.max(1, maxPeers);
        }

        public synchronized PeerInfo record(String callsign, String tag, int rssi, float snr,
                                            long nowMs, String ownCallsign) {
            if (callsign == null || callsign.trim().isEmpty()) return null;
            String clean = callsign.trim();
            if (ownCallsign != null && clean.equalsIgnoreCase(ownCallsign.trim())) return null;

            for (int i = 0; i < peers.size(); i++) {
                PeerInfo existing = peers.get(i);
                if (existing.callsign.equalsIgnoreCase(clean)) {
                    if (tag != null && !tag.trim().isEmpty()) existing.tag = tag.trim();
                    if (rssi != 0) {
                        existing.rssi = rssi;
                        existing.snr = snr;
                    }
                    existing.lastSeenMs = nowMs;
                    if (i != 0) {
                        peers.remove(i);
                        peers.add(0, existing);
                    }
                    return existing;
                }
            }
            PeerInfo created = new PeerInfo(clean, tag, rssi, snr, nowMs);
            peers.add(0, created);
            while (peers.size() > maxPeers) {
                peers.remove(peers.size() - 1);
            }
            return created;
        }

        public synchronized List<PeerInfo> snapshot() {
            return new ArrayList<>(peers);
        }

        public synchronized int size() {
            return peers.size();
        }

        public synchronized void clear() {
            peers.clear();
        }
    }

    // ------------------------------------------------------------------ Internal Byte Utilities

    public static byte[] clipUtf8(String s, int maxBytes) {
        if (s == null || maxBytes <= 0) return new byte[0];
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        if (b.length <= maxBytes) return b;
        int end = maxBytes;
        while (end > 0 && (b[end] & 0xC0) == 0x80) end--;
        return Arrays.copyOf(b, end);
    }

    public static String toHex(byte[] bytes, int maxBytes) {
        if (bytes == null) return "";
        int n = Math.min(bytes.length, maxBytes);
        StringBuilder sb = new StringBuilder(n * 2);
        for (int i = 0; i < n; i++) {
            sb.append(String.format(Locale.US, "%02x", bytes[i] & 0xFF));
        }
        return sb.toString();
    }

    private static void writeAll(ByteArrayOutputStream out, byte[] data) {
        if (data != null && data.length > 0) out.write(data, 0, data.length);
    }
}
