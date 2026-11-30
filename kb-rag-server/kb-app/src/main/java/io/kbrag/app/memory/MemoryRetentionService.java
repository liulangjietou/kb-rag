package io.kbrag.app.memory;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.kbrag.common.api.ErrorCode;
import io.kbrag.domain.entity.MemoryNode;
import io.kbrag.domain.mapper.MemoryNodeMapper;
import io.kbrag.domain.port.MemoryStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 定时清理已过期的长期记忆节点（MySQL 软删 + 检索引擎同步删除），防止过期数据无限堆积。
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryRetentionService {

    private static final int CLEANUP_BATCH_SIZE = 200;

    private final MemoryNodeMapper memoryNodeMapper;
    private final MemoryStore memoryStore;

    @Scheduled(cron = "${kb.memory.cleanup-cron:0 45 3 * * *}")
    public void scheduledCleanup() {
        try {
            int cleaned = cleanupExpired(LocalDateTime.now());
            if (cleaned > 0) {
                log.info("expired memory nodes cleaned up, count={}", cleaned);
            }
        } catch (Exception e) {
            log.error("expired memory cleanup failed, errorCode={}", ErrorCode.INTERNAL_ERROR, e);
        }
    }

    /** 清理单批已过期记忆节点并同步删除检索引擎副本。 */
    public int cleanupExpired(LocalDateTime now) {
        List<MemoryNode> expired = memoryNodeMapper.selectList(new LambdaQueryWrapper<MemoryNode>()
                .isNotNull(MemoryNode::getExpireAt)
                .le(MemoryNode::getExpireAt, now)
                .orderByAsc(MemoryNode::getExpireAt)
                .last("limit " + CLEANUP_BATCH_SIZE));
        if (CollectionUtils.isEmpty(expired)) {
            return 0;
        }
        int deleted = 0;
        for (MemoryNode node : expired) {
            memoryNodeMapper.deleteById(node.getId());
            try {
                memoryStore.delete(node.getNodeId());
            } catch (Exception e) {
                log.error("expired memory store delete failed, errorCode={}, nodeId={}",
                        ErrorCode.INTERNAL_ERROR, node.getNodeId(), e);
            }
            deleted++;
        }
        return deleted;
    }
}
