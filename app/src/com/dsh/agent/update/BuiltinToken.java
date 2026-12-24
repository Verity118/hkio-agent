package com.dsh.agent.update;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;

import com.dsh.agent.core.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 安装包内置的 GitHub 令牌（仅用于连接码空间，最小权限）。
 *
 * <p>令牌在构建期由 {@code tools/SealToken.java} 用「签名证书 SHA-256 + 固定字符串」派生出的
 * AES-256-GCM 密钥加密，密文作为 asset {@code builtin_token.bin} 打进 APK；仓库和源码里只有
 * 密文，没有明文。运行时由 App 读取自己 APK 的签名证书重新推导密钥并解密，再用自己的私有目录
 * 保存（AndroidKeyStore 加密的 SecureStore {@link #CACHE_KEY}）供下次直接使用。</p>
 *
 * <p>注意：令牌随 APK 分发，解密代码也在 APK 里，因此这只是「不明文可见、不能直接搜到」，
 * 不能防住专门逆向的人。内置令牌必须只授予最小权限（codespace），且不要写进日志或界面。</p>
 */
public final class BuiltinToken {

    private static final String TAG = "BuiltinToken";

    /** APK assets 里的密文文件（构建期生成；没有内置令牌的构建里不存在）。 */
    private static final String ASSET = "builtin_token.bin";
    /** SecureStore 里缓存解密后令牌的键（应用私有，AndroidKeyStore 加密）。 */
    private static final String CACHE_KEY = "builtin.gh_token.v1";

    private static final byte[] MAGIC = { 'H', 'K', 'I', 'O', '1' };
    private static final String PEPPER_SUFFIX = "|hkio-agent-builtin-gh-v1";
    private static final String AAD = "hkio-agent-builtin-token-v1";
    private static final int ITERATIONS = 120000;
    private static final int SALT_LEN = 16;
    private static final int IV_LEN = 12;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static final Object LOCK = new Object();
    private static volatile String cached;
    private static volatile boolean tried;

    private BuiltinToken() {}

    /**
     * 取内置令牌（永不显示、永不写日志）。没有内置令牌、证书不匹配或解密失败时返回 null。
     * 可以在后台线程反复调用；结果在内存与 SecureStore 里缓存。
     */
    public static String get(Context ctx) {
        if (cached != null) return cached;
        synchronized (LOCK) {
            if (cached != null) return cached;
            if (tried) return null;
            tried = true;
            if (ctx == null) return null;
            // 1) 优先从 APK 里的密文解出来（这样升级后换了令牌也会立刻生效）
            boolean hasAsset = false;
            try {
                hasAsset = assetExists(ctx);
                String token = decryptFromAsset(ctx);
                if (token != null) {
                    cached = token;
                    try {
                        com.dsh.agent.store.SecureStore.put(CACHE_KEY, token);
                    } catch (Throwable ignored) {}
                    Log.d(TAG, "内置令牌已从安装包解密");
                    return token;
                }
            } catch (Throwable t) {
                Log.d(TAG, "内置令牌不可用: " + t.getClass().getSimpleName());
            }
            if (hasAsset) {
                // 有密文但解不开（例如换了签名证书）：不要拿旧缓存里的令牌顶上。
                return null;
            }
            // 2) 这个安装包没有内置令牌密文时，才看应用私有的缓存
            try {
                String hit = com.dsh.agent.store.SecureStore.get(CACHE_KEY, "");
                if (hit != null && isToken(hit.trim())) {
                    cached = hit.trim();
                    return cached;
                }
            } catch (Throwable ignored) {}
            return null;
        }
    }

    /** 是否有内置令牌（会触发一次解密尝试）。 */
    public static boolean available(Context ctx) {
        return get(ctx) != null;
    }

    // ------------------------------------------------------------------ 解密

    private static boolean assetExists(Context ctx) {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(ASSET);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
        }
    }

    private static String decryptFromAsset(Context ctx) throws Exception {
        byte[] all;
        InputStream in = null;
        try {
            in = ctx.getAssets().open(ASSET);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            all = out.toByteArray();
        } catch (Throwable t) {
            return null; // 没有 asset：这个构建没有内置令牌
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
        }
        if (all.length < MAGIC.length + SALT_LEN + IV_LEN + 16) return null;
        for (int i = 0; i < MAGIC.length; i++) {
            if (all[i] != MAGIC[i]) return null;
        }
        int off = MAGIC.length;
        byte[] salt = Arrays.copyOfRange(all, off, off + SALT_LEN);
        off += SALT_LEN;
        byte[] iv = Arrays.copyOfRange(all, off, off + IV_LEN);
        off += IV_LEN;
        byte[] ct = Arrays.copyOfRange(all, off, all.length);

        String certSha = signerSha256(ctx);
        if (certSha == null) return null;
        byte[] keyBytes = deriveKey(certSha, salt);
        SecretKeySpec key = new SecretKeySpec(keyBytes, "AES");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        cipher.updateAAD(AAD.getBytes(UTF8));
        byte[] pt = cipher.doFinal(ct);
        Arrays.fill(keyBytes, (byte) 0);
        String token = new String(pt, UTF8).trim();
        Arrays.fill(pt, (byte) 0);
        return isToken(token) ? token : null;
    }

    private static byte[] deriveKey(String certShaHex, byte[] salt) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(
                (certShaHex + PEPPER_SUFFIX).toCharArray(), salt, ITERATIONS, 256);
        byte[] k = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).getEncoded();
        spec.clearPassword();
        return k;
    }

    /** 当前 APK 的签名证书 SHA-256（小写十六进制）。取不到返回 null。 */
    private static String signerSha256(Context ctx) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        String pkg = ctx.getPackageName();
        byte[] cert = null;
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
                SigningInfo si = pi.signingInfo;
                if (si != null) {
                    Signature[] sigs = si.getApkContentsSigners();
                    if (sigs != null && sigs.length > 0) cert = sigs[0].toByteArray();
                }
            } catch (Throwable ignored) {}
        }
        if (cert == null) {
            try {
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
                Signature[] sigs = pi.signatures;
                if (sigs != null && sigs.length > 0) cert = sigs[0].toByteArray();
            } catch (Throwable ignored) {}
        }
        if (cert == null) return null;
        byte[] md = MessageDigest.getInstance("SHA-256").digest(cert);
        StringBuilder sb = new StringBuilder(md.length * 2);
        for (int i = 0; i < md.length; i++) {
            int v = md[i] & 0xff;
            if (v < 16) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    /** 只接受 GitHub 令牌的形状，避免把错误数据当令牌用。 */
    private static boolean isToken(String token) {
        if (token == null) return false;
        int len = token.length();
        if (len < 30 || len > 120) return false;
        return token.matches("(gh[pousr]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,})");
    }
}
