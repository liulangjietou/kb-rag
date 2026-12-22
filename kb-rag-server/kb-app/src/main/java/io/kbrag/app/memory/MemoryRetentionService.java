package io.kbrag.app.memory;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.kbrag.common.api.ErrorCode;
import io.kbrag.domain.entity.MemoryNode;
import io.kbrag.domain.mapper.MemoryNodeMapper;
import io.kbrag.domain.port.MemoryStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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

    /**
     * 清理全部已过期的记忆节点。
     *
     * <p>先删引擎、再删 MySQL：引擎删除失败时保留 MySQL 行，下一次清理还能找到它重试；反过来做，引擎里的
     * 副本就再也没有线索可以清掉。按主键翻页而不是反复取第一批，删不掉的行才不会挡住后面的。
     *
     * @param now 过期判定时刻
     * @return 实际删除的节点数
     */
    public int cleanupExpired(LocalDateTime now) {
        int deleted = 0;
        long cursor = 0L;
        List<MemoryNode> batch;
        do {
            batch = memoryNodeMapper.selectList(new LambdaQueryWrapper<MemoryNode>()
                    .gt(MemoryNode::getId, cursor)
                    .isNotNull(MemoryNode::getExpireAt)
                    .le(MemoryNode::getExpireAt, now)
                    .orderByAsc(MemoryNode::getId)
                    .last("limit " + CLEANUP_BATCH_SIZE));
            for (MemoryNode node : batch) {
                cursor = node.getId();
                if (remove(node)) {
                    deleted++;
                }
            }
        } while (batch.size() == CLEANUP_BATCH_SIZE);
        return deleted;
    }

    private boolean remove(MemoryNode node) {
        try {
            memoryStore.delete(node.getNodeId());
        } catch (Exception e) {
            log.error("expired memory store delete failed, errorCode={}, nodeId={}",
                    ErrorCode.INTERNAL_ERROR, node.getNodeId(), e);
            return false;
        }
        memoryNodeMapper.deleteById(node.getId());
        return true;
    }
}
