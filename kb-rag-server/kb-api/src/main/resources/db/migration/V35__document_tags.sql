-- 文档标签列表，供检索侧 metadata_filter.tag_ids 过滤与控制台打标闭环使用。
ALTER TABLE t_kb_document
    ADD COLUMN tag_ids JSON NULL COMMENT '文档标签 ID 列表' AFTER source_key;
