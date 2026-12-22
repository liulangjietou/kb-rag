package io.kbrag.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.kbrag.domain.entity.Chunk;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.Collection;
import java.util.List;

/**
 * Data access for t_kb_chunk.
 *
 * <p>下面几条手写语句绕过了 {@code deleted = 0} 的逻辑删除条件，只服务于发布快照：重建、合并、拆分会把
 * 旧分片软删，而快照索引里保留的正是这些旧 id。它们都按未删除的文档做内连接，因此删除文档仍然能让
 * 内容从所有已发布版本中消失。
 *
 * @author owlzhangfq@gmail.com
 */
@Mapper
public interface ChunkMapper extends BaseMapper<Chunk> {

    /**
     * 按业务 id 读取分片，已被后续重建或编辑换代的软删行也会返回。
     *
     * @param chunkIds 分片业务 id，不能为空集合
     * @return 所属文档仍然存在的分片行
     */
    @Select("""
            <script>
            SELECT c.* FROM t_kb_chunk c
            JOIN t_kb_document d ON d.doc_id = c.doc_id AND d.deleted = 0
            WHERE c.chunk_id IN
            <foreach collection="chunkIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<Chunk> selectRetainedByChunkIds(@Param("chunkIds") Collection<String> chunkIds);

    /**
     * 读取父分片下处于禁用状态的子分片，包含已换代的软删行。
     *
     * @param parentIds 父分片业务 id，不能为空集合
     * @return 禁用的子分片，按序号升序
     */
    @Select("""
            <script>
            SELECT c.* FROM t_kb_chunk c
            JOIN t_kb_document d ON d.doc_id = c.doc_id AND d.deleted = 0
            WHERE c.enabled = 0 AND c.parent_id IN
            <foreach collection="parentIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY c.seq
            </script>
            """)
    List<Chunk> selectRetainedDisabledChildren(@Param("parentIds") Collection<String> parentIds);

    /**
     * 查找同一文档里与给定正文相同、但不属于当前这一代的分片及其子分片。
     *
     * <p>当前这一代指「当前版本中未软删的行」：同一版本里恰好重复的正文是另一个独立分片，不能被牵连。
     *
     * @param docId     文档业务 id
     * @param versionId 被操作分片所在的版本
     * @param hashes    正文摘要，不能为空集合
     * @return 旧版本中的分片，以及任意版本中已软删的分片
     */
    @Select("""
            <script>
            SELECT c.* FROM t_kb_chunk c
            LEFT JOIN t_kb_chunk p ON p.chunk_id = c.parent_id
            WHERE c.doc_id = #{docId}
              AND (c.deleted = 1 OR c.document_version_id != #{versionId})
              AND (c.chunk_text_hash IN
                <foreach collection="hashes" item="h" open="(" separator="," close=")">#{h}</foreach>
                OR p.chunk_text_hash IN
                <foreach collection="hashes" item="h" open="(" separator="," close=")">#{h}</foreach>)
            </script>
            """)
    List<Chunk> selectSupersededTwins(@Param("docId") String docId, @Param("versionId") String versionId,
                                      @Param("hashes") Collection<String> hashes);

    /**
     * 修改检索开关，对软删行同样生效。
     *
     * @param ids     自增主键，不能为空集合
     * @param enabled 新的开关值
     * @return 更新的行数
     */
    @Update("""
            <script>
            UPDATE t_kb_chunk SET enabled = #{enabled}, updated_at = NOW() WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int updateEnabledOfRetained(@Param("ids") Collection<Long> ids, @Param("enabled") int enabled);
}
