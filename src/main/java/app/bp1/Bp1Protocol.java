package app.bp1;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * BP1 Pro control protocol: frame builders, stream parser and reply decoder.
 *
 * Protocol notes come from github.com/ryann-g/bp1pro-linux (MIT, see
 * LICENSE.txt), which reverse engineered the Baseus Home app.
 *
 * Send frames start with BA, replies with AA. Hex strings are upper case and
 * carry no checksum on this model family. This class is pure Java (no Android
 * imports) so the framing logic stays easy to reason about and test.
 */
final class Bp1Protocol {

    private Bp1Protocol() {}

    // ---- constants -------------------------------------------------------

    /** Reply frame lengths in bytes for known reply types (partial frames wait). */
    private static final int[] EXPECTED_LEN = new int[256];

    static {
        Arrays.fill(EXPECTED_LEN, -1);
        EXPECTED_LEN[0x02] = 6; // AA 02 <left> 00 <right> 01
        EXPECTED_LEN[0x22] = 6; // AA 22 <op> <fL> <fR> 00
        EXPECTED_LEN[0x23] = 3; // AA 23 <low-latency mode>
        EXPECTED_LEN[0x24] = 3; // AA 24 <ack>
        EXPECTED_LEN[0x25] = 3; // AA 25 <in-ear state>
        EXPECTED_LEN[0x26] = 3; // AA 26 <ack>
        EXPECTED_LEN[0x27] = 4; // AA 27 <case % > 00 (push only)
        EXPECTED_LEN[0x30] = 3; // AA 30 <eq id or failure>
        EXPECTED_LEN[0x33] = 4; // AA 33 <anc mode> <level>
        EXPECTED_LEN[0x34] = 3; // AA 34 <ack>
        EXPECTED_LEN[0x35] = 3; // AA 35 <wear state>
        EXPECTED_LEN[0x42] = 3; // AA 42 <spatial mode>
        EXPECTED_LEN[0x43] = 3; // AA 43 <ack or state>
    }

    static final int UNSET = 0xFF;
    static final int ANC_OFF = 0;
    static final int ANC_CANCEL = 1;
    static final int ANC_TRANSPARENT = 2;

    static final String[] ANC_NAMES = {"Off", "Cancel", "Transparent"};
    static final String[] ANC_PRESET_NAMES = {"Commute", "Indoor", "Outdoor"};
    static final String[] SPATIAL_NAMES = {"Off", "Music", "Cinema"};

    /** Gesture click order used by the UI: single, double, triple, long. */
    static final int[] CLICK_OPS = {0x01, 0x03, 0x00, 0x04};
    static final String[] CLICK_NAMES = {"Single tap", "Double tap", "Triple tap", "Long press"};

    static final String[] SIDE_NAMES = {"Left", "Right", "Both"};

    /** Gesture function ids and labels (GestureDataResolveManager.g). */
    static final int[] GESTURE_IDS = {0, 1, 2, 3, 4, 5, 6, 7, 11, 12, 13, 9, 10, 14, 16, 18, 27, 28};
    static final String[] GESTURE_NAMES = {
            "None", "Play / pause", "Previous track", "Next track", "Voice assistant",
            "Low latency (game)", "ANC toggle", "Spatial sound", "Volume up", "Volume down",
            "Bass boost", "Rapid mode", "Light effect", "Sleep mode", "Dynamic sound",
            "Take photo", "Switch connection", "Microphone on/off"
    };

    /** Custom EQ band plan (Hz) used by the official app. */
    static final int[] BAND_FREQS = {100, 200, 400, 800, 1000, 3000, 6000, 10000};
    static final int BAND_MIN_DB = -12;
    static final int BAND_MAX_DB = 12;
    static final int EQ_CUSTOM_SLOT = 8;

    // ---- frame builders --------------------------------------------------

    static byte[] ancQuery() {
        return hex("BA33");
    }

    /** level 0..100 for manual strength, or {@link #UNSET} (0xFF) to leave it. */
    static byte[] ancSet(int mode, int level) {
        if (mode < 0 || mode > 2) throw new IllegalArgumentException("ANC mode " + mode);
        if (level != UNSET && (level < 0 || level > 100)) {
            throw new IllegalArgumentException("ANC strength " + level);
        }
        return hex("BA34" + hex2(mode) + hex2(level));
    }

    static byte[] eqSelect(int presetId) {
        if (presetId < 0 || presetId > 15) throw new IllegalArgumentException("EQ id " + presetId);
        return hex("BA31" + hex2(presetId));
    }

