package io.kbrag.domain.model;

import java.time.LocalDateTime;
import java.util.List;

/** 持久引用只保存稳定标识、实际检索片段与关联图片键（或链接），不保存未经筛选的调试元数据。 */
public record EmployeeCitation(String docId, String documentVersionId, String chunkId, String kbId,
                               String fileName, String documentVersion, LocalDateTime documentUpdatedAt,
                               LocalDateTime versionCreatedAt, String chunkTitle, Integer pageNo,
                               Integer chunkOrdinal, String content, boolean inherited,
                               List<String> imageUrls) {

    /** 兼容历史 13 参构造。 */
    public EmployeeCitation(String docId, String documentVersionId, String chunkId, String kbId,
                            String fileName, String documentVersion, LocalDateTime documentUpdatedAt,
                            LocalDateTime versionCreatedAt, String chunkTitle, Integer pageNo,
                            Integer chunkOrdinal, String content, boolean inherited) {
        this(docId, documentVersionId, chunkId, kbId, fileName, documentVersion, documentUpdatedAt,
                versionCreatedAt, chunkTitle, pageNo, chunkOrdinal, content, inherited, List.of());
    }

    /** 历史上下文带来的来源依赖也要随新回答保存，防止多轮问答绕过后续撤权。 */
    public EmployeeCitation asInherited() {
        return new EmployeeCitation(docId, documentVersionId, chunkId, kbId, fileName, documentVersion,
                documentUpdatedAt, versionCreatedAt, chunkTitle, pageNo, chunkOrdinal, content, true,
                imageUrls == null ? List.of() : imageUrls);
    }
}
