package io.kbrag.app.security;

import io.kbrag.common.api.ErrorCode;
import io.kbrag.common.exception.BizException;
import io.kbrag.domain.config.KbProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 加解密第三方系统凭据（对象存储密钥、站点密码）。
 *
 * <p>这些凭据要原样交给第三方，不能像登录口令那样只存摘要。未配置密钥时按明文存取，与升级前一致；配置后
 * 新写入的一律加密，读到没有前缀的历史明文则原样返回，因此可以随时开启。
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Component
public class CredentialCipher {

    /** 密文前缀，带版本号以便将来更换算法。 */
    public static final String PREFIX = "enc:v1:";

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String KEY_ALGORITHM = "AES";
    private static final int KEY_LENGTH_BYTES = 32;
    private static final int IV_LENGTH_BYTES = 12;
    private static final int TAG_LENGTH_BITS = 128;

    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    public CredentialCipher(KbProperties properties) {
        this.key = parseKey(properties.getSecurity().getCredentialEncryptionKey());
        log.info("credential encryption configured, enabled={}", isEnabled());
    }

    /**
     * 是否配置了密钥。
     *
     * @return 已配置返回 {@code true}
     */
    public boolean isEnabled() {
        return key != null;
    }

    /**
     * 加密一份凭据；未配置密钥时原样返回。
     *
     * @param plaintext 凭据明文
     * @return 可入库的值
     */
    public String encrypt(String plaintext) {
        if (!isEnabled()) {
            return plaintext;
        }
        byte[] iv = new byte[IV_LENGTH_BYTES];
        random.nextBytes(iv);
        try {
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, iv)
                    .doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return PREFIX + Base64.getEncoder().encodeToString(
                    ByteBuffer.allocate(iv.length + encrypted.length).put(iv).put(encrypted).array());
        } catch (GeneralSecurityException e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "credential encryption failed", e);
        }
    }

    /**
     * 解密一份入库的凭据；历史明文原样返回。
     *
     * @param stored 库中的值
     * @return 凭据明文
     */
    public String decrypt(String stored) {
        if (stored == null || !stored.startsWith(PREFIX)) {
            return stored;
        }
        if (!isEnabled()) {
            throw new BizException(ErrorCode.INTERNAL_ERROR,
                    "凭据已加密，但未配置 KB_CREDENTIAL_ENCRYPTION_KEY，无法读取");
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(Base64.getDecoder().decode(stored.substring(PREFIX.length())));
            byte[] iv = new byte[IV_LENGTH_BYTES];
            buffer.get(iv);
            byte[] encrypted = new byte[buffer.remaining()];
            buffer.get(encrypted);
            return new String(cipher(Cipher.DECRYPT_MODE, iv).doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR,
                    "凭据解密失败，请确认 KB_CREDENTIAL_ENCRYPTION_KEY 与加密时一致", e);
        }
    }

    private Cipher cipher(int mode, byte[] iv) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(mode, key, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
        return cipher;
    }

    /** 密钥写错时让启动失败：等到同步任务运行时才发现，凭据可能已经用错误的密钥写进库里。 */
    private static SecretKeySpec parseKey(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return null;
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(encoded.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("KB_CREDENTIAL_ENCRYPTION_KEY must be base64", e);
        }
        if (raw.length != KEY_LENGTH_BYTES) {
            throw new IllegalStateException("KB_CREDENTIAL_ENCRYPTION_KEY must decode to "
                    + KEY_LENGTH_BYTES + " bytes, got " + raw.length);
        }
        return new SecretKeySpec(raw, KEY_ALGORITHM);
    }
}
