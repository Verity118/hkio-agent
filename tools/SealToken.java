import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * 构建期工具：把一个 GitHub 令牌加密成可以放进 APK assets 的二进制文件。
 *
 * <p>密钥从「签名证书 SHA-256 + 固定盐字符串」经 PBKDF2 派生，所以只有用同一张证书签名的
 * App 才能在自己的进程里推导出同一把钥匙（运行时读取自己 APK 的签名证书）。换签名后旧密文
 * 无法解开。注意：这防的是明文直接可见和随手泄露，不是对抗逆向；内置令牌必须使用最小权限。</p>
 *
 * <p>格式：{@code "HKIO1" + 16 字节 salt + 12 字节 iv + AES-256-GCM 密文（含 16 字节 tag）}。
 * AAD 固定为 {@code hkio-agent-builtin-token-v1}。与 App 里的 BuiltinToken 保持一致。</p>
 *
 * 用法：SealToken &lt;tokenFile&gt; &lt;outFile&gt; &lt;certSha256Hex&gt;
 * 不打印令牌内容，只打印输出字节数。
 */
public final class SealToken {

    static final byte[] MAGIC = "HKIO1".getBytes(StandardCharsets.US_ASCII);
    static final String PEPPER_SUFFIX = "|hkio-agent-builtin-gh-v1";
    static final String AAD = "hkio-agent-builtin-token-v1";
    static final int ITERATIONS = 120000;
    static final int SALT_LEN = 16;
    static final int IV_LEN = 12;

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            System.err.println("用法: SealToken <tokenFile> <outFile> <certSha256Hex>");
            System.exit(2);
        }
        String token = new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8).trim();
        if (!isToken(token)) throw new IllegalArgumentException("令牌格式不合法");
        String certSha = args[2].trim().toLowerCase();
        if (!certSha.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("签名证书指纹不合法");

        byte[] salt = new byte[SALT_LEN];
        byte[] iv = new byte[IV_LEN];
        SecureRandom random = new SecureRandom();
        random.nextBytes(salt);
        random.nextBytes(iv);

        byte[] keyBytes = deriveKey(certSha, salt);
        SecretKeySpec key = new SecretKeySpec(keyBytes, "AES");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
        cipher.updateAAD(AAD.getBytes(StandardCharsets.US_ASCII));
        byte[] ct = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(MAGIC);
        out.write(salt);
        out.write(iv);
        out.write(ct);
        Files.write(Paths.get(args[1]), out.toByteArray());
        Arrays.fill(keyBytes, (byte) 0);
        System.out.println("   内置令牌：已加密封装（" + out.size() + " 字节）");
    }

    static boolean isToken(String token) {
        if (token == null) return false;
        int len = token.length();
        if (len < 30 || len > 120) return false;
        return token.matches("(gh[pousr]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,})");
    }

    static byte[] deriveKey(String certShaHex, byte[] salt) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(
                (certShaHex + PEPPER_SUFFIX).toCharArray(), salt, ITERATIONS, 256);
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
    }
}
