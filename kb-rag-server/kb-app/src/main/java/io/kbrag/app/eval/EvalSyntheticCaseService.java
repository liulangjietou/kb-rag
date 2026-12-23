package io.kbrag.app.eval;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import io.kbrag.app.index.ActiveVersionResolver;
import io.kbrag.app.document.DocumentAclService;
import io.kbrag.app.kb.KnowledgeBaseService;
import io.kbrag.common.api.ErrorCode;
import io.kbrag.common.exception.BizException;
import io.kbrag.common.util.JsonUtil;
import io.kbrag.domain.entity.Chunk;
import io.kbrag.domain.enums.AnchorType;
import io.kbrag.domain.enums.ChunkType;
import io.kbrag.domain.mapper.ChunkMapper;
import io.kbrag.domain.port.ChatProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 基于知识库现存激活分片，由对话模型辅助生成候选评测用例草稿，缓解百条发布门禁冷启动成本。
 * 草稿不直接入库，由人工勾选微调后经批量导入接口进入评测集。
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EvalSyntheticCaseService {

    private static final int ENABLED = 1;
    private static final int MIN_CASES = 1;
    private static final int MAX_CASES = 20;
    private static final int MIN_CHUNK_LENGTH = 40;
    private static final String SYSTEM_PROMPT = """
            你是企业知识库评测集构建助手。请基于给定文档片段生成一条高质量的用户提问、标准答案和原文依据片段。
            严格输出一个 JSON 对象，不要输出任何额外文字或代码块标记：
            {"query":"自然口语化的业务提问","expected_answer":"完全基于片段的简洁标准答案","span":"直接摘自原文的一句核心依据"}
            """;

    private final KnowledgeBaseService knowledgeBaseService;
    private final ActiveVersionResolver activeVersionResolver;
    private final ChunkMapper chunkMapper;
    private final ChatProvider chatProvider;
    private final DocumentAclService documentAclService;

    /** 抽样知识库激活文本分片，生成候选评测用例草稿。 */
    public List<SyntheticCaseDraft> generateDrafts(String kbId, int requestedCount) {
        knowledgeBaseService.require(kbId);
        if (!chatProvider.isConfigured()) {
            throw new BizException(ErrorCode.UPSTREAM_MODEL_ERROR,
                    "未配置对话模型，无法自动生成评测用例草稿");
        }
        int limit = Math.max(MIN_CASES, Math.min(MAX_CASES, requestedCount));
        // 草稿会带出原文片段，受限文档按当前调用方的授权裁剪，规则与检索一致。
        List<String> activeVersions = documentAclService.trimRestricted(
                kbId, activeVersionResolver.activeVersionIds(kbId));
        if (CollectionUtils.isEmpty(activeVersions)) {
            return List.of();
        }
        List<Chunk> candidates = chunkMapper.selectList(new LambdaQueryWrapper<Chunk>()
                .eq(Chunk::getKbId, kbId)
                .in(Chunk::getDocumentVersionId, activeVersions)
                .eq(Chunk::getEnabled, ENABLED)
                .eq(Chunk::getChunkType, ChunkType.TEXT)
                .orderByDesc(Chunk::getId)
                .last("limit " + (limit * 3)));
        List<SyntheticCaseDraft> drafts = new ArrayList<>();
        for (Chunk chunk : candidates) {
            if (drafts.size() >= limit) {
                break;
            }
            if (StringUtils.isBlank(chunk.getContent()) || chunk.getContent().trim().length() < MIN_CHUNK_LENGTH) {
                continue;
            }
            SyntheticCaseDraft draft = generateOne(chunk);
            if (draft != null) {
                drafts.add(draft);
            }
        }
        log.info("synthetic eval drafts generated, kbId={}, requested={}, generated={}",
                kbId, limit, drafts.size());
        return drafts;
    }

    private SyntheticCaseDraft generateOne(Chunk chunk) {
        try {
            String raw = chatProvider.complete(SYSTEM_PROMPT, chunk.getContent());
            if (StringUtils.isBlank(raw)) {
                return null;
            }
            String cleaned = raw.trim();
            int start = cleaned.indexOf('{');
            int end = cleaned.lastIndexOf('}');
            if (start < 0 || end <= start) {
                return null;
            }
            Map<String, Object> parsed = JsonUtil.parse(cleaned.substring(start, end + 1), new TypeReference<>() {});
            if (parsed == null) {
                return null;
            }
            String query = asText(parsed.get("query"));
            String expectedAnswer = asText(parsed.get("expected_answer"));
            String span = asText(parsed.get("span"));
            if (StringUtils.isBlank(query) || StringUtils.isBlank(expectedAnswer)) {
                return null;
            }
            if (StringUtils.isBlank(span)) {
                span = chunk.getContent().length() > 200 ? chunk.getContent().substring(0, 200) : chunk.getContent();
            }
            return new SyntheticCaseDraft(query, expectedAnswer, AnchorType.SPAN.name(),
                    chunk.getDocId(), chunk.getChunkId(), span);
        } catch (Exception e) {
            log.error("synthetic eval draft generation failed for chunk, errorCode={}, chunkId={}",
                    ErrorCode.UPSTREAM_MODEL_ERROR, chunk.getChunkId(), e);
            return null;
        }
    }

    private String asText(Object value) {
        return value instanceof String text ? text.trim() : null;
    }

    public record SyntheticCaseDraft(
            String query,
            String expectedAnswer,
            String anchorType,
            String docId,
            String chunkId,
            String span) { }
}
