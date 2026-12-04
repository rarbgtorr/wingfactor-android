package net.wingfactor.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class SessionVault {
    private static final String KEY_ALIAS = "net.wingfactor.app.sessions.v1";
    private final SharedPreferences preferences;

    SessionVault(Context context) {
        preferences = context.getSharedPreferences("sessions", Context.MODE_PRIVATE);
    }

    synchronized String get(String name) {
        String value = preferences.getString(name, "");
        if (value.isEmpty()) return "";
        try {
            ByteBuffer buffer = ByteBuffer.wrap(Base64.decode(value, Base64.NO_WRAP));
            byte[] iv = new byte[12];
            buffer.get(iv);
            byte[] data = new byte[buffer.remaining()];
            buffer.get(data);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
        } catch (Exception expiredKey) {
            remove(name);
            return "";
        }
    }

    synchronized void put(String name, String value) throws GeneralSecurityException {
        if (value.isEmpty()) {
            remove(name);
            return;
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
        byte[] encrypted = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
        ByteBuffer data = ByteBuffer.allocate(cipher.getIV().length + encrypted.length);
        data.put(cipher.getIV()).put(encrypted);
        if (!preferences.edit().putString(name, Base64.encodeToString(data.array(), Base64.NO_WRAP)).commit()) {
            throw new GeneralSecurityException("Could not save the session");
        }
    }

    synchronized void remove(String name) {
        preferences.edit().remove(name).commit();
    }

    private SecretKey key() throws GeneralSecurityException {
        try {
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            SecretKey existing = (SecretKey) store.getKey(KEY_ALIAS, null);
            if (existing != null) return existing;
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build());
            return generator.generateKey();
        } catch (java.io.IOException error) {
            throw new GeneralSecurityException(error);
        }
    }
}
