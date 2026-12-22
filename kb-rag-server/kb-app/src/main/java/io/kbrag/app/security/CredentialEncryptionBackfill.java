package io.kbrag.app.security;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import io.kbrag.common.api.ErrorCode;
import io.kbrag.domain.entity.ExtSource;
import io.kbrag.domain.entity.WebCredential;
import io.kbrag.domain.mapper.ExtSourceMapper;
import io.kbrag.domain.mapper.WebCredentialMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 配置密钥后，把库里的历史明文凭据补加密。
 *
 * <p>只靠下次编辑时加密的话，长期不动的凭据会一直以明文留在库和备份里，而操作员以为已经加密了。
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CredentialEncryptionBackfill {

    private final CredentialCipher cipher;
    private final ExtSourceMapper extSourceMapper;
    private final WebCredentialMapper webCredentialMapper;

    /** 启动完成后执行一次；失败不影响启动，明文仍可读取，下次启动会继续。 */
    @EventListener(ApplicationReadyEvent.class)
    public void run() {
        if (!cipher.isEnabled()) {
            return;
        }
        try {
            log.info("plaintext credentials encrypted, extSources={}, webCredentials={}",
                    encryptExtSources(), encryptWebCredentials());
        } catch (Exception e) {
            log.error("credential encryption backfill failed, errorCode={}", ErrorCode.INTERNAL_ERROR, e);
        }
    }

    /** 更新条件带上原值：补加密期间被编辑过的凭据保留新值。 */
    private int encryptExtSources() {
        List<ExtSource> rows = extSourceMapper.selectList(new LambdaQueryWrapper<ExtSource>()
                .notLikeRight(ExtSource::getSecretKey, CredentialCipher.PREFIX));
        return rows.stream().mapToInt(row -> extSourceMapper.update(null, new LambdaUpdateWrapper<ExtSource>()
                .set(ExtSource::getSecretKey, cipher.encrypt(row.getSecretKey()))
                .eq(ExtSource::getId, row.getId())
                .eq(ExtSource::getSecretKey, row.getSecretKey()))).sum();
    }

    private int encryptWebCredentials() {
        List<WebCredential> rows = webCredentialMapper.selectList(new LambdaQueryWrapper<WebCredential>()
                .notLikeRight(WebCredential::getSecret, CredentialCipher.PREFIX));
        return rows.stream().mapToInt(row -> webCredentialMapper.update(null,
                new LambdaUpdateWrapper<WebCredential>()
                        .set(WebCredential::getSecret, cipher.encrypt(row.getSecret()))
                        .eq(WebCredential::getId, row.getId())
                        .eq(WebCredential::getSecret, row.getSecret()))).sum();
    }
}
