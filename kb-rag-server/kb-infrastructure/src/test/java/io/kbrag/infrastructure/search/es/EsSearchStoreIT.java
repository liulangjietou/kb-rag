package io.kbrag.infrastructure.search.es;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.ElasticsearchTransport;
import io.kbrag.domain.config.KbProperties;
import io.kbrag.domain.model.ChunkRecord;
import io.kbrag.domain.model.FulltextQuery;
import io.kbrag.domain.model.IndexSpec;
import io.kbrag.domain.model.MetadataFilter;
import io.kbrag.domain.model.RetrievalFilter;
import io.kbrag.domain.model.ScoredChunk;
import io.kbrag.domain.model.VectorQuery;
import io.kbrag.infrastructure.config.ElasticsearchClientConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 在真实 Elasticsearch 上验证 BM25 与向量两个适配器。
 *
 * <p>默认跳过，设置 {@code ES_IT=true} 后运行；CI 的「Search engines」任务会在每个 PR 上执行。请指向可丢弃
 * 的实例，每个用例都会删除自己创建的索引：
 *
 * <pre>
 *   docker run -d -p 9200:9200 -e discovery.type=single-node -e xpack.security.enabled=false \
 *     docker.elastic.co/elasticsearch/elasticsearch:8.11.4
 *   ES_IT=true mvn -pl kb-infrastructure -am test -Dtest=EsSearchStoreIT -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 *
 * @author owlzhangfq@gmail.com
 */
@EnabledIfEnvironmentVariable(named = "ES_IT", matches = "true")
class EsSearchStoreIT {

    private static final int DIMENSION = 4;
    private static final String INDEX = "it_kb_probe_v1";
    private static final String SNAPSHOT = "it_kb_probe_s1";
    private static final String ALIAS = "it_kb_probe";
    private static final String KB_ID = "kb_it";
    private static final float[] VECTOR = {1, 0, 0, 0};

    private ElasticsearchTransport transport;
    private EsFulltextStore fulltext;
    private EsVectorStore vector;

    @BeforeEach
    void setUp() {
        KbProperties properties = new KbProperties();
        properties.getEs().setUri(System.getenv().getOrDefault("ES_IT_URI", "http://127.0.0.1:9200"));
        ElasticsearchClientConfig config = new ElasticsearchClientConfig();
        transport = config.elasticsearchTransport(properties);
        ElasticsearchClient client = config.elasticsearchClient(transport);
        EsIndexAdmin admin = new EsIndexAdmin(client, properties);
        fulltext = new EsFulltextStore(admin);
        vector = new EsVectorStore(admin);
        dropAll();
        fulltext.ensureIndex(IndexSpec.builder()
                .physicalIndexName(INDEX).aliasName(ALIAS).dimension(DIMENSION).schemaVersion("it").build());
    }

    @AfterEach
    void tearDown() throws Exception {
        dropAll();
        transport.close();
    }

    private void dropAll() {
        fulltext.dropIndex(SNAPSHOT);
        fulltext.dropIndex(INDEX);
    }

    @Test
    @DisplayName("同一份索引同时支持 BM25 与向量检索")
    void oneIndexServesBothRoutes() {
        fulltext.upsert(ALIAS, List.of(record("ck_1", "reimbursement policy"), record("ck_2", "holiday calendar")));

        assertEquals(List.of("ck_1"), bm25(ALIAS, "reimbursement", null));
        assertEquals(List.of("ck_1", "ck_2"), knn(ALIAS));
    }

    @Test
    @DisplayName("启停只改开关：忽略未入库的 id，且不擦除正文与向量")
    void updateEnabledIsPartialAndTolerant() {
        fulltext.upsert(ALIAS, List.of(record("ck_1", "reimbursement policy")));

        fulltext.updateEnabled(ALIAS, List.of("ck_missing", "ck_1"), false);
        assertTrue(bm25(ALIAS, "reimbursement", null).isEmpty());

        fulltext.updateEnabled(ALIAS, List.of("ck_1"), true);
        assertEquals(List.of("ck_1"), bm25(ALIAS, "reimbursement", null));
        assertEquals(List.of("ck_1"), knn(ALIAS));
    }

    @Test
    @DisplayName("改标签立即影响过滤，空集合表示清空")
    void updateTagIdsReplacesAndClearsTheTags() {
        fulltext.upsert(ALIAS, List.of(record("ck_1", "reimbursement policy")));

        fulltext.updateTagIds(ALIAS, List.of("ck_missing", "ck_1"), List.of("finance"));
        MetadataFilter tagged = MetadataFilter.builder().tagIds(List.of("finance")).build();
        assertEquals(List.of("ck_1"), bm25(ALIAS, "reimbursement", tagged));
        assertEquals(List.of("ck_1"), knn(ALIAS));

        fulltext.updateTagIds(ALIAS, List.of("ck_1"), List.of());
        assertTrue(bm25(ALIAS, "reimbursement", tagged).isEmpty());
        assertEquals(List.of("ck_1"), bm25(ALIAS, "reimbursement", null));
    }

    @Test
    @DisplayName("快照是独立副本，源索引删除分片不影响它")
    void snapshotSurvivesDeletionInTheSource() {
        fulltext.upsert(ALIAS, List.of(record("ck_1", "reimbursement policy")));
        fulltext.snapshotIndex(INDEX, SNAPSHOT);

        fulltext.delete(ALIAS, List.of("ck_1"));

        assertTrue(bm25(ALIAS, "reimbursement", null).isEmpty());
        assertEquals(List.of("ck_1"), bm25(SNAPSHOT, "reimbursement", null));
    }

    private List<String> bm25(String alias, String query, MetadataFilter metadata) {
        return ids(fulltext.searchBm25(alias, FulltextQuery.builder()
                .queryText(query).topK(10).filter(filter(metadata)).build()));
    }

    private List<String> knn(String alias) {
        return ids(vector.search(alias, VectorQuery.builder()
                .queryVector(VECTOR).topK(10).filter(filter(null)).build()));
    }

    private List<String> ids(List<ScoredChunk> hits) {
        return hits.stream().map(ScoredChunk::getChunkId).sorted().toList();
    }

    private RetrievalFilter filter(MetadataFilter metadata) {
        return RetrievalFilter.builder().kbId(KB_ID).enabledOnly(true).metadataFilter(metadata).build();
    }

    private ChunkRecord record(String chunkId, String content) {
        return ChunkRecord.builder().chunkId(chunkId).kbId(KB_ID).docId("doc_1").documentVersionId("dv_1")
                .chunkType("text").enabled(true).content(content).vector(VECTOR).build();
    }
}