    /**
     * Custom 8-band EQ upload: BA31 &lt;slot&gt; then 8 x 8 bytes:
     * freq u16 LE (Hz), gain u16 LE as int(dB*10+120), q u16 LE as int(q*10),
     * filter byte 01 + 00. Gains are whole dB in -12..+12.
     */
    static byte[] eqCustom(int[] gainsDb, int slot) {
        if (gainsDb == null || gainsDb.length != 8) {
            throw new IllegalArgumentException("custom EQ needs 8 bands");
        }
        if (slot < 0 || slot > 15) throw new IllegalArgumentException("EQ slot " + slot);
        StringBuilder sb = new StringBuilder("BA31").append(hex2(slot));
        for (int i = 0; i < 8; i++) {
            int gain = gainsDb[i];
            if (gain < BAND_MIN_DB || gain > BAND_MAX_DB) {
                throw new IllegalArgumentException("EQ gain " + gain + " dB out of range");
            }
            sb.append(le16(BAND_FREQS[i]));
            sb.append(le16((gain * 10 + 120) & 0xFFFF));
            sb.append(le16(10)); // q = 1.0
            sb.append("0100");   // filter 1 + pad
        }
        return hex(sb.toString());
    }

    static byte[] spatialQuery() {
        return hex("BA42");
    }

    static byte[] spatialSet(int mode) {
        if (mode < 0 || mode > 5) throw new IllegalArgumentException("spatial mode " + mode);
        return hex("BA43" + hex2(mode));
    }

    /**
     * Gesture bind: BA22 &lt;click op&gt; &lt;fL&gt; &lt;fR&gt;.
     * clickIndex: 0 single, 1 double, 2 triple, 3 long.
     * sideIndex: 0 left, 1 right, 2 both. FF leaves that earbud unchanged.
     */
    static byte[] gestureSet(int clickIndex, int functionId, int sideIndex) {
        if (clickIndex < 0 || clickIndex >= CLICK_OPS.length) {
            throw new IllegalArgumentException("click " + clickIndex);
        }
        if (functionId < 0 || functionId > 255) {
            throw new IllegalArgumentException("gesture function " + functionId);
        }
        if (sideIndex < 0 || sideIndex > 2) {
            throw new IllegalArgumentException("side " + sideIndex);
        }
        String f = hex2(functionId);
        String fL = sideIndex == 1 ? "FF" : f; // left: FF = unchanged
        String fR = sideIndex == 0 ? "FF" : f; // right: FF = unchanged
        return hex("BA22" + hex2(CLICK_OPS[clickIndex]) + fL + fR);
    }

    static byte[] inEarQuery() {
        return hex("BA25");
    }

    static byte[] inEarSet(boolean on) {
        return hex("BA26" + (on ? "01" : "00"));
    }

    static byte[] modeQuery() {
        return hex("BA23");
    }

    static byte[] modeSet(boolean lowLatency) {
        return hex("BA24" + (lowLatency ? "01" : "00"));
    }

    // ---- stream parser ---------------------------------------------------

    /**
     * Splits a byte stream into AA-prefixed frames. Frames start at a 0xAA
     * marker and run to the next 0xAA; a trailing partial frame of a known
     * type waits for the rest of its bytes instead of being dropped or
     * misread. Leading garbage is skipped.
     */
    static final class StreamParser {
        private static final int MAX_BUFFER = 4096;
        private byte[] buf = new byte[512];
        private int len;

        void feed(byte[] data, int offset, int count) {
            if (count <= 0) return;
            if (len + count > buf.length) {
                int cap = Math.max(buf.length * 2, len + count);
                if (cap > MAX_BUFFER) cap = MAX_BUFFER;
                buf = Arrays.copyOf(buf, cap);
            }
            int room = Math.min(count, buf.length - len);
            if (room > 0) {
                System.arraycopy(data, offset, buf, len, room);
                len += room;
            }
            if (len == buf.length) len = 0; // runaway data, never let it grow
        }

        List<byte[]> drain() {
            List<byte[]> out = new ArrayList<>();
            int pos = 0;
            while (pos < len) {
                if ((buf[pos] & 0xFF) != 0xAA) {
                    pos++;
                    continue;
                }
                int next = -1;
                for (int i = pos + 1; i < len; i++) {
                    if ((buf[i] & 0xFF) == 0xAA) {
                        next = i;
                        break;
                    }
                }
                if (next == -1) {
                    int avail = len - pos;
                    int need;
                    if (avail < 2) {
                        need = 2; // wait for the type byte
                    } else {
                        need = EXPECTED_LEN[buf[pos + 1] & 0xFF];
                    }
                    if (need > 0 && avail < need) break; // partial known frame
                    next = len;
                }
                out.add(Arrays.copyOfRange(buf, pos, next));
                pos = next;
            }
            if (pos > 0) {
                System.arraycopy(buf, pos, buf, 0, len - pos);
                len -= pos;
            }
            return out;
        }
    }

