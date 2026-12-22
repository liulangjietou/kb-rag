package io.kbrag.app.retrieval;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.kbrag.app.alert.RetrievalDegradeMonitor;
import io.kbrag.app.graph.GraphRetrievalService;
import io.kbrag.app.graph.GraphRouteOutcome;
import io.kbrag.app.index.EngineChunkCleaner;
import io.kbrag.app.kb.KnowledgeBaseService;
import io.kbrag.common.api.ErrorCode;
import io.kbrag.common.exception.BizException;
import io.kbrag.common.util.JsonUtil;
import io.kbrag.domain.config.KbProperties;
import io.kbrag.domain.entity.Chunk;
import io.kbrag.domain.entity.KnowledgeBase;
import io.kbrag.domain.enums.DegradedReason;
import io.kbrag.domain.enums.FusionMode;
import io.kbrag.domain.enums.RerankMode;
import io.kbrag.domain.enums.RetrievalSource;
import io.kbrag.domain.mapper.ChunkMapper;
import io.kbrag.domain.model.FulltextQuery;
import io.kbrag.domain.model.FusedChunk;
import io.kbrag.domain.model.GraphChunkRelevance;
import io.kbrag.domain.model.KbIndexConfig;
import io.kbrag.domain.model.KbRef;
import io.kbrag.domain.model.KbRetrievalConfig;
import io.kbrag.domain.model.MetadataFilter;
import io.kbrag.domain.model.RetrievalFilter;
import io.kbrag.domain.model.ScoredChunk;
import io.kbrag.domain.model.VectorQuery;
import io.kbrag.domain.port.EmbeddingProvider;
import io.kbrag.domain.port.FulltextStore;
import io.kbrag.domain.port.VectorStore;
import io.kbrag.domain.service.CrossKbRrfFusion;
import io.kbrag.domain.service.FusionRouter;
import io.kbrag.domain.service.KbQuotaAllocator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Retrieval pipeline.
 *
 * <p>Fixed stage order, each stage optional but never reordered:
 * <pre>
 * rewrite -&gt; routing -&gt; dual route recall (child level) -&gt; in base fusion -&gt; cross base fusion
 *         -&gt; near duplicate window merge -&gt; rerank -&gt; parent merge -&gt; threshold -&gt; top_n
 * </pre>
 *
 * <p><b>Why the order is fixed.</b> Rewriting after recall would be pointless, routing before the
 * rewrite would decide on a question whose references are still unresolved, reranking before
 * fusion would rerank two lists that cannot be compared, merging before rerank would hide from the
 * cross encoder the very passage that matched, and thresholding before rerank would discard candidates
 * on a score the rerank stage is about to replace. The near duplicate window merge is the one reduction
 * that belongs <em>before</em> the rerank rather than after it: it drops a candidate whose content another
 * candidate already carries, so reranking it first would pay the cross encoder twice for one passage.
 * Each stage may switch itself off; none may swap places with another.
 *
 * <p><b>One base or fifteen, one pipeline.</b> The per base part - recall, in base fusion, fact source
 * repair - runs once per selected knowledge base and produces an in base ranking; everything after it
 * runs once on the merged candidate set. A single base call is literally the multi base call with one
 * base, which is what keeps the management console's debug page and an application's production traffic
 * on the same code (requirement sections 4.7 and 4.9).
 *
 * <p><b>Two independent requests, not one hybrid query.</b> The BM25 route always runs; the vector
 * route runs whenever an embedding provider is configured, even in lite mode where both hit the same
 * Elasticsearch index. Issuing two requests is what yields two candidate sets with their own scores,
 * which a single hybrid request could not provide and without which fusion has nothing to fuse.
 *
 * <p><b>Mandatory filter.</b> Version visibility and the enabled flag are applied engine side and are
 * built here, out of reach of request parameters, so a caller can never recall a chunk of an archived
 * version. The optional metadata filter can only narrow that set further.
 *
 * <p><b>Live index or release snapshot, one pipeline.</b> Which indices a base is searched in and which
 * document versions it may see are resolved once per base by {@link RetrievalIndexContextResolver} and then
 * carried through unchanged. Everything below the resolution is blind to the difference, which is what makes
 * "a released version searches its own frozen corpus" a property of the caller's context rather than a second
 * retrieval path that could drift from the one the release gate measured (requirement section 4.7).
 *
 * <p><b>A snapshot reads the generation it was released with.</b> Rebuilding, editing, merging or splitting
 * retires chunk rows by soft delete while the snapshot keeps their ids, so the snapshot path also reads the
 * retired rows. Rows of a deleted document are never read back: deleting a document removes it everywhere.
 *
 * <p><b>MySQL is the fact source.</b> Text is always read from the database and never from a search
 * engine, so a stale engine copy cannot reach a caller. An engine hit whose row is <em>gone</em> is
 * dropped and scheduled for removal, which makes every search a small repair pass. An engine hit whose
 * row merely says <em>disabled</em> is dropped and nothing else: the two look alike from the engine but
 * only one of them is garbage, and deleting the second would destroy a chunk an operator can re-enable.
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RetrievalService {

    private static final int ENABLED = 1;

    /** Below this spread the BM25 route is treated as constant scored in the hybrid blend. */
    private static final double SCORE_SPREAD_EPSILON = 1e-9d;

    /** Index of the first declared knowledge base, whose settings complete an unset parameter. */
    private static final int PRIMARY = 0;

    private final KnowledgeBaseService knowledgeBaseService;
    private final ChunkMapper chunkMapper;
    private final FulltextStore fulltextStore;
    private final VectorStore vectorStore;
    private final EmbeddingProvider embeddingProvider;
    private final RetrievalIndexContextResolver indexContextResolver;
    private final FusionRouter fusionRouter;
    private final CrossKbRrfFusion crossKbRrfFusion;
    private final KbQuotaAllocator kbQuotaAllocator;
    private final GraphRetrievalService graphRetrievalService;
    private final MultimodalRetrievalService multimodalRetrievalService;
    private final RoutingService routingService;
    private final RewriteService rewriteService;
    private final RerankService rerankService;
    private final ScoreThresholdPolicy scoreThresholdPolicy;
    private final ParentChildMerger parentChildMerger;
    private final NearDuplicateWindowMerger nearDuplicateWindowMerger;
    private final DisabledChildVisibility disabledChildVisibility;
    private final RetrievalNodeAssembler nodeAssembler;
    private final EngineChunkCleaner engineChunkCleaner;
    private final RetrievalDegradeMonitor degradeMonitor;
    private final KbProperties properties;
    private final Executor recallTaskExecutor;

    /**
     * Runs one retrieval call against a single knowledge base.
     *
     * <p>What the management console's debug page and the evaluation runner call: both work on one base by
     * definition, the first because an operator tunes one base at a time, the second because an evaluation
     * data set belongs to one base (requirement section 4.6).
     *
     * @param kbId    knowledge base business id
     * @param command request parameters, every tuning field optional
     * @return ordered nodes, degradation markers and the applied parameter summary
     */
    public SearchOutcome search(String kbId, RetrievalCommand command) {
        return search(List.of(KbRef.of(kbId)), command);
    }

    /**
     * Runs one retrieval call across the knowledge bases an application links, requirement sections 4.7
     * and 4.9.
     *
     * @param kbRefs  linked knowledge bases with their quota weights, in declaration order
     * @param command request parameters, every tuning field optional
     * @return ordered nodes, degradation markers and the applied parameter summary
     */
    public SearchOutcome search(List<KbRef> kbRefs, RetrievalCommand command) {
        // The single guard of the whole pipeline: every stage below may assume at least one base, and a
        // second check further down would only be able to report the same fact later and less clearly.
        if (CollectionUtils.isEmpty(kbRefs)) {
            throw BizException.invalidParam("检索必须指定至少一个知识库");
        }
        List<KbTarget> targets = loadTargets(kbRefs);
        // Layer three of the configuration model is a knowledge base setting while the parameters it feeds
        // are call level (one fusion strategy, one top_n for the whole response). The first declared base
        // supplies them, so the winner is what the operator declared first rather than an iteration order.
        KbTarget primary = targets.get(PRIMARY);
        RetrievalSettings settings = RetrievalSettings.resolve(command, primary.retrievalConfig(),
                properties.getRetrieval());

        List<String> degraded = new ArrayList<>();
        // F6 image dispatch, the single point that decides between the multimodal image route and the vision
        // text fallback before any pipeline stage reads the question, the M14 contract section 7.
        MultimodalRetrievalService.ImageDispatch imageDispatch = multimodalRetrievalService
                .dispatchImages(command, targets.stream().map(KbTarget::multimodalTarget).toList());
        imageDispatch.degraded().forEach(reason -> addMarker(degraded, reason));
        boolean multiTurnAuto = CollectionUtils.isNotEmpty(command.getMessages())
                && properties.getRetrieval().isMultiTurnRewriteEnabled()
                && rewriteService.isAvailable()
                && !Boolean.FALSE.equals(command.getRewriteEnabled());
        RewriteOutcome rewrite = rewriteService.rewrite(imageDispatch.query(), command.getMessages(),
                multiTurnAuto || shouldRun(settings.isRewriteEnabled(), rewriteService.isAvailable(),
                        command.getRewriteEnabled(), primary.rewriteEnabled()));
        addMarker(degraded, rewrite.getDegradedReason());
        String effectiveQuery = rewrite.getQuery();

        RoutingOutcome routing = routingService.route(knowledgeBasesOf(targets), effectiveQuery,
                Boolean.TRUE.equals(command.getRoutingEnabled()), command.getRoutingPrompt());
        addMarker(degraded, routing.getDegradedReason());
        List<KbTarget> selected = retain(targets, routing.getKbIds());

        // Both routes default to enabled; only the evaluation runner ever sets one of them to false, to
        // realise a single route configuration of its matrix even once every model is configured.
        boolean bm25RouteRequested = !Boolean.FALSE.equals(command.getBm25RouteEnabled());
        boolean vectorRouteRequested = !Boolean.FALSE.equals(command.getVectorRouteEnabled());
        boolean vectorRouteRan = vectorRouteRequested && embeddingProvider.isConfigured();

        Map<String, RetrievalIndexContextResolver.IndexContext> contextByKb = indexContexts(selected, command);
        // Resolved before the empty check: a released version whose snapshot index vanished has to report that
        // fact even when the live fallback it landed on happens to hold no active version either.
        if (contextByKb.values().stream().anyMatch(
                RetrievalIndexContextResolver.IndexContext::snapshotDegraded)) {
            addMarker(degraded, DegradedReason.SNAPSHOT_INDEX_MISSING.code());
        }
        Map<String, RetrievalIndexContextResolver.IndexContext> searchableByKb = searchable(contextByKb);
        if (searchableByKb.isEmpty()) {
            // Not one selected base holds a visible version, so no route ever ran.
            recordDegradation(!degraded.isEmpty());
            return new SearchOutcome(List.of(), degraded, applied(effectiveQuery,
                    settings.getFusion().getMode(), ThresholdTarget.NONE.code(), routing.getKbIds()),
                    new RerankTiming(RerankTiming.Status.EMPTY_CANDIDATES, null));
        }
        if (!vectorRouteRan && vectorRouteRequested) {
            // A route that was never asked to run is not a degradation - only report the marker when the
            // vector route was wanted (implicitly or explicitly) and could not run.
            addMarker(degraded, DegradedReason.VECTOR_ROUTE_UNAVAILABLE.code());
        }
        // One embedding for the whole call: every base is asked the same question and the routes differ
        // only in the index they hit, so embedding once per base would pay N times for one vector.
        float[] queryVector = vectorRouteRan
                ? embedQuery(effectiveQuery, bm25RouteRequested, degraded) : null;
        vectorRouteRan = queryVector != null;

        Map<String, List<FusedChunk>> rankedByKb = new LinkedHashMap<>();
        Map<String, Chunk> chunkById = new HashMap<>();
        Map<String, GraphChunkRelevance> graphEvidence = new HashMap<>();
        List<KbTarget> searched = selected.stream()
                .filter(target -> searchableByKb.containsKey(target.kbId())).toList();
        RecallRequest request = new RecallRequest(effectiveQuery, queryVector, imageDispatch.imageQueryVectors(),
                settings, command.getMetadataFilter(), bm25RouteRequested, OfflineExecutionContext.isOffline());
        List<KbRecall> recalls = recallAll(searched, searchableByKb, request);
        for (int i = 0; i < searched.size(); i++) {
            KbRecall recall = recalls.get(i);
            chunkById.putAll(recall.chunkById());
            graphEvidence.putAll(recall.graphEvidence());
            recall.degradedReasons().forEach(reason -> addMarker(degraded, reason));
            if (!recall.ranked().isEmpty()) {
                rankedByKb.put(searched.get(i).kbId(), recall.ranked());
            }
        }
        // 任一知识库的向量路失败后，结果里就混有没有余弦分的候选；绝对阈值会把它们全部误删，因此整体停用。
        boolean vectorScoresComplete = vectorRouteRan
                && !degraded.contains(DegradedReason.VECTOR_ROUTE_UNAVAILABLE.code());

        // Overlapping chat windows are collapsed on the merged ranking rather than per base: two windows of
        // one conversation live in one knowledge base by definition, but the ranking that decides which of
        // them survives is the one the caller is served, and judging them per base would let the cross base
        // fusion reintroduce the loser.
        boolean parentChildEnabled = selected.stream()
                .anyMatch(target -> target.indexConfig().parentChildEnabled());
        NearDuplicateWindowMerger.Outcome nearDuplicates =
                nearDuplicateWindowMerger.merge(
                        mergeAcrossKbs(rankedByKb, kbRefs, settings, parentChildEnabled), chunkById);
        List<FusedChunk> merged = nearDuplicates.kept();
        // Cross base merging is reciprocal rank fusion whatever the in base strategy was, so the score the
        // ranking is built on - and therefore the score type a node reports - changes with the base count.
        FusionMode orderingMode = rankedByKb.size() > 1 ? FusionMode.RRF : settings.getFusion().getMode();

        List<RetrievalCandidate> candidates = selectCandidates(merged, chunkById, parentChildEnabled,
                settings, graphEvidence);
        RerankTiming rerankTiming = applyRerank(effectiveQuery, candidates, settings, command,
                primary.retrievalConfig(), degraded);
        applyHybridOrdering(candidates, settings);

        candidates.sort(Comparator.comparingDouble(RetrievalCandidate::orderingScore).reversed()
                .thenComparing(RetrievalCandidate::chunkId));
        List<RetrievalUnit> units = parentChildMerger.merge(candidates);
        Map<String, KbTarget> targetByKbId = byKbId(selected);
        DisabledChildVisibility.Visibility visibility = disabledChildVisibility.apply(units,
                disabledChildrenOf(units, searchableByKb),
                unit -> hidesParentWithDisabledChild(unit, targetByKbId));
        units = visibility.units();

        boolean rerankApplied = !candidates.isEmpty() && candidates.get(0).getRerankScore() != null;
        ScoreThresholdPolicy.ThresholdDecision decision =
                scoreThresholdPolicy.decide(settings.getScoreThreshold(), rerankApplied, vectorScoresComplete);
        if (decision.isInactive()) {
            addMarker(degraded, DegradedReason.THRESHOLD_INACTIVE.code());
        }
        units = applyThreshold(units, decision);
        if (units.size() > settings.getTopN()) {
            units = units.subList(0, settings.getTopN());
        }

        List<RetrievalNodeView> nodes = nodeAssembler.assemble(units,
                new RetrievalNodeAssembler.AssemblyContext(decision, orderingMode,
                        visibility.disabledChildrenByUnit(), nearDuplicates));
        log.info("search finished, routedKbIds={}, recallTopK={}, topN={}, fusion={}, candidates={}, "
                        + "units={}, returned={}, rerank={}, degraded={}",
                routing.getKbIds(), settings.getRecallTopK(), settings.getTopN(), orderingMode.code(),
                candidates.size(), units.size(), nodes.size(), rerankApplied, degraded);
        recordDegradation(!degraded.isEmpty());
        return new SearchOutcome(nodes, degraded,
                applied(effectiveQuery, orderingMode, decision.appliedOn(), routing.getKbIds()), rerankTiming);
    }

    /**
     * Loads the knowledge base and its two configuration blocks for every linked base.
     *
     * @param kbRefs linked knowledge bases in declaration order
     * @return targets in declaration order
     */
    private List<KbTarget> loadTargets(List<KbRef> kbRefs) {
        List<KbTarget> targets = new ArrayList<>(kbRefs.size());
        for (KbRef ref : kbRefs) {
            KnowledgeBase knowledgeBase = knowledgeBaseService.require(ref.kbId());
            targets.add(new KbTarget(knowledgeBase,
                    knowledgeBaseService.indexConfigOf(knowledgeBase),
                    JsonUtil.parse(knowledgeBase.getRetrievalConfig(), KbRetrievalConfig.class)));
        }
        return targets;
    }

    /**
     * 计算查询向量；嵌入服务故障时放弃向量路，由 BM25 单路应答。
     *
     * <p>三种情况仍然直接失败：调用方只要求向量路，降级后没有任何一路可用；离线评测，静默降级会把单路
     * 结果记成双路指标；租户额度耗尽，那是有意的拦截而不是故障。
     *
     * @param query              改写后的查询
     * @param bm25RouteRequested BM25 路是否运行
     * @param degraded           降级标记收集器
     * @return 查询向量，{@code null} 表示向量路已降级
     */
    private float[] embedQuery(String query, boolean bm25RouteRequested, List<String> degraded) {
        try {
            return embeddingProvider.embed(List.of(query)).get(0);
        } catch (RuntimeException e) {
            boolean quotaExceeded = e instanceof BizException biz
                    && biz.getErrorCode() == ErrorCode.MODEL_QUOTA_EXCEEDED;
            if (quotaExceeded || !bm25RouteRequested || OfflineExecutionContext.isOffline()) {
                throw e;
            }
            log.error("query embedding failed, falling back to bm25, errorCode={}, queryLength={}",
                    ErrorCode.UPSTREAM_MODEL_ERROR, query.length(), e);
            addMarker(degraded, DegradedReason.VECTOR_ROUTE_UNAVAILABLE.code());
            return null;
        }
    }

    /**
     * 并行召回各个知识库，结果顺序与入参一致。
     *
     * <p>第一个知识库留在当前线程执行，单库检索因此不经过线程池。线程池满时由提交线程自己执行，
     * 退化成原来的串行，而不会拒绝检索。
     *
     * @param targets     至少有一个可见版本的知识库
     * @param contextByKb 每个知识库的索引上下文
     * @param request     本次调用共用的召回参数
     * @return 每个知识库的召回结果
     */
    private List<KbRecall> recallAll(List<KbTarget> targets,
                                     Map<String, RetrievalIndexContextResolver.IndexContext> contextByKb,
                                     RecallRequest request) {
        List<CompletableFuture<KbRecall>> others = new ArrayList<>(targets.size());
        for (KbTarget target : targets.subList(1, targets.size())) {
            others.add(CompletableFuture.supplyAsync(
                    () -> recallWithinKb(target, contextByKb.get(target.kbId()), request), recallTaskExecutor));
        }
        List<KbRecall> recalls = new ArrayList<>(targets.size());
        KbTarget first = targets.get(PRIMARY);
        recalls.add(recallWithinKb(first, contextByKb.get(first.kbId()), request));
        try {
            others.forEach(future -> recalls.add(future.join()));
        } catch (CompletionException e) {
            // 还原业务异常，否则错误码会被包装类型吞掉，调用方只能看到 500。
            throw e.getCause() instanceof RuntimeException cause ? cause : e;
        }
        return recalls;
    }

    /**
     * Runs the per base part of the pipeline: both recall routes, the in base fusion and the fact source
     * repair pass.
     *
     * <p>This is the whole of what a knowledge base contributes on its own. It stops at the in base
     * ranking on purpose: the next stage compares bases, and a stage that had already reranked or
     * thresholded inside one base would be comparing numbers produced by different corpora.
     *
     * <p>可能运行在召回线程池里，因此只能使用入参，不能读取请求线程的上下文。
     *
     * @param target  knowledge base being searched
     * @param context indices and version visibility set this base is searched with
     * @param request recall parameters shared by every base of the call
     * @return in base ranking of the live candidates plus their fact source rows
     */
    private KbRecall recallWithinKb(KbTarget target, RetrievalIndexContextResolver.IndexContext context,
                                    RecallRequest request) {
        String kbId = target.kbId();
        String query = request.query();
        RetrievalSettings settings = request.settings();
        RetrievalFilter filter = RetrievalFilter.builder()
                .kbId(kbId)
                .documentVersionIds(context.visibleVersionIds())
                .enabledOnly(true)
                .metadataFilter(request.metadataFilter())
                .build();
        List<String> degraded = new ArrayList<>();
        Map<RetrievalSource, List<ScoredChunk>> routeResults = recall(context, request, filter, degraded);
        GraphRouteOutcome graph = recallGraph(target, query, filter, context, settings.getRecallTopK());
        if (!graph.getCandidates().isEmpty()) {
            routeResults.put(RetrievalSource.GRAPH, graph.getCandidates());
        }
        MultimodalRouteOutcome multimodal = recallMultimodal(target, query,
                request.imageQueryVectors(), filter, context, settings);
        if (!multimodal.getCandidates().isEmpty()) {
            routeResults.put(RetrievalSource.MM, multimodal.getCandidates());
        }
        List<FusedChunk> fused = fusionRouter.fuse(routeResults, settings.getFusion());
        Map<String, Chunk> chunkById = loadChunks(fused, context.snapshotBound());
        List<FusedChunk> live = dropDisabled(
                dropOrphans(kbId, fused, chunkById, !context.snapshotBound()), chunkById);
        addMarker(degraded, graph.getDegradedReason());
        addMarker(degraded, multimodal.getDegradedReason());
        return new KbRecall(live, chunkById, graph.getEvidenceByChunk(), degraded);
    }

    /**
     * Runs the third route, requirement section 4.9.
     *
     * <p><b>The graph route is switched off on the snapshot path, and that is not a degradation.</b> A
     * released application version answers out of a frozen index snapshot under a frozen version
     * visibility set; the graph holds no frozen copy - its entities describe the corpus as it is now, and
     * a version switch invalidates them - so there is nothing snapshot shaped for it to search. Running it
     * anyway would let a released version recall passages of versions it was never gated on, which is the
     * exact isolation requirement section 4.7 exists to guarantee. Reporting a marker would be equally
     * wrong: the caller asked for a released version and got exactly what a released version is, so the
     * response stays clean and the boundary is documented here and in the M7 contract instead.
     *
     * @param target     knowledge base being searched
     * @param query      query the other routes ran with
     * @param filter     the very predicate the engine side routes were filtered by
     * @param context    indices and version visibility set this base is searched with
     * @param recallTopK candidates the route contributes at most
     * @return graph route outcome, empty when the route was not asked to run
     */
    private GraphRouteOutcome recallGraph(KbTarget target, String query, RetrievalFilter filter,
                                          RetrievalIndexContextResolver.IndexContext context,
                                          int recallTopK) {
        if (!target.graphEnabled() || context.snapshotBound()) {
            return GraphRouteOutcome.skipped();
        }
        return graphRetrievalService.recall(query, filter, recallTopK);
    }

    /**
     * Runs the multimodal route, the M14 contract section 6.3.
     *
     * <p><b>The route is switched off on the snapshot path, and that is not a degradation.</b> Exactly like
     * the graph route, a released version answers out of a frozen snapshot the multimodal index holds no
     * frozen copy of, so there is nothing snapshot shaped for it to search and running it would break the
     * version isolation of requirement section 4.7.
     *
     * <p><b>Weighted fusion refuses the route and says so.</b> Weighted fusion blends normalised route
     * scores, and a multimodal similarity is on a scale the text routes never see; there is no meaningful
     * weight for it, so the route is skipped and the caller is told through {@code mm_route_skipped},
     * mirroring the way the graph route is refused under weighted fusion.
     *
     * <p><b>A configured but unreachable provider degrades, it never fails the search.</b> Embedding the
     * query into the multimodal space is the one model call this route makes; when it fails the marker
     * {@code mm_route_unavailable} is reported and the remaining routes answer.
     *
     * @param target            knowledge base being searched
     * @param query             query the other routes ran with
     * @param imageQueryVectors images the caller attached, already embedded, empty for a text only call
     * @param filter            the very predicate the engine side routes were filtered by
     * @param context           indices and version visibility set this base is searched with
     * @param settings          effective retrieval parameters, read for the fusion mode and the recall size
     * @return multimodal route outcome, empty when the route was not asked to run
     */
    private MultimodalRouteOutcome recallMultimodal(KbTarget target, String query,
                                                    List<float[]> imageQueryVectors, RetrievalFilter filter,
                                                    RetrievalIndexContextResolver.IndexContext context,
                                                    RetrievalSettings settings) {
        // 按冻结的版本集合过滤并不等于冻结内容：同一版本重建后，实时索引里已经是另一代分片。
        if (context.snapshotBound()) {
            return MultimodalRouteOutcome.skipped();
        }
        return multimodalRetrievalService.recall(target.multimodalTarget(), query, imageQueryVectors,
                filter, settings);
    }

    /**
     * Merges the per base rankings into the candidate set the rerank stage sees, requirement section 4.7
     * "quota total".
     *
     * <p>A single contributing base short circuits to its own ranking: reciprocal rank fusion of one list
     * would only relabel it, and relabelling would replace the in base fusion score - the very number the
     * single base contract reports - with a rank derived one.
     *
     * <p>The quota is divided between the bases that actually returned candidates rather than between
     * every routed base, so a base whose corpus had nothing to say does not reserve budget the others
     * could use.
     *
     * @param rankedByKb in base ranking per contributing knowledge base id
     * @param kbRefs     linked knowledge bases with their weights, in declaration order
     * @param settings   effective retrieval parameters of the call
     * @return unified candidate order
     */
    private List<FusedChunk> mergeAcrossKbs(Map<String, List<FusedChunk>> rankedByKb, List<KbRef> kbRefs,
                                            RetrievalSettings settings, boolean parentChildEnabled) {
        if (rankedByKb.isEmpty()) {
            return List.of();
        }
        if (rankedByKb.size() == 1) {
            return rankedByKb.values().iterator().next();
        }
        int rerankBudget = rerankService.effectiveCandidateLimit(settings.getTopN(), parentChildEnabled);
        Map<String, Integer> quotas = kbQuotaAllocator.allocate(
                contributingRefs(kbRefs, rankedByKb.keySet()), rerankBudget);
        Map<String, List<FusedChunk>> withinQuota = new LinkedHashMap<>(rankedByKb.size());
        for (Map.Entry<String, List<FusedChunk>> entry : rankedByKb.entrySet()) {
            int quota = quotas.getOrDefault(entry.getKey(), 0);
            List<FusedChunk> ranking = entry.getValue();
            withinQuota.put(entry.getKey(),
                    ranking.size() <= quota ? ranking : ranking.subList(0, quota));
        }
        List<FusedChunk> merged = crossKbRrfFusion.merge(withinQuota, settings.getFusion().getRrfK());
        log.info("cross knowledge base merge finished, quotas={}, merged={}", quotas, merged.size());
        return merged;
    }

    /**
     * Weighted references of the bases that contributed candidates, in declaration order.
     *
     * @param kbRefs          linked knowledge bases in declaration order
     * @param contributingIds ids that returned at least one candidate
     * @return references to allocate the quota between
     */
    private List<KbRef> contributingRefs(List<KbRef> kbRefs, Set<String> contributingIds) {
        List<KbRef> refs = new ArrayList<>(contributingIds.size());
        for (KbRef ref : kbRefs) {
            if (contributingIds.contains(ref.kbId())) {
                refs.add(ref);
            }
        }
        return refs;
    }

    /**
     * Keeps the targets the routing stage selected, in declaration order.
     *
     * @param targets every linked target
     * @param kbIds   selected knowledge base ids
     * @return selected targets
     */
    private List<KbTarget> retain(List<KbTarget> targets, List<String> kbIds) {
        if (targets.size() == kbIds.size()) {
            return targets;
        }
        return targets.stream().filter(target -> kbIds.contains(target.kbId())).toList();
    }

    private Map<String, KbTarget> byKbId(List<KbTarget> targets) {
        Map<String, KbTarget> byKbId = new HashMap<>(targets.size());
        for (KbTarget target : targets) {
            byKbId.put(target.kbId(), target);
        }
        return byKbId;
    }

    private List<KnowledgeBase> knowledgeBasesOf(List<KbTarget> targets) {
        return targets.stream().map(KbTarget::knowledgeBase).toList();
    }

    /**
     * Tells whether the knowledge base a unit came from hides parents containing disabled children.
     *
     * @param unit         merged unit
     * @param targetByKbId selected targets by knowledge base id
     * @return {@code true} when that base's switch is on
     */
    private boolean hidesParentWithDisabledChild(RetrievalUnit unit, Map<String, KbTarget> targetByKbId) {
        KbTarget target = targetByKbId.get(unit.best().getChunk().getKbId());
        return target != null && target.indexConfig().isHideParentWithDisabledChild();
    }

    /**
     * One knowledge base of a call with the two configuration blocks the pipeline reads from it.
     *
     * @param knowledgeBase   knowledge base row, carrying the name and description the routing prompt uses
     * @param indexConfig     index configuration, read for the split mode and the visibility switch
     * @param retrievalConfig knowledge base level retrieval defaults, {@code null} when never configured
     */
    private record KbTarget(KnowledgeBase knowledgeBase, KbIndexConfig indexConfig,
                            KbRetrievalConfig retrievalConfig) {

        String kbId() {
            return knowledgeBase.getKbId();
        }

        Boolean rewriteEnabled() {
            return retrievalConfig == null ? null : retrievalConfig.getRewriteEnabled();
        }

        boolean graphEnabled() {
            return retrievalConfig != null && retrievalConfig.graphEnabled();
        }

        /** The subset of this target the multimodal route is allowed to see. */
        MultimodalRetrievalService.Target multimodalTarget() {
            return new MultimodalRetrievalService.Target(kbId(), indexConfig);
        }
    }

    /**
     * 一次调用中所有知识库共用的召回参数。
     *
     * @param query              改写后的查询
     * @param queryVector        查询向量，{@code null} 时不跑向量路
     * @param imageQueryVectors  调用方附带图片的向量，纯文本调用为空
     * @param settings           生效的检索参数
     * @param metadataFilter     可选的元数据过滤
     * @param bm25RouteRequested BM25 路是否运行
     * @param failOnRouteError   单路失败时是否直接让检索失败
     */
    private record RecallRequest(String query, float[] queryVector, List<float[]> imageQueryVectors,
                                 RetrievalSettings settings, MetadataFilter metadataFilter,
                                 boolean bm25RouteRequested, boolean failOnRouteError) {
    }

    /**
     * What one knowledge base contributed to a call.
     *
     * @param ranked          in base ranking of the candidates a fact source row still backs
     * @param chunkById       fact source rows of this base's candidates
     * @param graphEvidence   graph route detail per chunk id, empty when the route did not run
     * @param degradedReasons markers of the optional routes this base asked for and could not run, empty
     *                        when every route it wanted ran
     */
    private record KbRecall(List<FusedChunk> ranked, Map<String, Chunk> chunkById,
                            Map<String, GraphChunkRelevance> graphEvidence, List<String> degradedReasons) {
    }

    /**
     * Feeds the production degradation monitor, unless this call is an offline evaluation run.
     *
     * <p>An evaluation batch can carry hundreds of calls in the same observation window the production
     * alert reads; letting them in would let a batch of judgments trip an alert meant for traffic
     * nobody actually served.
     *
     * @param degraded {@code true} when this call carried at least one degradation marker
     */
    private void recordDegradation(boolean degraded) {
        if (!OfflineExecutionContext.isOffline()) {
            degradeMonitor.record(degraded);
        }
    }

    /**
     * Decides whether an optional stage runs.
     *
     * <p>A stage that nobody asked for is skipped silently when its model is missing, because a
     * deployment without that model is a supported configuration rather than a fault. A stage somebody
     * did ask for still runs into the missing model on purpose, so the response can carry the marker
     * explaining why the request was not honoured.
     *
     * @param enabled        effective switch after resolving the configuration layers
     * @param available      {@code true} when the backing model is configured
     * @param requestValue   request level switch, {@code null} when unspecified
     * @param kbValue        knowledge base level switch, {@code null} when unspecified
     * @return {@code true} when the stage should be invoked
     */
    private boolean shouldRun(boolean enabled, boolean available, Boolean requestValue, Boolean kbValue) {
        boolean explicitlyRequested = Boolean.TRUE.equals(requestValue)
                || (requestValue == null && Boolean.TRUE.equals(kbValue));
        return enabled && (available || explicitlyRequested);
    }

    /**
     * Issues the recall routes against one knowledge base.
     *
     * <p>Both routes address whatever the resolved context named - a live alias or a frozen snapshot index -
     * without knowing which of the two it is. That is the point of resolving the context up front: the recall
     * code has one shape, so a snapshot call and a live call provably run the same query.
     *
     * <p>两路相互独立：一路的引擎故障时由另一路应答并带上降级标记，全部失败才让检索失败。离线评测不做
     * 这种隔离，否则残缺的召回会被当成真实指标。
     *
     * @param context  indices this base is searched in
     * @param request  recall parameters shared by every base of the call
     * @param filter   mandatory engine side predicate
     * @param degraded markers of the routes that failed
     * @return candidates per route
     */
    private Map<RetrievalSource, List<ScoredChunk>> recall(RetrievalIndexContextResolver.IndexContext context,
                                                           RecallRequest request, RetrievalFilter filter,
                                                           List<String> degraded) {
        int recallTopK = request.settings().getRecallTopK();
        Map<RetrievalSource, Supplier<List<ScoredChunk>>> routes = new EnumMap<>(RetrievalSource.class);
        if (request.bm25RouteRequested()) {
            routes.put(RetrievalSource.BM25, () -> fulltextStore.searchBm25(context.fulltextIndex(),
                    FulltextQuery.builder().queryText(request.query()).topK(recallTopK).filter(filter).build()));
        }
        if (request.queryVector() != null) {
            routes.put(RetrievalSource.VECTOR, () -> vectorStore.search(context.vectorIndex(),
                    VectorQuery.builder().queryVector(request.queryVector()).topK(recallTopK).filter(filter)
                            .build()));
        }
        Map<RetrievalSource, List<ScoredChunk>> routeResults = new EnumMap<>(RetrievalSource.class);
        for (Map.Entry<RetrievalSource, Supplier<List<ScoredChunk>>> route : routes.entrySet()) {
            try {
                routeResults.put(route.getKey(), route.getValue().get());
            } catch (RuntimeException e) {
                if (request.failOnRouteError() || degraded.size() + 1 == routes.size()) {
                    throw e;
                }
                log.error("recall route failed, answering from the remaining route, errorCode={}, kbId={}, "
                        + "route={}", ErrorCode.INTERNAL_ERROR, filter.getKbId(), route.getKey(), e);
                addMarker(degraded, route.getKey() == RetrievalSource.BM25
                        ? DegradedReason.BM25_ROUTE_UNAVAILABLE.code()
                        : DegradedReason.VECTOR_ROUTE_UNAVAILABLE.code());
            }
        }
        return routeResults;
    }

    /**
     * Cuts the fused list down to the candidates worth carrying into the rerank and merge stages.
     *
     * @param live               fused candidates that still exist in MySQL
     * @param chunkById          fact source rows
     * @param parentChildEnabled {@code true} when at least one searched base splits into two levels
     * @param settings           effective retrieval parameters
     * @param graphEvidence      graph route detail per chunk id, empty when no base ran the third route
     * @return mutable candidate list in fusion order
     */
    private List<RetrievalCandidate> selectCandidates(List<FusedChunk> live, Map<String, Chunk> chunkById,
                                                      boolean parentChildEnabled, RetrievalSettings settings,
                                                      Map<String, GraphChunkRelevance> graphEvidence) {
        int maxCandidates = Math.min(
                rerankService.effectiveCandidateLimit(settings.getTopN(), parentChildEnabled), live.size());
        int count = maxCandidates;
        if (parentChildEnabled) {
            KbProperties.Retrieval retrieval = properties.getRetrieval();
            int parentTarget = parentChildMerger.parentTarget(settings.getTopN(),
                    retrieval.getParentCandidateFactor(), retrieval.getParentCandidateFloor());
            Map<String, String> parentIdByChunk = new HashMap<>(chunkById.size());
            chunkById.forEach((chunkId, chunk) -> parentIdByChunk.put(chunkId, chunk.getParentId()));
            count = parentChildMerger.candidateCount(live, parentIdByChunk, parentTarget, maxCandidates);
        }
        List<RetrievalCandidate> candidates = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            FusedChunk fusedChunk = live.get(i);
            RetrievalCandidate candidate =
                    new RetrievalCandidate(fusedChunk, chunkById.get(fusedChunk.getChunkId()));
            candidate.applyGraphEvidence(graphEvidence.get(fusedChunk.getChunkId()));
            candidates.add(candidate);
        }
        return candidates;
    }

    /** 只测量现有重排调用；分数应用、粗排序回退及降级标志沿用原行为。 */
    private RerankTiming applyRerank(String query, List<RetrievalCandidate> candidates, RetrievalSettings settings,
                                    RetrievalCommand command, KbRetrievalConfig kbRetrieval, List<String> degraded) {
        boolean available = rerankService.isAvailable();
        boolean run = shouldRun(settings.isRerankEnabled(), available,
                command.getRerankEnabled(), kbRetrieval == null ? null : kbRetrieval.getRerankEnabled());
        List<String> documents = candidates.stream().map(candidate -> candidate.getChunk().getContent()).toList();
        long startedAt = System.nanoTime();
        RerankOutcome outcome = rerankService.rerank(query, documents, run);
        RerankTiming timing = RerankTiming.fromOutcome(outcome, settings.isRerankEnabled(), available,
                candidates.isEmpty(), System.nanoTime() - startedAt);
        addMarker(degraded, outcome.getDegradedReason());
        if (!outcome.isApplied()) {
            return timing;
        }
        for (int i = 0; i < candidates.size(); i++) {
            candidates.get(i).applyRerankScore(outcome.getScores().get(i));
        }
        return timing;
    }

    /**
     * Blends the semantic relevance with the normalised BM25 score to order a {@code hybrid} rerank, the
     * M14 contract section 5.
     *
     * <p>Runs only when the mode is hybrid <em>and</em> the semantic rerank actually produced scores: a
     * degraded or switched off rerank leaves nothing to blend, so the fusion order stands exactly as it
     * does for the semantic mode. The BM25 score is min-max normalised inside this candidate set, which
     * is why it can only feed the ordering and never the threshold - a value normalised per query is not
     * comparable across queries. A candidate the vector route alone recalled has no BM25 score and
     * counts as zero rather than being dropped.
     *
     * @param candidates rerank ordered candidates, mutated in place with the blended score
     * @param settings   effective retrieval parameters carrying the mode and the semantic weight
     */
    private void applyHybridOrdering(List<RetrievalCandidate> candidates, RetrievalSettings settings) {
        if (settings.getRerankMode() != RerankMode.HYBRID || candidates.isEmpty()
                || candidates.get(0).getRerankScore() == null) {
            return;
        }
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (RetrievalCandidate candidate : candidates) {
            double bm25 = bm25OrZero(candidate);
            min = Math.min(min, bm25);
            max = Math.max(max, bm25);
        }
        double spread = max - min;
        double wSemantic = settings.getRerankWSemantic();
        for (RetrievalCandidate candidate : candidates) {
            double normalized = spread <= SCORE_SPREAD_EPSILON
                    ? 0.0d : (bm25OrZero(candidate) - min) / spread;
            candidate.applyHybridScore(wSemantic * candidate.getRerankScore()
                    + (1.0d - wSemantic) * normalized);
        }
        log.info("hybrid rerank ordering applied, wSemantic={}, candidates={}", wSemantic, candidates.size());
    }

    private double bm25OrZero(RetrievalCandidate candidate) {
        return candidate.getBm25Score() == null ? 0.0d : candidate.getBm25Score();
    }

    /**
     * Applies the absolute threshold to the merged units.
     *
     * <p>The unit is judged by its best member, the same one that placed it where it is in the
     * ranking: filtering on evidence that did not contribute to the rank would let a unit survive on a
     * passage nobody is going to read.
     *
     * @param units    merged units ordered by descending score
     * @param decision threshold decision of this search
     * @return surviving units in the same order
     */
    private List<RetrievalUnit> applyThreshold(List<RetrievalUnit> units,
                                               ScoreThresholdPolicy.ThresholdDecision decision) {
        if (!decision.isActive()) {
            return units;
        }
        List<RetrievalUnit> kept = new ArrayList<>(units.size());
        for (RetrievalUnit unit : units) {
            Double score = scoreThresholdPolicy.thresholdScore(unit.best(), decision);
            if (score != null && score >= decision.getThreshold()) {
                kept.add(unit);
            }
        }
        log.info("threshold applied on {}, threshold={}, before={}, after={}",
                decision.getTarget(), decision.getThreshold(), units.size(), kept.size());
        return kept;
    }

    /**
     * Resolves the indices and the version visibility set of every selected knowledge base.
     *
     * <p>Resolved before any engine call, and that ordering is the point: a base with no visible version cannot
     * recall anything, so knowing it up front is what keeps the embedding call from being paid for a search that
     * has no index to hit.
     *
     * @param targets selected knowledge bases
     * @param command request parameters, read for the snapshot overrides
     * @return context per knowledge base id, in declaration order
     */
    private Map<String, RetrievalIndexContextResolver.IndexContext> indexContexts(
            List<KbTarget> targets, RetrievalCommand command) {
        Map<String, RetrievalIndexContextResolver.IndexContext> contextByKb =
                new LinkedHashMap<>(targets.size());
        for (KbTarget target : targets) {
            contextByKb.put(target.kbId(), indexContextResolver.resolve(target.kbId(), command));
        }
        return contextByKb;
    }

    /**
     * Keeps the contexts that can actually recall something.
     *
     * @param contextByKb resolved context per knowledge base id
     * @return contexts holding at least one visible version, in the same order
     */
    private Map<String, RetrievalIndexContextResolver.IndexContext> searchable(
            Map<String, RetrievalIndexContextResolver.IndexContext> contextByKb) {
        Map<String, RetrievalIndexContextResolver.IndexContext> searchable =
                new LinkedHashMap<>(contextByKb.size());
        contextByKb.forEach((kbId, context) -> {
            if (CollectionUtils.isEmpty(context.visibleVersionIds())) {
                log.info("no visible document version, kbId={}", kbId);
                return;
            }
            searchable.put(kbId, context);
        });
        return searchable;
    }

    /**
     * Loads the fact source rows of the recalled candidates.
     *
     * <p><b>Disabled rows are loaded, not filtered out here.</b> The engine side predicate already
     * excludes them, so a disabled row reaching this point means the engine copy of its flag is stale -
     * which happens legitimately whenever an engine side write has not landed yet.
     * Filtering it out in the query would make it indistinguishable from a row that no longer exists,
     * and the self healing path would then delete a perfectly valid chunk from the engines, so
     * re-enabling it later would return nothing until the next rebuild. The two cases are therefore kept
     * apart: absent rows are repaired, disabled ones are merely dropped from the ranking.
     *
     * @param fused         fused candidates
     * @param snapshotBound {@code true} when the candidates came out of a release snapshot, whose rows may have
     *                      been retired since the release and are read regardless
     * @return fact source row per chunk id, disabled rows included
     */
    private Map<String, Chunk> loadChunks(List<FusedChunk> fused, boolean snapshotBound) {
        if (CollectionUtils.isEmpty(fused)) {
            return Map.of();
        }
        List<String> chunkIds = fused.stream().map(FusedChunk::getChunkId).toList();
        List<Chunk> chunks = snapshotBound
                ? chunkMapper.selectRetainedByChunkIds(chunkIds)
                : chunkMapper.selectList(new LambdaQueryWrapper<Chunk>().in(Chunk::getChunkId, chunkIds));
        Map<String, Chunk> chunkById = new HashMap<>(chunks.size());
        for (Chunk chunk : chunks) {
            chunkById.put(chunk.getChunkId(), chunk);
        }
        return chunkById;
    }

    /**
     * Drops candidates whose fact source row is disabled, without touching the engines.
     *
     * @param live      candidates backed by a live row
     * @param chunkById fact source rows
     * @return candidates that may take part in the ranking, in the original order
     */
    private List<FusedChunk> dropDisabled(List<FusedChunk> live, Map<String, Chunk> chunkById) {
        List<FusedChunk> enabled = new ArrayList<>(live.size());
        int dropped = 0;
        for (FusedChunk candidate : live) {
            Chunk chunk = chunkById.get(candidate.getChunkId());
            if (chunk.getEnabled() != null && chunk.getEnabled() == ENABLED) {
                enabled.add(candidate);
            } else {
                dropped++;
            }
        }
        if (dropped > 0) {
            log.info("recalled chunks dropped because the fact source disabled them, count={}", dropped);
        }
        return enabled;
    }

    /**
     * Disabled children of the parents about to be returned, read from the generation each base was searched in.
     *
     * @param units     merged units, possibly from bases on different paths
     * @param contextByKb resolved context per knowledge base id
     * @return disabled children per parent chunk id
     */
    private Map<String, List<DisabledChildVisibility.DisabledChild>> disabledChildrenOf(
            List<RetrievalUnit> units, Map<String, RetrievalIndexContextResolver.IndexContext> contextByKb) {
        Map<Boolean, List<String>> parentIdsByPath = units.stream()
                .filter(RetrievalUnit::isParent)
                .collect(Collectors.partitioningBy(
                        unit -> contextByKb.get(unit.best().getChunk().getKbId()).snapshotBound(),
                        Collectors.mapping(RetrievalUnit::getUnitId, Collectors.toList())));
        Map<String, List<DisabledChildVisibility.DisabledChild>> byParent = new HashMap<>(
                disabledChildVisibility.disabledChildrenOf(parentIdsByPath.get(false)));
        byParent.putAll(disabledChildVisibility.retainedDisabledChildrenOf(parentIdsByPath.get(true)));
        return byParent;
    }

    /**
     * Drops engine hits the fact source no longer owns and, on the live path only, schedules their removal.
     *
     * <p><b>Why self healing is switched off on the snapshot path.</b> The repair deletes by chunk id through the
     * knowledge base's write targets, which are the <em>live</em> indices. The snapshot path already reads retired
     * rows, so an absent row there means the document was deleted - expected history rather than a stale write. Letting the repair run
     * would delete those ids from the live indices on the strength of what an old snapshot happened to contain,
     * which is data loss in a different index than the one that was searched. The hit is therefore dropped out of
     * the ranking and nothing else happens.
     *
     * @param kbId        knowledge base business id
     * @param fused       fused candidates
     * @param chunkById   fact source rows that were found
     * @param selfHealing {@code true} on the live path, where an absent row really is a stale engine copy
     * @return candidates backed by a live row, in the original order
     */
    private List<FusedChunk> dropOrphans(String kbId, List<FusedChunk> fused, Map<String, Chunk> chunkById,
                                         boolean selfHealing) {
        List<FusedChunk> live = new ArrayList<>(fused.size());
        List<String> orphans = new ArrayList<>();
        for (FusedChunk candidate : fused) {
            if (chunkById.containsKey(candidate.getChunkId())) {
                live.add(candidate);
            } else {
                orphans.add(candidate.getChunkId());
            }
        }
        if (orphans.isEmpty()) {
            return live;
        }
        if (!selfHealing) {
            log.info("snapshot hits without a fact source row dropped without engine cleanup, kbId={}, count={}",
                    kbId, orphans.size());
            return live;
        }
        log.info("engine hits without a live fact source row, kbId={}, count={}", kbId, orphans.size());
        engineChunkCleaner.removeAsync(kbId, orphans);
        return live;
    }

    /**
     * Builds the applied parameter summary.
     *
     * @param usedQuery          query the recall stage ran with
     * @param orderingMode       strategy that produced the final ordering, which on a merged call is the
     *                           cross base one rather than the configured in base strategy
     * @param thresholdAppliedOn score the threshold acted on
     * @param routedKbIds        bases this call searched
     * @return applied summary
     */
    private AppliedInfo applied(String usedQuery, FusionMode orderingMode, String thresholdAppliedOn,
                                List<String> routedKbIds) {
        return AppliedInfo.builder()
                .rewriteUsedQuery(usedQuery)
                .fusionMode(orderingMode.code())
                .thresholdAppliedOn(thresholdAppliedOn)
                .routedKbIds(routedKbIds)
                .build();
    }

    private void addMarker(List<String> degraded, String marker) {
        if (marker != null && !degraded.contains(marker)) {
            degraded.add(marker);
        }
    }
}
