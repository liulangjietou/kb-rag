package io.kbrag.app.retrieval;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.kbrag.domain.entity.Chunk;
import io.kbrag.domain.mapper.ChunkMapper;
import io.kbrag.domain.service.ParentTextRedactor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Decides what a parent chunk containing disabled children is allowed to return.
 *
 * <p>Two settings of one knowledge base switch. With {@code hide_parent_with_disabled_child} on the parent
 * disappears entirely: the answer loses the surrounding context rather than risking one disabled sentence
 * inside it. With it off the parent is returned - and since M9 (requirement section 4.5) the excluded
 * passages are cut out of its text whenever every disabled child still knows its offset inside the parent,
 * with {@link ParentTextRedactor} performing the cut and this class supplying the positions. A child whose
 * offset was invalidated - it was edited, or it came out of a merge or a split - makes the whole parent fall
 * back to being returned in one piece, because a partial cut reads as a complete passage while missing a
 * section. 坐标缺失但正文仍能在父段里唯一定位的除外：早期的分片复用没有复制坐标，这类历史数据照常裁剪。
 *
 * <p>The disabled child ids are reported on the node either way, so a caller can always tell that something
 * inside the parent was excluded.
 *
 * <p>The lookup asks MySQL rather than reading the recall set, and that is the point: a disabled child is
 * filtered out engine side, so it is precisely the thing a recall can never report.
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DisabledChildVisibility {

    private static final int DISABLED = 0;

    private final ChunkMapper chunkMapper;

    /**
     * Loads the disabled children of the parents about to be returned.
     *
     * @param parentIds parent chunk ids of the merged units, ignored when empty
     * @return disabled children per parent, parents without any absent from the map
     */
    public Map<String, List<DisabledChild>> disabledChildrenOf(List<String> parentIds) {
        if (CollectionUtils.isEmpty(parentIds)) {
            return Map.of();
        }
        return groupByParent(chunkMapper.selectList(new LambdaQueryWrapper<Chunk>()
                .in(Chunk::getParentId, parentIds)
                .eq(Chunk::getEnabled, DISABLED)
                .orderByAsc(Chunk::getSeq)));
    }

    /**
     * 发布快照路径的同名查询：父分片可能已经换代，它的禁用子分片随之被软删，仍要从正文里剔除。
     *
     * @param parentIds parent chunk ids recalled from a release snapshot, ignored when empty
     * @return disabled children per parent, parents without any absent from the map
     */
    public Map<String, List<DisabledChild>> retainedDisabledChildrenOf(List<String> parentIds) {
        if (CollectionUtils.isEmpty(parentIds)) {
            return Map.of();
        }
        return groupByParent(chunkMapper.selectRetainedDisabledChildren(parentIds));
    }

    private Map<String, List<DisabledChild>> groupByParent(List<Chunk> disabled) {
        if (CollectionUtils.isEmpty(disabled)) {
            return Map.of();
        }
        Map<String, List<DisabledChild>> byParent = new HashMap<>();
        for (Chunk child : disabled) {
            byParent.computeIfAbsent(child.getParentId(), key -> new ArrayList<>())
                    .add(new DisabledChild(child.getChunkId(), child.getContent(),
                            child.getParentStartOffset(), child.getParentEndOffset()));
        }
        return byParent;
    }

    /**
     * Applies one knowledge base policy to the merged units.
     *
     * @param units                        merged units in ranking order
     * @param disabledChildrenByParent     disabled children per parent chunk id
     * @param hideParentWithDisabledChild  knowledge base switch
     * @return units that may be returned, together with what has to be reported on each of them
     */
    public Visibility apply(List<RetrievalUnit> units,
                            Map<String, List<DisabledChild>> disabledChildrenByParent,
                            boolean hideParentWithDisabledChild) {
        return apply(units, disabledChildrenByParent, unit -> hideParentWithDisabledChild);
    }

    /**
     * Applies the policy of each unit's own knowledge base to the merged units.
     *
     * <p>The switch is a knowledge base setting, so a cross base result list carries units governed by
     * different answers to the same question. Resolving it per unit is what keeps a base that never asked
     * to hide anything from losing results because another base in the same application did - collapsing
     * the two into one flag would let one operator's policy silently rewrite another's.
     *
     * @param units                        merged units in ranking order
     * @param disabledChildrenByParent     disabled children per parent chunk id
     * @param hideParent                   tells whether a unit's knowledge base hides such a parent
     * @return units that may be returned, together with what has to be reported on each of them
     */
    public Visibility apply(List<RetrievalUnit> units,
                            Map<String, List<DisabledChild>> disabledChildrenByParent,
                            Predicate<RetrievalUnit> hideParent) {
        if (CollectionUtils.isEmpty(units) || disabledChildrenByParent.isEmpty()) {
            return new Visibility(units == null ? List.of() : units, Map.of());
        }
        List<RetrievalUnit> kept = new ArrayList<>(units.size());
        Map<String, List<DisabledChild>> reported = new HashMap<>();
        int hidden = 0;
        for (RetrievalUnit unit : units) {
            List<DisabledChild> disabledChildren = unit.isParent()
                    ? disabledChildrenByParent.get(unit.getUnitId()) : null;
            if (CollectionUtils.isEmpty(disabledChildren)) {
                kept.add(unit);
                continue;
            }
            if (hideParent.test(unit)) {
                hidden++;
                continue;
            }
            reported.put(unit.getUnitId(), disabledChildren);
            kept.add(unit);
        }
        if (hidden > 0) {
            log.info("parents hidden because they contain disabled children, hidden={}, units={}",
                    hidden, units.size());
        }
        return new Visibility(kept, reported);
    }

    /**
     * One excluded child of a returned parent.
     *
     * @param chunkId           child chunk business id, reported on the node
     * @param content           child text, used to find the passage again when the offsets are missing
     * @param parentStartOffset start offset inside the parent text, {@code null} when it was invalidated
     * @param parentEndOffset   exclusive end offset inside the parent text
     */
    public record DisabledChild(String chunkId, String content, Integer parentStartOffset,
                                Integer parentEndOffset) {

        /**
         * Maps this child onto the span the redactor cuts.
         *
         * <p>坐标缺失时按正文在父段里查找，只接受唯一命中：出现多次就无法判断被禁用的是哪一处，编辑过的
         * 子片则根本找不到，这两种情况都保持未知。
         *
         * @param parentText text of the parent about to be returned
         * @return span, carrying {@code null} offsets when the position is unknown
         */
        public ParentTextRedactor.Span spanIn(String parentText) {
            if (parentStartOffset != null && parentEndOffset != null) {
                return new ParentTextRedactor.Span(parentStartOffset, parentEndOffset);
            }
            if (StringUtils.isBlank(content) || StringUtils.countMatches(parentText, content) != 1) {
                return new ParentTextRedactor.Span(null, null);
            }
            int start = parentText.indexOf(content);
            return new ParentTextRedactor.Span(start, start + content.length());
        }
    }

    /**
     * Result of applying the policy.
     *
     * @param units                  units that may be returned, in the incoming order
     * @param disabledChildrenByUnit disabled children to report per returned unit
     */
    public record Visibility(List<RetrievalUnit> units,
                             Map<String, List<DisabledChild>> disabledChildrenByUnit) {
    }
}
