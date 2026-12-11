package com.example.airag.knowledgeService.config;

import com.example.airag.knowledgeService.retrieval.HybridRetriever;
import com.example.airag.knowledgeService.service.IngestService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 启动后重建 BM25 内存索引（数据在 PostgreSQL，无需文件 load），并按 docs 目录增量入库。 */
@Configuration
public class StartupIngestConfig {

    private static final Logger log = LoggerFactory.getLogger(StartupIngestConfig.class);

    @Bean
    public ApplicationRunner knowledgeStartup(HybridRetriever retriever, IngestService ingestService,
                                              AppProperties props) {
        return args -> {
            retriever.refreshBm25();
            log.info("knowledge ready: {} chunks from PostgreSQL", ingestService.totalChunks());
            if (props.rag().autoIngestOnStartup()) {
                ingestService.ingestDocsDir();
            }
        };
    }
}
