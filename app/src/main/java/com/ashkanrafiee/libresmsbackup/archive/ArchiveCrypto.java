package com.ashkanrafiee.libresmsbackup.archive;

import android.content.Context;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.CipherOutputStream;
import javax.crypto.AEADBadTagException;
import javax.crypto.BadPaddingException;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/** The small, versioned, password-encrypted container used by Libre SMS Backup. */
public final class ArchiveCrypto {
    static final byte[] MAGIC = "LSMBK002".getBytes(StandardCharsets.US_ASCII);
    static final int FORMAT_VERSION = 2;
    static final byte[] CHUNKED_MAGIC = "LSMBK003".getBytes(StandardCharsets.US_ASCII);
    static final int CHUNKED_VERSION = 3;
    // Higher desktop-oriented work factors make an empty backup take many
    // seconds on common Android hardware. Keep this mobile-tuned value in
    // every archive header so it can be reviewed in a future format revision.
    static final int PBKDF2_ITERATIONS = 100_000;
    private static final int MAX_ITERATIONS = 6_000_000;
    private static final int KEY_BITS = 256;
    private static final int SALT_BYTES = 16;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_HEADER_DEPTH = 8; // Current and legacy writers use at most two.
    private static final SecureRandom RANDOM = new SecureRandom();

    private ArchiveCrypto() {}

