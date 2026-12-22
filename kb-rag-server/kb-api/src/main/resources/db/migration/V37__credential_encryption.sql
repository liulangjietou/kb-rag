-- 外部数据源与站点凭据改为可加密存储（配置 KB_CREDENTIAL_ENCRYPTION_KEY 后生效）。密文比明文长，原来的
-- 512 装不下；历史明文由应用启动时补加密，这里不改动数据。
SET NAMES utf8mb4;

ALTER TABLE t_kb_ext_source
    MODIFY COLUMN secret_key VARCHAR(2048) NOT NULL COMMENT '私有凭据，enc:v1: 开头为密文，接口永不回传';

ALTER TABLE t_kb_web_credential
    MODIFY COLUMN secret VARCHAR(2048) NOT NULL COMMENT 'BASIC 存密码，HEADER 存头的完整值；enc:v1: 开头为密文，接口永不回传';
