package io.github.memoriturus.morimail;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.Charset;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Multi-account vault: each password is encrypted with an Android Keystore AES key, never stored in plain text. */
public class SecureStore {
    private static final String PREF = "account";
    private static final String ALIAS = "morimail_key";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** Migrate v1 single-account data into the new structure. */
    private static void migrate(Context c) {
        SharedPreferences p = prefs(c);
        if (!p.contains("accounts") && p.contains("email") && p.contains("pw")) {
            try {
                JSONArray arr = new JSONArray();
                JSONObject o = new JSONObject();
                o.put("email", p.getString("email", ""));
                o.put("pw", p.getString("pw", ""));
                arr.put(o);
                p.edit().putString("accounts", arr.toString())
                        .putString("current", p.getString("email", ""))
                        .remove("email").remove("pw").apply();
            } catch (Exception ignored) { }
        }
    }

    private static JSONArray accounts(Context c) {
        migrate(c);
        try {
            String s = prefs(c).getString("accounts", "[]");
            return new JSONArray(s == null ? "[]" : s);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public static List<String> listEmails(Context c) {
        List<String> out = new ArrayList<String>();
        JSONArray arr = accounts(c);
        for (int i = 0; i < arr.length(); i++) {
            out.add(arr.optJSONObject(i) == null ? "" : arr.optJSONObject(i).optString("email", ""));
        }
        return out;
    }

    public static boolean hasAccount(Context c) {
        return accounts(c).length() > 0;
    }

    public static String getEmail(Context c) {
        String cur = prefs(c).getString("current", "");
        if (cur != null && cur.length() > 0) return cur;
        List<String> all = listEmails(c);
        return all.isEmpty() ? "" : all.get(0);
    }

    public static void setCurrent(Context c, String email) {
        prefs(c).edit().putString("current", email).apply();
    }

    public static void save(Context c, String email, String pw) throws Exception {
        addAccount(c, email, pw);
    }

    public static synchronized void addAccount(Context c, String email, String pw) throws Exception {
        JSONArray arr = accounts(c);
        String blob = encrypt(email, pw);
        boolean replaced = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && email.equals(o.optString("email"))) {
                o.put("pw", blob);
                replaced = true;
            }
        }
        if (!replaced) {
            JSONObject o = new JSONObject();
            o.put("email", email);
            o.put("pw", blob);
            arr.put(o);
        }
        prefs(c).edit().putString("accounts", arr.toString())
                .putString("current", email).apply();
    }

    public static synchronized void removeAccount(Context c, String email) {
        JSONArray arr = accounts(c);
        JSONArray next = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && !email.equals(o.optString("email"))) next.put(o);
        }
        SharedPreferences.Editor e = prefs(c).edit().putString("accounts", next.toString());
        if (email.equals(getEmail(c))) {
            e.putString("current", next.length() > 0 ? next.optJSONObject(0).optString("email", "") : "");
        }
        e.apply();
    }

    public static String getPassword(Context c) throws Exception {
        return getPassword(c, getEmail(c));
    }

    public static String getPassword(Context c, String email) throws Exception {
        JSONArray arr = accounts(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && email.equals(o.optString("email"))) {
                String stored = o.optString("pw", "");
                String plain = decrypt(email, stored);
                if (!stored.startsWith("v2:")) {
                    // After decrypting the old format, upgrade it to the versioned format
                    try {
                        o.put("pw", encrypt(email, plain));
                        prefs(c).edit().putString("accounts", arr.toString()).apply();
                    } catch (Exception ignored) { }
                }
                return plain;
            }
        }
        return "";
    }

    public static void clear(Context c) {
        prefs(c).edit().clear().apply();
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS);
        } catch (Exception ignored) { }
    }

    private static String encrypt(String email, String pw) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        // Bind the ciphertext to the account (AAD): another account cannot decrypt it
        cipher.updateAAD(email.getBytes(UTF8));
        byte[] ct = cipher.doFinal(pw.getBytes(UTF8));
        byte[] iv = cipher.getIV();
        byte[] blob = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, blob, 0, iv.length);
        System.arraycopy(ct, 0, blob, iv.length, ct.length);
        return "v2:" + Base64.encodeToString(blob, Base64.NO_WRAP);
    }

    private static String decrypt(String email, String stored) throws Exception {
        // New format carries a v2: prefix and requires AAD; only unprefixed legacy data may fall back to no AAD
        boolean v2 = stored != null && stored.startsWith("v2:");
        String b64 = v2 ? stored.substring(3) : stored;
        byte[] blob = Base64.decode(b64, Base64.NO_WRAP);
        if (blob == null || blob.length <= 12) throw new Exception("Saved password data is corrupted. Please log in again.");
        byte[] iv = new byte[12];
        System.arraycopy(blob, 0, iv, 0, 12);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
            cipher.updateAAD(email.getBytes(UTF8));
            return new String(cipher.doFinal(blob, 12, blob.length - 12), UTF8);
        } catch (Exception aadFail) {
            if (v2) throw aadFail;
            // v1 legacy data has no AAD; fall back once (getPassword upgrades it afterwards)
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(blob, 12, blob.length - 12), UTF8);
        }
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null)).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return kg.generateKey();
    }
}
