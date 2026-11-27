package app.andrey.companion;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** The Claude API key, encrypted with a key that never leaves the Android Keystore. */
final class Secret {
    private static final String ALIAS = "andrey_api_key";

    private Secret() {}

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) return ((KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null)).getSecretKey();
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return g.generateKey();
    }

    static void saveApiKey(Context c, String apiKey) {
        Prefs prefs = App.prefs(c);
        if (apiKey == null || apiKey.trim().isEmpty()) {
            prefs.edit().remove("api_key_ct").remove("api_key_iv").apply();
            return;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] ct = cipher.doFinal(apiKey.trim().getBytes(StandardCharsets.UTF_8));
            prefs.edit().putString("api_key_ct", Base64.encodeToString(ct, Base64.NO_WRAP))
                    .putString("api_key_iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP)).apply();
        } catch (Exception e) {
            throw new RuntimeException("Couldn't store the key securely: " + e.getMessage(), e);
        }
    }

    static String apiKey(Context c) {
        Prefs prefs = App.prefs(c);
        String ct = prefs.p.getString("api_key_ct", null), iv = prefs.p.getString("api_key_iv", null);
        if (ct == null || iv == null) return null;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
            return new String(cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    static boolean hasApiKey(Context c) {
        return App.prefs(c).p.contains("api_key_ct");
    }
}
