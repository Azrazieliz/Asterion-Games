package com.asterion.control;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

public final class NativeControlKernel {
    static {
        // The Linux test build of the same kernel is CPU-only. Android
        // always loads the packaged accelerator before resolving Control.
        if ("Dalvik".equals(System.getProperty("java.vm.name"))) {
            System.loadLibrary("asterion_accel");
        }
        System.loadLibrary("control_intelligence");
    }

    private NativeControlKernel() {}
    public static native String invoke(String request);
    private static native String invokeAuthenticatedContinuation(String request);
    private static final String KEY = "games.plan.v1";

    private static SecretKey secret() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY)) return (SecretKey)ks.getKey(KEY, null);
        KeyGenerator generator = KeyGenerator.getInstance("AES","AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY,KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build());
        return generator.generateKey();
    }

    /** Only the native search can produce authenticated checkpoints. No supplied state or file paths. */
    public static synchronized JSONObject plan(Context c, JSONObject task, long memory) throws Exception {
        boolean learn=task.has("observations");
        String operation=learn ? "cognition.plan.learn" : "cognition.plan.search";
        JSONObject initial = learn ? new JSONObject().put("operation",operation)
            .put("observations",task.getJSONArray("observations")).put("validation",task.getJSONArray("validation"))
            : new JSONObject().put("operation",operation)
            .put("initial",task.getJSONArray("initial")).put("goal",task.getJSONArray("goal"))
            .put("operators",task.getJSONArray("operators"));
        String input = "b15c7809e876ffa62273e59327c7d85066989dcc/"+initial;
        byte[] aad = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder id = new StringBuilder();
        for(byte b:aad) id.append(String.format(java.util.Locale.ROOT,"%02x",b & 255));
        AtomicFile file = new AtomicFile(new File(c.getNoBackupFilesDir(), "plan-"+id));
        SecretKey key = secret();
        JSONObject request = initial;
        boolean restored = false;
        if(file.getBaseFile().exists()) {
            byte[] data = file.readFully();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(128,data,0,12));
            cipher.updateAAD(aad);
            JSONObject checkpoint = new JSONObject(new String(cipher.doFinal(data,12,data.length-12), StandardCharsets.UTF_8));
            request = new JSONObject().put("operation",operation).put("checkpoint",checkpoint);
            restored = true;
        }
        request.put("memoryBytes",memory).put("workGrant",2048);
        JSONObject envelope = new JSONObject(restored ? invokeAuthenticatedContinuation(request.toString()) : invoke(request.toString()));
        if(!envelope.getBoolean("ok")) throw new IllegalStateException(envelope.getString("error"));
        JSONObject result = envelope.getJSONObject("result");
        Object checkpoint = result.remove("checkpoint");
        result.remove("parallelism");
        if("suspended".equals(result.getString("state")) && checkpoint instanceof JSONObject) {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,key);
            cipher.updateAAD(aad);
            byte[] bytes = cipher.doFinal(checkpoint.toString().getBytes(StandardCharsets.UTF_8));
            FileOutputStream out = file.startWrite();
            try {
                out.write(cipher.getIV());
                out.write(bytes);
                file.finishWrite(out);
            } catch(Exception failure) {
                file.failWrite(out);
                throw failure;
            }
        } else file.delete();
        return result;
    }
}
