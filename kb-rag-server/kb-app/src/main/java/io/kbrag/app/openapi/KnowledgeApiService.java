package io.kbrag.app.openapi;

import io.kbrag.app.appcenter.AppService;
import io.kbrag.app.appcenter.AppVersionService;
import io.kbrag.app.auth.AccessGuard;
import io.kbrag.app.chat.AnswerGenerationService;
import io.kbrag.app.config.AsyncConfig;
import io.kbrag.app.insight.SearchInsightService;
import io.kbrag.app.metrics.KbMetrics;
import io.kbrag.app.retrieval.RetrievalCommand;
import io.kbrag.app.retrieval.RetrievalIndexOverride;
import io.kbrag.app.retrieval.RetrievalNodeView;
import io.kbrag.app.retrieval.RetrievalService;
import io.kbrag.app.retrieval.SearchOutcome;
import io.kbrag.common.api.ErrorCode;
import io.kbrag.common.context.RequestIdHolder;
import io.kbrag.common.exception.BizException;
import io.kbrag.domain.entity.App;
import io.kbrag.domain.entity.AppVersion;
import io.kbrag.domain.enums.AppVersionStatus;
import io.kbrag.domain.enums.InsightSource;
import io.kbrag.domain.enums.TargetStage;
import io.kbrag.domain.model.AppConfigSnapshot;
import io.kbrag.domain.model.AppIndexSnapshot;
import io.kbrag.domain.model.AppRoutingConfig;
import io.kbrag.domain.model.ChatCancellation;
import io.kbrag.domain.model.EmployeeRunTarget;
import io.kbrag.domain.model.KbRef;
import io.kbrag.domain.model.KbRetrievalConfig;
import io.kbrag.domain.service.ContentBudgetTrimmer;
import io.kbrag.domain.service.RequestOverridePolicy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

