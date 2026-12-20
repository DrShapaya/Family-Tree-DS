package ru.drshapaya.androidft2;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Keeps OAuth and invitation secrets encrypted by a non-exportable Android
 * Keystore key. Repository names and sync status are stored separately.
 */
@SuppressLint("ApplySharedPref") // Secrets must be durable before the next sync/session starts.
final class OnlineSecrets {
    private static final String KEY_ALIAS = "androidft-online-secrets-v1";
    private static final String PREFS = "androidft-online-secret-values";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private final SharedPreferences preferences;
    private final java.util.Set<String> temporarilyUnavailable = new java.util.HashSet<>();

    OnlineSecrets(Context context) {
        preferences = context.getApplicationContext()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    synchronized void put(String name, String value) {
        if (name == null || name.isEmpty()) return;
        if (value == null || value.isEmpty()) {
            preferences.edit().remove(name).commit();
            return;
        }
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key(true));
            byte[] encrypted = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            String encoded = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP)
                + "."
                + Base64.encodeToString(encrypted, Base64.NO_WRAP);
            if (!preferences.edit().putString(name, encoded).commit()) {
                throw new IllegalStateException("Не удалось сохранить защищённые данные");
            }
            temporarilyUnavailable.remove(name);
        } catch (Exception error) {
            DiagnosticsLogger.handled(null, "online.secret.write", error);
            throw new IllegalStateException("Не удалось защитить данные входа", error);
        }
    }

    synchronized String get(String name) {
        String encoded = preferences.getString(name, "");
        if (encoded == null || encoded.isEmpty()) return "";
        try {
            String[] parts = encoded.split("\\.", 2);
            if (parts.length != 2) return "";
            byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            byte[] encrypted = Base64.decode(parts[1], Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            SecretKey existing = key(false);
            if (existing == null) {
                temporarilyUnavailable.add(name);
                return "";
            }
            cipher.init(Cipher.DECRYPT_MODE, existing, new GCMParameterSpec(128, iv));
            String value = new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
            temporarilyUnavailable.remove(name);
            return value;
        } catch (Exception error) {
            // A temporarily unavailable Keystore must not erase the ciphertext.
            if (error instanceof javax.crypto.AEADBadTagException
                || error instanceof android.security.keystore.KeyPermanentlyInvalidatedException) {
                preferences.edit().remove(name).commit();
                temporarilyUnavailable.remove(name);
            } else temporarilyUnavailable.add(name);
            return "";
        }
    }

    synchronized void remove(String name) {
        preferences.edit().remove(name).commit();
        temporarilyUnavailable.remove(name);
    }

    synchronized boolean temporarilyUnavailable(String name) { return temporarilyUnavailable.contains(name); }

    private SecretKey key(boolean create) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        java.security.Key existing = keyStore.getKey(KEY_ALIAS, null);
        if (existing instanceof SecretKey) return (SecretKey) existing;
        if (!create) return null;

        KeyGenerator generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build());
        return generator.generateKey();
    }
}