    public static boolean isAuthenticationFailure(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof AEADBadTagException || current instanceof BadPaddingException) return true;
            current = current.getCause();
        }
        return false;
    }

    /** Writes the authenticated archive header and returns the stream for encrypted payload bytes. */
    public static OutputStream openEncrypted(OutputStream destination, Context context,
            char[] password) throws IOException {
        return openOutput(destination, context, password, true);
    }

    /** Writes a self-describing archive; encryption can be disabled only by an explicit user choice. */
    public static OutputStream openOutput(OutputStream destination, Context context,
            char[] password, boolean encrypted) throws IOException {
        if (destination == null || (encrypted && password == null)) throw new IllegalArgumentException();
        byte[] salt = new byte[SALT_BYTES];
        byte[] iv = new byte[IV_BYTES];
        byte[] header = null;
        byte[] keyBytes = null;
        try {
            JSONObject json = new JSONObject()
                    .put("format", "LSMBK")
                    .put("version", encrypted ? CHUNKED_VERSION : FORMAT_VERSION)
                    .put("createdAt", System.currentTimeMillis())
                    .put("appVersion", appVersion(context))
                    .put("appVersionCode", appVersionCode(context));
            if (encrypted) {
                RANDOM.nextBytes(salt);
                RANDOM.nextBytes(iv);
                json.put("encryption", "password")
                        .put("kdf", new JSONObject()
                                .put("algorithm", "PBKDF2WithHmacSHA256")
                                .put("iterations", PBKDF2_ITERATIONS)
                                .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                                .put("keyBits", KEY_BITS))
                        .put("cipher", new JSONObject()
                                .put("algorithm", "AES/GCM/NoPadding")
                                .put("chunkBytes", ChunkedGcm.CHUNK_BYTES)
                                .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                                .put("tagBits", TAG_BITS));
            } else {
                json.put("encryption", "none");
            }
            header = json.toString().getBytes(StandardCharsets.UTF_8);
            if (header.length > MAX_HEADER_BYTES) throw new IOException("archive header too large");
            destination.write(encrypted ? CHUNKED_MAGIC : MAGIC);
            destination.write(encrypted ? CHUNKED_VERSION : FORMAT_VERSION);
            writeInt(destination, header.length);
            destination.write(header);
            if (!encrypted) return PayloadLimit.write(destination, PayloadLimit.bytes(false), false);
            keyBytes = deriveKey(password, salt, PBKDF2_ITERATIONS, KEY_BITS);
            return new ChunkedGcm(new SecretKeySpec(keyBytes, "AES"), iv, header).writer(destination);
        } catch (GeneralSecurityException | org.json.JSONException | RuntimeException e) {
            throw new IOException("Unable to initialize archive encryption", e);
        } finally {
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(iv, (byte) 0);
            if (keyBytes != null) Arrays.fill(keyBytes, (byte) 0);
            if (header != null) Arrays.fill(header, (byte) 0);
        }
    }

    // Only write to a private stage. No caller may read it before this returns successfully.
    static boolean stagePayload(InputStream source, OutputStream stage, char[] password) throws IOException {
        DataInputStream input = new DataInputStream(source);
        int version = readVersion(input);
        byte[] header = readHeader(input);
        try {
            JSONObject json = parseHeader(header, version);
            if (!isEncrypted(json)) {
                copyPayload(input, stage, null, PayloadLimit.bytes(false), false);
                return false;
            }
            JSONObject kdf = json.getJSONObject("kdf");
            JSONObject cipherJson = json.getJSONObject("cipher");
            if (version == CHUNKED_VERSION && cipherJson.getInt("chunkBytes") != ChunkedGcm.CHUNK_BYTES)
                throw new IOException("unsupported archive chunk size");
            if (!"PBKDF2WithHmacSHA256".equals(kdf.getString("algorithm"))
                    || !"AES/GCM/NoPadding".equals(cipherJson.getString("algorithm"))
                    || kdf.getInt("keyBits") != KEY_BITS
                    || cipherJson.getInt("tagBits") != TAG_BITS) {
                throw new IOException("unsupported archive encryption");
            }
            int iterations = kdf.getInt("iterations");
            if (iterations < 1 || iterations > MAX_ITERATIONS)
                throw new IOException("unsupported archive work factor");
            byte[] salt = Base64.decode(kdf.getString("salt"), Base64.DEFAULT);
            byte[] iv = Base64.decode(cipherJson.getString("iv"), Base64.DEFAULT);
            if (salt.length < 8 || salt.length > 256 || iv.length != IV_BYTES)
                throw new IOException("invalid archive encryption parameters");
            byte[] keyBytes = deriveKey(password, salt, iterations, KEY_BITS);
            try {
                SecretKeySpec key = new SecretKeySpec(keyBytes, "AES");
                if (version == CHUNKED_VERSION) {
                    new ChunkedGcm(key, iv, header).read(input, stage);
                    return true;
                }
                GCMParameterSpec gcm = new GCMParameterSpec(TAG_BITS, iv);
                Cipher cipher;
                boolean streaming;
                try {
                    // The platform BC implementation emits blocks during update. Some older
                    // Android versions block explicit use of this transformation from BC.
                    cipher = Cipher.getInstance("AES/GCM/NoPadding", "BC");
                    cipher.init(Cipher.DECRYPT_MODE, key, gcm);
                    streaming = true;
                } catch (GeneralSecurityException unavailable) {
                    cipher = Cipher.getInstance("AES/GCM/NoPadding");
                    cipher.init(Cipher.DECRYPT_MODE, key, gcm);
                    streaming = false;
                }
                cipher.updateAAD(header);
                long limit = streaming ? PayloadLimit.MAX_ENCRYPTED_BYTES : PayloadLimit.bytes(true);
                copyPayload(input, stage, cipher, limit + TAG_BITS / 8, streaming);
                return true;
            } finally {
                Arrays.fill(salt, (byte) 0);
                Arrays.fill(iv, (byte) 0);
                Arrays.fill(keyBytes, (byte) 0);
            }
        } catch (GeneralSecurityException | org.json.JSONException | RuntimeException e) {
            throw new IOException("Unable to open archive", e);
        } finally {
            Arrays.fill(header, (byte) 0);
        }
    }

    private static void copyPayload(InputStream source, OutputStream stage, Cipher cipher,
            long limit, boolean streaming) throws IOException, GeneralSecurityException {
        InputStream bounded = PayloadLimit.read(source, limit, cipher != null, cipher != null && !streaming);
        byte[] input = new byte[32 * 1024];
        int pending = 0;
        try {
            int count;
            while ((count = bounded.read(input)) != -1) {
                if (cipher == null) {
                    stage.write(input, 0, count);
                    continue;
                }
                byte[] output = cipher.update(input, 0, count);
                int emitted = writeAndClear(stage, output);
                // Streaming GCM may hold the tag and at most one partial AES block.
                // Fail early if a device's provider buffers instead of streaming.
                if (streaming) {
                    pending += count - emitted;
                    if (pending < 0 || pending >= TAG_BITS / 8 + 16)
                        throw new IOException("archive cipher did not stream");
                }
            }
            if (cipher != null) writeAndClear(stage, cipher.doFinal());
        } finally {
            Arrays.fill(input, (byte) 0);
        }
    }

    private static int writeAndClear(OutputStream stage, byte[] output) throws IOException {
        if (output == null) return 0;
        try {
            stage.write(output);
            return output.length;
        } finally {
            Arrays.fill(output, (byte) 0);
        }
    }

    /** Reads only the bounded container header so the UI can avoid asking for a password on plaintext archives. */
    public static boolean requiresPassword(InputStream source) throws IOException {
        if (source == null) throw new IllegalArgumentException();
        DataInputStream input = new DataInputStream(source);
        int version = readVersion(input);
        byte[] header = readHeader(input);
        try {
            return isEncrypted(parseHeader(header, version));
        } catch (org.json.JSONException | RuntimeException e) {
            throw new IOException("invalid archive header", e);
        } finally {
            Arrays.fill(header, (byte) 0);
        }
    }

    private static int readVersion(DataInputStream input) throws IOException {
        byte[] magic = new byte[MAGIC.length];
        input.readFully(magic);
        int version = input.readUnsignedByte();
        if (version == FORMAT_VERSION && Arrays.equals(MAGIC, magic)) return version;
        if (version == CHUNKED_VERSION && Arrays.equals(CHUNKED_MAGIC, magic)) return version;
        throw new IOException("unsupported archive version");
    }

    private static byte[] readHeader(DataInputStream input) throws IOException {
        int length = input.readInt();
        if (length < 2 || length > MAX_HEADER_BYTES) throw new IOException("invalid archive header");
        byte[] header = new byte[length];
        input.readFully(header);
        return header;
    }

    private static JSONObject parseHeader(byte[] header, int version) throws IOException, org.json.JSONException {
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(header)).toString();
        new HeaderSyntax(text).validate();
        JSONObject json = new JSONObject(text);
        if (!"LSMBK".equals(json.optString("format")) || json.optInt("version", -1) != version
                || (version == CHUNKED_VERSION && !"password".equals(json.optString("encryption"))))
            throw new IOException("unsupported archive format");
        return json;
    }

    // Android's recursive JSONTokener accepts comments, single quotes and other extensions.
    // Validate the entire grammar first so those cannot hide nesting from the depth check.
    private static final class HeaderSyntax {
        private static final Pattern SCALAR = Pattern.compile(
                "true|false|null|-?(?:0|[1-9][0-9]*+)(?:\\.[0-9]++)?(?:[eE][+-]?[0-9]++)?");
        private final String text;
        private final Matcher scalar;
        private int pos;

        HeaderSyntax(String text) {
            this.text = text;
            scalar = SCALAR.matcher(text);
        }

        void validate() throws IOException {
            whitespace();
            require('{');
            container(true, 1);
            whitespace();
            if (pos != text.length()) throw invalid();
        }

        private void container(boolean object, int depth) throws IOException {
            if (depth > MAX_HEADER_DEPTH) throw invalid();
            char end = object ? '}' : ']';
            whitespace();
            if (take(end)) return;
            do {
                whitespace();
                if (object) {
                    require('"');
                    stringBody();
                    whitespace();
                    require(':');
                    whitespace();
                }
                if (take('{')) container(true, depth + 1);
                else if (take('[')) container(false, depth + 1);
                else if (take('"')) stringBody();
                else {
                    if (!scalar.region(pos, text.length()).lookingAt()) throw invalid();
                    pos = scalar.end();
                }
                whitespace();
            } while (take(','));
            require(end);
        }

        private void stringBody() throws IOException {
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') return;
                if (c < 0x20) throw invalid();
                if (c != '\\') continue;
                if (take('u')) {
                    for (int i = 0; i < 4; i++) {
                        if (pos == text.length() || "0123456789abcdefABCDEF".indexOf(text.charAt(pos++)) < 0)
                            throw invalid();
                    }
                } else if (pos == text.length() || "\"\\/bfnrt".indexOf(text.charAt(pos++)) < 0) {
                    throw invalid();
                }
            }
            throw invalid();
        }

        private void whitespace() {
            while (pos < text.length() && " \t\r\n".indexOf(text.charAt(pos)) >= 0) pos++;
        }

        private boolean take(char c) {
            if (pos == text.length() || text.charAt(pos) != c) return false;
            pos++;
            return true;
        }

        private void require(char c) throws IOException {
            if (!take(c)) throw invalid();
        }

        private static IOException invalid() { return new IOException("invalid archive header"); }
    }

    private static boolean isEncrypted(JSONObject header) throws IOException {
        String encryption = header.optString("encryption", "password");
        if ("password".equals(encryption)) return true;
        if ("none".equals(encryption)) return false;
        throw new IOException("unsupported archive encryption");
    }

    public static final class PayloadTooLargeException extends IOException {
        public final boolean encrypted;
        public final boolean heapLimited;

        PayloadTooLargeException(boolean encrypted) {
            this(encrypted, false);
        }

        PayloadTooLargeException(boolean encrypted, boolean heapLimited) {
            super("archive payload exceeds the size limit");
            this.encrypted = encrypted;
            this.heapLimited = heapLimited;
        }
    }

    // Kept package-visible for fast, dependency-free format tests.
    static byte[] encryptForTest(byte[] plaintext, char[] password) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        // Test archives do not need application metadata; this path only exercises the format.
        try {
            byte[] salt = new byte[SALT_BYTES];
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(salt);
            RANDOM.nextBytes(iv);
            byte[] header = ("{\"format\":\"LSMBK\",\"version\":" + FORMAT_VERSION + ",\"kdf\":{" +
                    "\"algorithm\":\"PBKDF2WithHmacSHA256\",\"iterations\":" +
                    PBKDF2_ITERATIONS + ",\"salt\":\"" + Base64.encodeToString(salt, Base64.NO_WRAP) +
                    "\",\"keyBits\":256},\"cipher\":{" +
                    "\"algorithm\":\"AES/GCM/NoPadding\",\"iv\":\"" +
                    Base64.encodeToString(iv, Base64.NO_WRAP) + "\",\"tagBits\":128}}")
                    .getBytes(StandardCharsets.UTF_8);
            byte[] key = deriveKey(password, salt, PBKDF2_ITERATIONS, KEY_BITS);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(header);
            output.write(MAGIC); output.write(FORMAT_VERSION); writeInt(output, header.length); output.write(header);
            CipherOutputStream encrypted = new CipherOutputStream(output, cipher);
            encrypted.write(plaintext); encrypted.close();
            Arrays.fill(key, (byte) 0); Arrays.fill(salt, (byte) 0); Arrays.fill(iv, (byte) 0);
            return output.toByteArray();
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    static byte[] decryptForTest(byte[] archive, char[] password) throws IOException {
        ByteArrayOutputStream plaintext = new ByteArrayOutputStream();
        stagePayload(new ByteArrayInputStream(archive), plaintext, password);
        return plaintext.toByteArray();
    }

    private static byte[] deriveKey(char[] password, byte[] salt, int iterations, int bits)
            throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, bits);
        try {
            SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            SecretKey key = factory.generateSecret(spec);
            return key.getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private static void writeInt(OutputStream output, int value) throws IOException {
        output.write((value >>> 24) & 0xff); output.write((value >>> 16) & 0xff);
        output.write((value >>> 8) & 0xff); output.write(value & 0xff);
    }

    private static String appVersion(Context context) {
        if (context == null) return "unknown";
        try { return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName; }
        catch (Exception ignored) { return "unknown"; }
    }

    private static int appVersionCode(Context context) {
        if (context == null) return 0;
        try {
            android.content.pm.PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.applicationInfo != null ? (int) (android.os.Build.VERSION.SDK_INT >= 28
                    ? info.getLongVersionCode() : info.versionCode) : 0;
        } catch (Exception ignored) { return 0; }
    }
}