/**
 * The open API's search and chat orchestration, requirement section 4.8.
 *
 * <p><b>The version snapshot decides, the request may only narrow.</b> Every retrieval parameter comes from
 * the frozen configuration of the application version that serves the call; the four white listed overrides
 * shape the response and nothing else. That is what makes a release gate verdict true for the traffic actually
 * served, and it is why an attempt to override anything else is rejected instead of ignored.
 *
 * <p><b>The retrieval pipeline is reused, not re-implemented.</b> Both endpoints go through
 * {@link RetrievalService}, so the open API cannot drift away from the console's debug page, and both report
 * the same {@code RetrievalNode} schema - the search's {@code nodes} and the chat's {@code references} are
 * literally the same objects.
 *
 * <p><b>Every call is audited, including the rejected ones.</b> The audit row is written after completion and
 * off the request thread; a scope violation produces a row carrying its error code, because an unauthorised
 * call is exactly what an audit trail exists to show.
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeApiService {

    private static final String CHAT_CANCELLED = "CHAT_CANCELLED";

    private final AppService appService;
    private final AppVersionService appVersionService;
    private final RetrievalService retrievalService;
    private final AnswerGenerationService answerGenerationService;
    private final ContentBudgetTrimmer contentBudgetTrimmer;
    private final RequestOverridePolicy requestOverridePolicy;
    private final ApiAuditService apiAuditService;
    private final SearchInsightService searchInsightService;
    private final KbMetrics kbMetrics;

    /**
     * 员工会话复用检索与生成管线，执行对象由会话接受时捕获，当前授权由员工执行服务负责。
     * 检索回调必须完成证据持久化和当前权限重验后才返回；本方法不发送 done，由账本提交终态后发送。
     */
    public KnowledgeCallResult employeeStream(EmployeeRunTarget captured, KnowledgeCallCommand command,
                                               java.util.function.Consumer<KnowledgeCallResult> onRetrieved,
                                               java.util.function.Consumer<String> onDelta,
                                               ChatCancellation cancellation) {
        cancellation.throwIfCancelled();
        AppVersion version = new AppVersion();
        version.setAppId(captured.appId());
        version.setAppVersionId(captured.appVersionId());
        version.setVersion(captured.appVersion());
        version.setConfig(captured.config());
        version.setIndexSnapshots(captured.indexSnapshots());
        version.setVisibleVersionIds(captured.visibleVersionIds());
        ResolvedTarget target = new ResolvedTarget(version, appVersionService.parseConfig(version),
                TargetStage.RELEASE, captured.snapshotBound(), captured.snapshotBound());
        KnowledgeCallResult retrieved = retrieve(target, command);
        cancellation.throwIfCancelled();
        onRetrieved.accept(retrieved);
        cancellation.throwIfCancelled();
        streamGenerate(target, command, retrieved.getNodes(), onDelta, cancellation);
        cancellation.throwIfCancelled();
        return retrieved;
    }

    /** 列出当前 API Key 授权范围内且存在正式发布版的应用清单，供 MCP Agent 自举发现 app_id。 */
    public List<AuthorizedAppView> listAuthorizedApps(ApiKeyPrincipal principal) {
        List<App> apps = appService.list();
        List<AuthorizedAppView> result = new ArrayList<>();
        for (App app : apps) {
            if (principal.getTenantId() != null && app.getTenantId() != null
                    && !principal.getTenantId().equals(app.getTenantId())) {
                continue;
            }
            if (!principal.unrestricted() && !principal.getAppScope().contains(app.getAppId())) {
                continue;
            }
            try {
                AppVersion released = appVersionService.resolveForCall(app.getAppId(), null);
                result.add(new AuthorizedAppView(app.getAppId(), app.getName(),
                        app.getDescription(), released.getVersion()));
            } catch (BizException ignored) {
                // 未发布正式版的应用不可调用，不向外部 Agent 暴露。
            }
        }
        return result;
    }

    /** 外部 Agent 可调用应用摘要。 */
    public record AuthorizedAppView(String appId, String name, String description, String releasedVersion) { }

    /**
     * Runs one open search call.
     *
     * @param principal authenticated caller
     * @param command   call parameters
     * @return nodes, degradation markers and the version that served the call
     */
    public KnowledgeCallResult search(ApiKeyPrincipal principal, KnowledgeCallCommand command) {
        long startedAt = System.currentTimeMillis();
        try {
            ResolvedTarget target = resolve(principal, command);
            KnowledgeCallResult result = retrieve(target, command);
            insight(command, result, startedAt);
            audit(principal, command, target, result, startedAt, ApiAuditService.ENDPOINT_SEARCH);
            return result;
        } catch (BizException e) {
            auditRejection(principal, command, startedAt, e, ApiAuditService.ENDPOINT_SEARCH);
            throw e;
        }
    }

    /**
     * Runs one open chat call without streaming.
     *
     * @param principal authenticated caller
     * @param command   call parameters
     * @return answer, references, degradation markers and the version that served the call
     */
    public KnowledgeCallResult chat(ApiKeyPrincipal principal, KnowledgeCallCommand command) {
        long startedAt = System.currentTimeMillis();
        try {
            ResolvedTarget target = resolve(principal, command);
            KnowledgeCallResult retrieved = retrieve(target, command);
            insight(command, retrieved, startedAt);
            String answer = generate(target, command, retrieved.getNodes());
            KnowledgeCallResult result = withAnswer(retrieved, answer);
            audit(principal, command, target, result, startedAt, ApiAuditService.ENDPOINT_CHAT);
            return result;
        } catch (BizException e) {
            auditRejection(principal, command, startedAt, e, ApiAuditService.ENDPOINT_CHAT);
            throw e;
        }
    }

    /**
     * Runs one open chat call as a stream.
     *
     * <p>Event order is fixed: the generated pieces, then the references, then exactly one terminal event. A
     * failure after the first delta still terminates with {@code error} rather than {@code done}, so a client
     * never treats a truncated answer as a complete one.
     *
     * @param principal authenticated caller
     * @param command   call parameters
     * @param listener  receiver of the stream
     */
    public void chatStream(ApiKeyPrincipal principal, KnowledgeCallCommand command,
                           ChatStreamListener listener) {
        long startedAt = System.currentTimeMillis();
        try {
            listener.cancellation().throwIfCancelled();
            ResolvedTarget target = resolve(principal, command);
            KnowledgeCallResult retrieved = retrieve(target, command);
            listener.cancellation().throwIfCancelled();
            insight(command, retrieved, startedAt);
            streamGenerate(target, command, retrieved.getNodes(), listener::onDelta, listener.cancellation());
            listener.cancellation().throwIfCancelled();
            listener.onReferences(retrieved.getNodes());
            listener.onDone(RequestIdHolder.get(), retrieved.getDegraded(), retrieved.routedKbIds());
            audit(principal, command, target, retrieved, startedAt, ApiAuditService.ENDPOINT_CHAT);
        } catch (CancellationException e) {
            auditCancelled(principal, command, startedAt);
            listener.onError(CHAT_CANCELLED, "生成已停止");
        } catch (BizException e) {
            auditRejection(principal, command, startedAt, e, ApiAuditService.ENDPOINT_CHAT);
            listener.onError(e.getErrorCode().name(), e.getMessage());
        } catch (Exception e) {
            log.error("open chat stream failed, errorCode={}, appId={}",
                    ErrorCode.INTERNAL_ERROR, command.getAppId(), e);
            auditRejection(principal, command, startedAt,
                    new BizException(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.getDefaultMessage()),
                    ApiAuditService.ENDPOINT_CHAT);
            listener.onError(ErrorCode.INTERNAL_ERROR.name(), ErrorCode.INTERNAL_ERROR.getDefaultMessage());
        }
    }

    /**
     * Runs a streamed chat call off the request thread.
     *
     * <p>Needed because the transport hands back a stream handle and only then starts writing to it: running the
     * generation on the request thread would collect every event first and deliver them together, which is a
     * stream in shape only.
     *
     * @param principal authenticated caller
     * @param command   call parameters
     * @param listener  receiver of the stream
     */
    @Async(AsyncConfig.CHAT_STREAM_EXECUTOR)
    public void chatStreamAsync(ApiKeyPrincipal principal, KnowledgeCallCommand command,
                                ChatStreamListener listener) {
        chatStream(principal, command, listener);
    }

    /**
     * Runs a streamed console preview off the request thread.
     *
     * @param appId        application business id
     * @param appVersionId version to preview, {@code null} takes the newest one
     * @param command      call parameters
     * @param listener     receiver of the stream
     */
    @Async(AsyncConfig.CHAT_STREAM_EXECUTOR)
    public void previewStreamAsync(String appId, String appVersionId, KnowledgeCallCommand command,
                                   ChatStreamListener listener) {
        try {
            preview(appId, appVersionId, command, listener);
        } catch (CancellationException e) {
            log.info("chat preview cancelled, appId={}", appId);
            listener.onError(CHAT_CANCELLED, "生成已停止");
        } catch (BizException e) {
            listener.onError(e.getErrorCode().name(), e.getMessage());
        } catch (Exception e) {
            log.error("chat preview stream failed, errorCode={}, appId={}",
                    ErrorCode.INTERNAL_ERROR, appId, e);
            listener.onError(ErrorCode.INTERNAL_ERROR.name(), ErrorCode.INTERNAL_ERROR.getDefaultMessage());
        }
    }

    /**
     * Console side chat preview, requirement section 7 "question answering debug page".
     *
     * <p>Reuses the exact orchestration of the open endpoint - resolution of the snapshot, prompt assembly,
     * generation - so what an operator previews is what an external agent receives. It differs in two ways
     * only, both of them deliberate: it is reached through the console's own authentication instead of an API
     * key, and it may target a version that is not released yet, since previewing a draft is the point.
     *
     * @param appId        application business id
     * @param appVersionId version to preview, {@code null} takes the newest version of the application
     * @param command      call parameters, {@code appId} and {@code appVersion} ignored
     * @param listener     stream receiver, {@code null} for a non streamed preview
     * @return result; {@code answer} is {@code null} when a listener consumed the stream instead
     */
    public KnowledgeCallResult preview(String appId, String appVersionId, KnowledgeCallCommand command,
                                       ChatStreamListener listener) {
        PreviewTiming timing = new PreviewTiming();
        ChatCancellation cancellation = listener == null ? ChatCancellation.NONE : listener.cancellation();
        KnowledgeCallResult result;
        try {
            cancellation.throwIfCancelled();
            appService.require(appId);
            AppVersion version = previewVersion(appId, appVersionId);
            // 预览使用所选版本的配置和当前语料，已发布版本也不改为冻结语料。
            ResolvedTarget target = new ResolvedTarget(version, appVersionService.parseConfig(version),
                    TargetStage.of(version.getStatus()), false);
            requestOverridePolicy.validate(forbiddenKeysOf(command));
            timing.start(ChatDiagnostics.Stage.RETRIEVAL);
            KnowledgeCallResult retrieved = retrieve(target, command, timing);
            cancellation.throwIfCancelled();
            timing.start(ChatDiagnostics.Stage.GENERATION);
            if (listener == null) {
                result = withAnswer(retrieved, generate(target, command, retrieved.getNodes()));
            } else {
                streamGenerate(target, command, retrieved.getNodes(), delta -> {
                    timing.onDelta(delta);
                    listener.onDelta(delta);
                }, cancellation);
                cancellation.throwIfCancelled();
                result = retrieved;
            }
        } catch (RuntimeException failure) {
            if (listener != null) {
                listener.onDiagnostics(timing.finish(failure instanceof CancellationException
                        ? ChatDiagnostics.Outcome.CANCELLED : ChatDiagnostics.Outcome.FAILED));
            }
            throw failure;
        }
        ChatDiagnostics diagnostics = timing.finish(ChatDiagnostics.Outcome.SUCCEEDED);
        if (listener != null) {
            listener.onDiagnostics(diagnostics);
            listener.onReferences(result.getNodes());
            listener.onDone(RequestIdHolder.get(), result.getDegraded(), result.routedKbIds());
        }
        return result.toBuilder().diagnostics(diagnostics).build();
    }

    /**
     * Checks the console caller against every knowledge base a preview would retrieve from.
     *
     * <p>Callers have to invoke this on the request thread, which is why it is a separate method instead of the
     * first lines of {@link #preview}: the streamed preview runs on an executor, and the authenticated user
     * lives in a thread local that the executors' task decorator does not carry across - it propagates the
     * request id and nothing else. A check placed inside the preview would therefore find no user and wave the
     * call through, on exactly the transport the console uses by default.
     *
     * <p>An application naming a base outside the caller's scope is rejected rather than previewed against the
     * subset it may see. A preview exists to show what the release will answer; one that quietly dropped a base
     * would answer a question nobody asked and read as a retrieval problem.
     *
     * @param appId        application business id
     * @param appVersionId version to preview, {@code null} takes the newest one
     */
    public void requirePreviewKbAccess(String appId, String appVersionId) {
        appService.require(appId);
        List<KbRef> kbRefs = appVersionService.parseConfig(previewVersion(appId, appVersionId)).getKbRefs();
        if (CollectionUtils.isEmpty(kbRefs)) {
            // An unconfigured version names no base to authorise; the preview itself rejects it with the
            // message that actually explains what is missing.
            return;
        }
        Set<String> kbIds = new LinkedHashSet<>(kbRefs.size());
        for (KbRef ref : kbRefs) {
            kbIds.add(ref.kbId());
        }
        AccessGuard.requireKbAccess(kbIds);
    }

    /**
     * Picks the version a preview targets.
     *
     * @param appId        application business id
     * @param appVersionId requested version, {@code null} or blank takes the newest one
     * @return version to preview
     */
    private AppVersion previewVersion(String appId, String appVersionId) {
        AppVersion version = appVersionId == null || appVersionId.isBlank()
                ? appVersionService.requireNewest(appId)
                : appVersionService.require(appVersionId);
        // 版本守卫限定租户，这里再限定路径应用，防止同租户的其他应用配置被误用于本次预览。
        if (!appId.equals(version.getAppId())) {
            throw new BizException(ErrorCode.VERSION_NOT_FOUND, "应用版本不存在");
        }
        return version;
    }

    /**
     * Resolves the application, the authorisation and the serving version of one call.
     *
     * <p>The scope check runs before the application lookup: answering "this application does not exist" to a
     * caller that is not authorised for it would confirm or deny the existence of applications outside its
     * scope.
     *
     * @param principal authenticated caller
     * @param command   call parameters
     * @return resolved target
     */
    private ResolvedTarget resolve(ApiKeyPrincipal principal, KnowledgeCallCommand command) {
        principal.requireAccessTo(command.getAppId());
        requestOverridePolicy.validate(forbiddenKeysOf(command));
        appService.require(command.getAppId());
        AppVersion version = appVersionService.resolveForCall(command.getAppId(), command.getAppVersion());
        return new ResolvedTarget(version, appVersionService.parseConfig(version),
                TargetStage.of(version.getStatus()), snapshotBound(version));
    }

    /**
     * Decides whether a call is served out of the version's frozen index snapshot, requirement section 4.7.
     *
     * <p>Two conditions, both necessary. Only a <b>released</b> version serves a snapshot: a beta call against a
     * test version is a gradual rollout against the current corpus, and a test version has no snapshot anyway
     * since snapshots are created by the release. And only a version that actually <b>froze</b> one: a version
     * released before this milestone carries nothing, which is a historical data shape rather than a fault, so
     * it falls through to the live alias without a degradation marker.
     *
     * @param version version serving the call
     * @return {@code true} when the frozen snapshot is what this call must read
     */
    private boolean snapshotBound(AppVersion version) {
        return version.getStatus() == AppVersionStatus.RELEASED && version.hasIndexSnapshot();
    }

    /**
     * Runs the retrieval stage of one call against the frozen configuration.
     *
     * <p>The attached images travel raw into the retrieval command; {@code RetrievalService} owns the single
     * dispatch point that either embeds them into the multimodal route or folds their transcription into the
     * query, so the image degradation markers arrive inside the search outcome like any other route's.
     *
     * @param target  resolved application version
     * @param command call parameters, images included
     * @return result without an answer
     */
    private KnowledgeCallResult retrieve(ResolvedTarget target, KnowledgeCallCommand command) {
        return retrieve(target, command, null);
    }

    /** 预览显式接收同次检索的测量，其他调用不向响应或线程上下文添加诊断。 */
    private KnowledgeCallResult retrieve(ResolvedTarget target, KnowledgeCallCommand command, PreviewTiming timing) {
        AppConfigSnapshot snapshot = target.snapshot();
        List<KbRef> kbRefs = snapshot.getKbRefs();
        if (CollectionUtils.isEmpty(kbRefs)) {
            throw new BizException(ErrorCode.VERSION_NOT_PUBLISHED,
                    "应用版本未配置知识库，无法提供检索服务");
        }
        SearchOutcome outcome = retrievalService.search(kbRefs, toRetrievalCommand(snapshot, command, target));
        if (timing != null) {
            timing.recordRerank(outcome.getRerankTiming());
        }
        List<RetrievalNodeView> nodes = trim(outcome.getNodes(), command.getMaxContentLength());
        return KnowledgeCallResult.builder()
                .nodes(nodes)
                .degraded(outcome.getDegraded())
                .applied(outcome.getApplied())
                .appVersionId(target.version().getAppVersionId())
                .appVersion(target.version().getVersion())
                .targetStage(target.stage())
                .build();
    }

    /**
     * Maps the frozen snapshot plus the white listed overrides onto the retrieval command.
     *
     * <p>Note what is <em>not</em> read from the request: {@code recall_top_k}, the fusion strategy and its
     * parameters, the rerank and rewrite switches. They come from the snapshot alone, which is the whole
     * substance of the configuration freeze.
     *
     * @param snapshot frozen configuration
     * @param command  call parameters
     * @param target   resolved application version, read for the index snapshot binding
     * @return retrieval command
     */
    private RetrievalCommand toRetrievalCommand(AppConfigSnapshot snapshot, KnowledgeCallCommand command,
                                                ResolvedTarget target) {
        KbRetrievalConfig retrieval = snapshot.retrievalOrDefaults();
        AppRoutingConfig routing = snapshot.routingOrDefaults();
        return RetrievalCommand.builder()
                .strictSnapshot(target.strictSnapshot())
                .indexOverride(target.snapshotBound() ? indexOverridesOf(target.version()) : null)
                .visibleVersionIdsOverride(target.snapshotBound()
                        ? target.version().visibleVersionIdMap() : null)
                .routingEnabled(routing.isEnabled())
                .routingPrompt(routing.getPrompt())
                .query(command.getQuery())
                .images(command.getImages())
                .messages(command.getMessages() == null ? List.of() : command.getMessages())
                .recallTopK(retrieval.getRecallTopK())
                .topN(command.getTopN() != null ? command.getTopN() : retrieval.getTopN())
                .scoreThreshold(command.getScoreThreshold() != null
                        ? command.getScoreThreshold() : retrieval.getScoreThreshold())
                .fusionMode(retrieval.getFusionMode())
                .wVec(retrieval.getWVec())
                .rrfK(retrieval.getRrfK())
                .rerankEnabled(retrieval.getRerankEnabled())
                .rerankMode(retrieval.getRerankMode())
                .rerankWSemantic(retrieval.getRerankWSemantic())
                .rewriteEnabled(retrieval.getRewriteEnabled())
                .metadataFilter(command.getMetadataFilter())
                .build();
    }

    /**
     * Groups the frozen snapshots of a version into the per knowledge base index override.
     *
     * @param version released version carrying a snapshot
     * @return override per knowledge base id, bases without a usable snapshot left out
     */
    private Map<String, RetrievalIndexOverride> indexOverridesOf(AppVersion version) {
        Map<String, List<AppIndexSnapshot>> byKb = new LinkedHashMap<>();
        for (AppIndexSnapshot snapshot : version.indexSnapshotList()) {
            byKb.computeIfAbsent(snapshot.kbId(), key -> new ArrayList<>()).add(snapshot);
        }
        Map<String, RetrievalIndexOverride> overrides = new LinkedHashMap<>(byKb.size());
        byKb.forEach((kbId, snapshots) -> {
            RetrievalIndexOverride override = RetrievalIndexOverride.of(snapshots);
            if (override != null) {
                overrides.put(kbId, override);
            }
        });
        return overrides;
    }

    /**
     * Applies the content budget to a ranked node list.
     *
     * @param nodes            ranked nodes
     * @param maxContentLength budget in characters, {@code null} disables trimming
     * @return the kept prefix of the list
     */
    private List<RetrievalNodeView> trim(List<RetrievalNodeView> nodes, Integer maxContentLength) {
        if (CollectionUtils.isEmpty(nodes) || maxContentLength == null) {
            return nodes;
        }
        List<Integer> lengths = new ArrayList<>(nodes.size());
        for (RetrievalNodeView node : nodes) {
            lengths.add(node.getContent() == null ? 0 : node.getContent().length());
        }
        int keep = contentBudgetTrimmer.keepCount(lengths, maxContentLength);
        if (keep >= nodes.size()) {
            return nodes;
        }
        log.info("open api response trimmed to the content budget, budget={}, nodes={}, kept={}",
                maxContentLength, nodes.size(), keep);
        return nodes.subList(0, keep);
    }

    /**
     * Generates one answer.
     *
     * @param target resolved application version
     * @param command call parameters
     * @param nodes  retrieved material
     * @return generated answer
     */
    private String generate(ResolvedTarget target, KnowledgeCallCommand command,
                            List<RetrievalNodeView> nodes) {
        return answerGenerationService.generate(target.snapshot(), command.getQuery(), command.getMessages(), nodes);
    }

    /**
     * Generates one answer as a stream.
     *
     * @param target   resolved application version
     * @param command  call parameters
     * @param nodes    retrieved material
     * @param onDelta  receiver of the generated pieces
     */
    private void streamGenerate(ResolvedTarget target, KnowledgeCallCommand command,
                                List<RetrievalNodeView> nodes, java.util.function.Consumer<String> onDelta,
                                ChatCancellation cancellation) {
        answerGenerationService.stream(target.snapshot(), command.getQuery(), command.getMessages(), nodes,
                onDelta, cancellation);
    }

    /** 取消独立记录，避免把用户停止误报为内部错误或成功回答。 */
    private void auditCancelled(ApiKeyPrincipal principal, KnowledgeCallCommand command, long startedAt) {
        log.info("open chat cancelled, appId={}", command.getAppId());
        if (principal == null) {
            return;
        }
        apiAuditService.recordAsync(ApiAuditService.AuditRecord.builder()
                .keyId(principal.getKeyId()).appId(command.getAppId())
                .endpoint(ApiAuditService.ENDPOINT_CHAT).query(command.getQuery())
                .latencyMs((int) (System.currentTimeMillis() - startedAt))
                .errorCode(CHAT_CANCELLED).requestId(RequestIdHolder.get()).build());
    }

    private KnowledgeCallResult withAnswer(KnowledgeCallResult result, String answer) {
        return KnowledgeCallResult.builder()
                .nodes(result.getNodes())
                .answer(answer)
                .degraded(result.getDegraded())
                .applied(result.getApplied())
                .appVersionId(result.getAppVersionId())
                .appVersion(result.getAppVersion())
                .targetStage(result.getTargetStage())
                .build();
    }

    /**
     * Override keys of a call that are not on the white list.
     *
     * @param command call parameters
     * @return keys the policy has to reject, empty when the call only used white listed ones
     */
    private Set<String> forbiddenKeysOf(KnowledgeCallCommand command) {
        Set<String> presented = command.getPresentedOverrideKeys();
        if (CollectionUtils.isEmpty(presented)) {
            return Set.of();
        }
        Set<String> forbidden = new LinkedHashSet<>(presented);
        forbidden.removeAll(requestOverridePolicy.whitelist());
        return forbidden;
    }

    private void audit(ApiKeyPrincipal principal, KnowledgeCallCommand command, ResolvedTarget target,
                       KnowledgeCallResult result, long startedAt, String endpoint) {
        if (principal == null) {
            // The console preview has no API key and is covered by the console's own login audit; recording it
            // here would put management traffic into the statistics of external call volume.
            return;
        }
        apiAuditService.recordAsync(ApiAuditService.AuditRecord.builder()
                .keyId(principal.getKeyId())
                .appId(command.getAppId())
                .appVersionId(target == null ? null : target.version().getAppVersionId())
                .targetStage(target == null ? null : target.stage())
                .endpoint(endpoint)
                .query(digestQuery(command, result))
                .hitDocIds(result == null ? List.of() : docIdsOf(result.getNodes()))
                .latencyMs((int) (System.currentTimeMillis() - startedAt))
                .degraded(result == null ? List.of() : result.getDegraded())
                .overrideKeys(requestOverridePolicy.appliedKeys(command.getPresentedOverrideKeys()))
                .requestId(RequestIdHolder.get())
                .build());
    }

    private void auditRejection(ApiKeyPrincipal principal, KnowledgeCallCommand command, long startedAt,
                                BizException e, String endpoint) {
        if (principal == null) {
            return;
        }
        apiAuditService.recordAsync(ApiAuditService.AuditRecord.builder()
                .keyId(principal.getKeyId())
                .appId(command.getAppId())
                .endpoint(endpoint)
                .query(command.getQuery())
                .latencyMs((int) (System.currentTimeMillis() - startedAt))
                .overrideKeys(requestOverridePolicy.appliedKeys(command.getPresentedOverrideKeys()))
                .errorCode(e.getErrorCode().name())
                .requestId(RequestIdHolder.get())
                .build());
    }

    /**
     * The open API insight recording point, the M10 contract section 2.2.
     *
     * <p>Sits after a successful retrieval only: a rejected call never searched anything, so it belongs
     * to the audit trail and not to the content gap report. The query the ranking actually came from is
     * what gets digested - the same choice the audit row makes - which after the M14 image dispatch may be
     * an image transcription folded into the question. Chat calls record the counts of their retrieval
     * stage; the generated answer changes nothing about whether the corpus could serve the question.
     *
     * <p>Also the open API sampling point of the M13 search metric, which shares the insight's boundary
     * reasoning and adds what the insight row does not carry: the wall time since the call entered. For a
     * chat call that is the retrieval stage only, since this runs before the generation starts.
     *
     * @param command   call parameters as the caller expressed them
     * @param result    retrieval outcome of the call
     * @param startedAt epoch milliseconds the call entered the service at
     */
    private void insight(KnowledgeCallCommand command, KnowledgeCallResult result, long startedAt) {
        List<RetrievalNodeView> nodes = result.getNodes();
        int resultCount = CollectionUtils.isEmpty(nodes) ? 0 : nodes.size();
        kbMetrics.recordSearch(InsightSource.OPEN_API, System.currentTimeMillis() - startedAt,
                resultCount, result.getDegraded());
        searchInsightService.recordAsync(SearchInsightService.InsightRecord.builder()
                .source(InsightSource.OPEN_API)
                .kbIds(result.routedKbIds())
                .query(digestQuery(command, result))
                .resultCount(resultCount)
                .topScore(CollectionUtils.isEmpty(nodes) ? null : nodes.get(0).getScore())
                .degraded(result.getDegraded())
                .requestId(RequestIdHolder.get())
                // Who made the call, so the feedback endpoint can refuse a verdict on someone else's
                // retrieval; the request id alone is caller supplied and proves nothing.
                .appId(command.getAppId())
                .build());
    }

    /**
     * The query to store in the audit and insight rows: the one the ranking actually came from.
     *
     * <p>Prefers the effective query the pipeline reports back through the applied summary, since the M14
     * image dispatch may have folded an image transcription into it or the rewrite stage may have reshaped
     * it; falls back to the raw call query when no retrieval ran or the pipeline reported nothing.
     *
     * @param command call parameters as the caller expressed them
     * @param result  retrieval outcome, {@code null} when nothing was retrieved
     * @return query text for the trail
     */
    private String digestQuery(KnowledgeCallCommand command, KnowledgeCallResult result) {
        if (result != null && result.getApplied() != null
                && result.getApplied().getRewriteUsedQuery() != null) {
            return result.getApplied().getRewriteUsedQuery();
        }
        return command.getQuery();
    }

    private List<String> docIdsOf(List<RetrievalNodeView> nodes) {
        if (CollectionUtils.isEmpty(nodes)) {
            return List.of();
        }
        Set<String> docIds = new LinkedHashSet<>();
        for (RetrievalNodeView node : nodes) {
            if (node.getDocId() != null) {
                docIds.add(node.getDocId());
            }
        }
        return List.copyOf(docIds);
    }

    /**
     * The application version one call resolved to, with its parsed snapshot and stage.
     *
     * @param version       version row
     * @param snapshot      parsed configuration snapshot
     * @param stage         stage the version is in, the audit dimension
     * @param snapshotBound {@code true} when the retrieval must read this version's frozen index snapshot
     *                      instead of the live aliases
     */
    private record ResolvedTarget(AppVersion version, AppConfigSnapshot snapshot, TargetStage stage,
                                  boolean snapshotBound, boolean strictSnapshot) {
        private ResolvedTarget(AppVersion version, AppConfigSnapshot snapshot, TargetStage stage, boolean snapshotBound) {
            this(version, snapshot, stage, snapshotBound, false);
        }
    }
}
