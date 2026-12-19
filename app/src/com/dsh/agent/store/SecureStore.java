package com.dsh.agent.store;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Log;

import java.nio.charset.Charset;
import java.security.Key;
import java.security.KeyStore;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 加密键值存储：AES-256/GCM + AndroidKeyStore，密钥不落盘（明文永不写入磁盘）。
 *
 * 存储格式（SharedPreferences "secure" 中的每个值）：
 *   base64(iv) + ":" + base64(ciphertext)
 *
 * 降级：设备不支持 AndroidKeyStore（API &lt; 23）或 Keystore 初始化/加解密异常时，
 * 退化为明文，写入时加前缀 "plain:"，并用 {@link Log#e} 记录告警。get() 能读回降级值，
 * 不会因为加密失败而崩溃。
 *
 * 线程安全：所有公开方法 synchronized。
 */
public final class SecureStore {

    private static final String TAG = "SecureStore";

    /** SharedPreferences 文件名。 */
    private static final String PREFS = "secure";
    /** 主密钥别名（无用户认证）。 */
    private static final String ALIAS = "dsh_agent_master";
    /** AndroidKeyStore 实例名。 */
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    /** 加密变换。 */
    private static final String TRANSFORM = "AES/GCM/NoPadding";
    /** 明文降级前缀。 */
    private static final String PLAIN_PREFIX = "plain:";
    /** iv 与密文的分隔符。 */
    private static final String SEP = ":";
    /** GCM tag 位数。 */
    private static final int GCM_TAG_BITS = 128;
    /** 字符集（API 8 无 StandardCharsets 常量，用名称取）。 */
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 缓存的主密钥（volatile：读写在 synchronized 内，仍防止重排序带来的空读）。 */
    private static volatile SecretKey sMaster;
    /** Keystore 已确认不可用（本进程内不再重试）。 */
    private static volatile boolean sUnsupported = false;

    private SecureStore() {}

    // ------------------------------------------------------------------ 公开 API

    /** 写入一个键值（value 为 null 等同 remove）。 */
    public static synchronized void put(String k, String v) {
        if (k == null || k.length() == 0) return;
        SharedPreferences p = prefs();
        if (p == null) {
            warn("put(" + k + ") 跳过：Context 尚未就绪", null);
            return;
        }
        if (v == null) {
            remove(k);
            return;
        }
        String stored;
        String enc = encrypt(v);
        if (enc != null) {
            stored = enc;
        } else {
            stored = PLAIN_PREFIX + v;
            warn("put(" + k + ") 已降级为明文存储（AndroidKeyStore 不可用或加密失败）", null);
        }
        boolean ok;
        try {
            ok = p.edit().putString(k, stored).commit();
        } catch (Throwable t) {
            warn("put(" + k + ") 写入失败", t);
            return;
        }
        if (!ok) warn("put(" + k + ") commit 返回 false", null);
    }

    /** 读取一个键值，缺失或解密失败返回 def。 */
    public static synchronized String get(String k, String def) {
        if (k == null || k.length() == 0) return def;
        SharedPreferences p = prefs();
        if (p == null) {
            warn("get(" + k + ") 跳过：Context 尚未就绪", null);
            return def;
        }
        String stored;
        try {
            stored = p.getString(k, null);
        } catch (Throwable t) {
            warn("get(" + k + ") 读取失败", t);
            return def;
        }
        if (stored == null) return def;
        if (stored.startsWith(PLAIN_PREFIX)) {
            // 降级写入的值，原样返回（不影响读取）
            return stored.substring(PLAIN_PREFIX.length());
        }
        String v = decrypt(stored);
        if (v == null) {
            warn("get(" + k + ") 解密失败，返回默认值", null);
            return def;
        }
        return v;
    }

    /** 删除一个键。 */
    public static synchronized void remove(String k) {
        if (k == null || k.length() == 0) return;
        SharedPreferences p = prefs();
        if (p == null) {
            warn("remove(" + k + ") 跳过：Context 尚未就绪", null);
            return;
        }
        try {
            p.edit().remove(k).commit();
        } catch (Throwable t) {
            warn("remove(" + k + ") 失败", t);
        }
    }

    /** 当前所有键（返回快照副本，可安全遍历）。 */
    public static synchronized Set<String> keys() {
        Set<String> out = new LinkedHashSet<String>();
        SharedPreferences p = prefs();
        if (p == null) return out;
        try {
            Set<String> all = p.getAll().keySet();
            if (all != null) {
                for (Iterator<String> it = all.iterator(); it.hasNext(); ) {
                    String s = it.next();
                    if (s != null) out.add(s);
                }
            }
        } catch (Throwable t) {
            warn("keys() 读取失败", t);
        }
        return out;
    }

    /**
     * 清空所有条目并删除 AndroidKeyStore 里的主密钥（用于「清除所有密钥」）。
     * 删除后已存在的密文不可再解密（这正是擦除的意义）。
     */
    public static synchronized void wipe() {
        SharedPreferences p = prefs();
        if (p != null) {
            try {
                p.edit().clear().commit();
            } catch (Throwable t) {
                warn("wipe() 清空 SharedPreferences 失败", t);
            }
        } else {
            warn("wipe() 没有 Context，仅删除密钥", null);
        }
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
                ks.load(null);
                if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS);
            }
        } catch (Throwable t) {
            warn("wipe() 删除主密钥失败", t);
        }
        // 允许下次重新生成密钥
        sMaster = null;
        sUnsupported = false;
    }

    // ------------------------------------------------------------------ 内部实现

    private static SharedPreferences prefs() {
        Context c = null;
        try {
            c = App.ctx();
        } catch (Throwable t) {
            warn("App.ctx() 失败", t);
        }
        if (c == null) return null;
        try {
            return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            warn("getSharedPreferences(" + PREFS + ") 失败", t);
            return null;
        }
    }

    /**
     * 取（或创建）AES-256/GCM 主密钥。不可用时返回 null 表示需要调用方降级。
     */
    private static SecretKey masterKey() {
        if (sMaster != null) return sMaster;
        if (sUnsupported) return null;
        if (Build.VERSION.SDK_INT < 23) {
            sUnsupported = true;
            warn("AndroidKeyStore 不可用（API " + Build.VERSION.SDK_INT + " < 23），降级为明文存储", null);
            return null;
        }
        try {
            KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
            ks.load(null);
            if (ks.containsAlias(ALIAS)) {
                try {
                    Key k = ks.getKey(ALIAS, null);
                    if (k instanceof SecretKey) {
                        sMaster = (SecretKey) k;
                        return sMaster;
                    }
                    warn("别名 " + ALIAS + " 不是 SecretKey，重新生成", null);
                    ks.deleteEntry(ALIAS);
                } catch (Throwable t) {
                    // 旧密钥损坏/被系统清除：删掉重建
                    warn("读取已有主密钥失败，重新生成", t);
                    try {
                        ks.deleteEntry(ALIAS);
                    } catch (Throwable ignored) {}
                }
            }
            sMaster = genKey();
            return sMaster;
        } catch (Throwable t) {
            sUnsupported = true;
            warn("AndroidKeyStore 初始化失败，降级为明文存储", t);
            return null;
        }
    }

    /**
     * 生成 AES-256/GCM 主密钥。单独放在 API 23+ 守护类里：
     * KeyGenParameterSpec 等类在 API &lt; 23 不存在，隔离后旧系统不会在校验阶段失败。
     */
    private static SecretKey genKey() throws Exception {
        return Api23.generate(ALIAS);
    }

    /** API 23+ 专用（AndroidKeyStore + KeyGenParameterSpec）。 */
    private static final class Api23 {
        static SecretKey generate(String alias) throws Exception {
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
            kg.init(new KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setUserAuthenticationRequired(false)
                    .setRandomizedEncryptionRequired(true)
                    .build());
            return kg.generateKey();
        }
    }

    /** 加密，失败返回 null（调用方降级）。 */
    private static String encrypt(String plain) {
        if (plain == null) return null;
        SecretKey key = masterKey();
        if (key == null) return null;
        try {
            Cipher c = Cipher.getInstance(TRANSFORM);
            c.init(Cipher.ENCRYPT_MODE, key);   // AndroidKeyStore 自动生成随机 IV
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(plain.getBytes(UTF8));
            if (iv == null || iv.length == 0 || ct == null) {
                warn("加密结果为空", null);
                return null;
            }
            return Base64.encodeToString(iv, Base64.NO_WRAP)
                    + SEP
                    + Base64.encodeToString(ct, Base64.NO_WRAP);
        } catch (Throwable t) {
            warn("加密失败", t);
            return null;
        }
    }

    /** 解密 base64(iv):base64(ciphertext)，失败返回 null。 */
    private static String decrypt(String stored) {
        if (stored == null) return null;
        if (stored.startsWith(PLAIN_PREFIX)) return stored.substring(PLAIN_PREFIX.length());
        SecretKey key = masterKey();
        if (key == null) return null;
        int at = stored.indexOf(SEP);
        if (at <= 0 || at >= stored.length() - 1) {
            warn("密文格式非法（缺少分隔符）", null);
            return null;
        }
        try {
            byte[] iv = Base64.decode(stored.substring(0, at), Base64.NO_WRAP);
            byte[] ct = Base64.decode(stored.substring(at + 1), Base64.NO_WRAP);
            if (iv == null || ct == null) return null;
            Cipher c = Cipher.getInstance(TRANSFORM);
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] pt = c.doFinal(ct);
            if (pt == null) return null;
            return new String(pt, UTF8);
        } catch (Throwable t) {
            warn("解密失败", t);
            return null;
        }
    }

    /** 告警：降级/异常一律 warn，且自身绝不抛出（保证不崩溃）。 */
    private static void warn(String msg, Throwable t) {
        try {
            Log.e(TAG, msg, t);
        } catch (Throwable ignored) {
            // 日志系统尚未就绪也不能影响存取
        }
    }
}