    // ---- reply decoding --------------------------------------------------

    static int type(byte[] frame) {
        return frame.length > 1 ? frame[1] & 0xFF : -1;
    }

    static int byteAt(byte[] frame, int index) {
        return index < frame.length ? frame[index] & 0xFF : -1;
    }

    static String ancLevelText(int level) {
        if (level == UNSET) return "auto";
        if (level <= 100) return "strength " + level;
        if (level <= 103) return "preset " + ANC_PRESET_NAMES[level - 101];
        return "preset id " + level;
    }

    static String ancAckText(int code) {
        switch (code) {
            case 0x01: return "ok";
            case 0x0C: return "rejected: activate Ambient ANC (double-connect) first";
            case 0x0D: return "rejected: cannot switch during a call";
            case 0x00: return "rejected: wear the earbuds properly and retry";
            default: return "status 0x" + hex2(code);
        }
    }

    static String spatialAckText(int code) {
        switch (code) {
            case 0x01: return "applied";
            case 0x0A: return "rejected: LHDC codec active (8D needs SBC/AAC)";
            case 0x0B: return "rejected: LDAC codec active (8D needs SBC/AAC)";
            case 0x0C: return "rejected: connect both earbuds first";
            case 0x0D: return "rejected: cannot set during a call";
            case 0x00: return "off (current state)";
            case 0x02: return "cinema (current state)";
            default: return "status 0x" + hex2(code);
        }
    }

    static String spatialName(int mode) {
        if (mode >= 0 && mode < SPATIAL_NAMES.length) return SPATIAL_NAMES[mode];
        return "mode " + mode;
    }

    static String ancName(int mode) {
        if (mode >= 0 && mode < ANC_NAMES.length) return ANC_NAMES[mode];
        return "mode " + mode;
    }

    /** Short human description of one device reply for the hex log. */
    static String describe(byte[] frame) {
        if (frame == null || frame.length < 3 || (frame[0] & 0xFF) != 0xAA) return "frame";
        int t = frame[1] & 0xFF;
        int v = frame[2] & 0xFF;
        switch (t) {
            case 0x02:
                if (frame.length >= 6) {
                    return "battery left " + (frame[2] & 0xFF) + "%, right " + (frame[4] & 0xFF) + "%";
                }
                return "battery reply";
            case 0x27:
                return "case battery " + v + "%";
            case 0x33:
                return "ANC " + ancName(v) + (frame.length >= 4 ? ", " + ancLevelText(frame[3] & 0xFF) : "");
            case 0x34:
                return "ANC ack: " + ancAckText(v);
            case 0x30:
                if (v == 0x00) return "EQ ack: failed (device unresponsive)";
                if (v == 0x0C) return "EQ ack: connect both earbuds first";
                if (v == 0x0D) return "EQ ack: cannot set during a call";
                return v == EQ_CUSTOM_SLOT ? "EQ ack: custom EQ applied"
                        : "EQ ack: preset " + v + " selected";
            case 0x42:
                return "8D spatial: " + spatialName(v);
            case 0x43:
                return "8D ack: " + spatialAckText(v);
            case 0x23:
                return "low-latency mode: " + (v == 1 ? "on" : "off");
            case 0x24:
                return "low-latency ack: " + (v == 0x01 ? "ok" : "0x" + hex2(v));
            case 0x25:
                return "in-ear detection: " + (v == 1 ? "on" : "off");
            case 0x26:
                return "in-ear ack: " + (v == 0x01 ? "ok" : "0x" + hex2(v));
            case 0x35:
                return v == 0x01 ? "wear detected" : "earbuds taken off";
            default:
                return "frame";
        }
    }

    // ---- helpers ---------------------------------------------------------

    static String hex2(int v) {
        return String.format(Locale.US, "%02X", v & 0xFF);
    }

    private static String le16(int v) {
        return hex2(v) + hex2(v >> 8);
    }

    static String toHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(hex2(b));
        return sb.toString();
    }

    static byte[] hex(String s) {
        if ((s.length() & 1) != 0) throw new IllegalArgumentException("odd hex length");
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
