package io.kbrag.app.index;

import io.kbrag.domain.entity.Chunk;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 一次构建亲手写入的分片清单，父子两级都记。
 *
 * <p>替换与撤回都以它为准，而不是比较构建前后库里的差集：构建期间人工合并、拆分的分片，或另一次构建写入
 * 的分片，都会落进差集里，失败撤回时就会被误删。
 *
 * @author owlzhangfq@gmail.com
 */
public final class ChunkGeneration {

    private final Set<String> chunkIds = new LinkedHashSet<>();

    /** 必须在落库之前登记，否则写到一半失败的那一条会成为没人认领的残留。 */
    void record(Chunk chunk) {
        chunkIds.add(chunk.getChunkId());
    }

    boolean contains(String chunkId) {
        return chunkIds.contains(chunkId);
    }

    List<String> chunkIds() {
        return List.copyOf(chunkIds);
    }
}
