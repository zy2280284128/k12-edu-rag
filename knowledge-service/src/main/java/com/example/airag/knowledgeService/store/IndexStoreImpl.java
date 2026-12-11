package com.example.airag.knowledgeService.store;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.airag.knowledgeService.entity.KbChunk;
import com.example.airag.knowledgeService.entity.KbSource;
import com.example.airag.knowledgeService.mapper.KbChunkMapper;
import com.example.airag.knowledgeService.mapper.KbSourceMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 切片仓库实现：基于 MyBatis-Plus Mapper，替代原 JdbcTemplate 版。
 */
@Repository
public class IndexStoreImpl implements IndexStore {

    private static final Logger log = LoggerFactory.getLogger(IndexStoreImpl.class);

    private final KbChunkMapper chunkMapper;
    private final KbSourceMapper sourceMapper;
    private final ObjectMapper om;

    public IndexStoreImpl(KbChunkMapper chunkMapper, KbSourceMapper sourceMapper, ObjectMapper om) {
        this.chunkMapper = chunkMapper;
        this.sourceMapper = sourceMapper;
        this.om = om;
    }

    @Override
    @Transactional
    public synchronized List<String> replaceSource(String source, String hash, List<Chunk> newChunks) {
        List<String> removed = idsOf(source);
        chunkMapper.deleteBySource(source);
        sourceMapper.deleteBySource(source);
        for (Chunk c : newChunks) {
            chunkMapper.insert(KbChunk.builder()
                    .id(c.id()).source(c.source()).seq(c.seq()).text(c.text()).build());
        }
        sourceMapper.insert(KbSource.builder()
                .source(source).hash(hash).chunks(newChunks.size())
                .ids(json(newChunks.stream().map(Chunk::id).toList()))
                .updatedAt(Instant.now().toString())
                .build());
        return removed;
    }

    @Override
    @Transactional
    public synchronized List<String> removeSource(String source) {
        List<String> ids = idsOf(source);
        chunkMapper.deleteBySource(source);
        sourceMapper.deleteBySource(source);
        return ids;
    }

    @Override
    public SourceMeta metaOf(String source) {
        KbSource s = sourceMapper.selectBySource(source);
        if (s == null) return null;
        return new SourceMeta(s.getSource(), s.getHash(), s.getChunks(),
                parseIds(s.getIds()), s.getUpdatedAt());
    }

    @Override
    public List<Chunk> all() {
        return chunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery().orderByAsc(KbChunk::getSource, KbChunk::getSeq))
                .stream().map(IndexStoreImpl::toChunk).toList();
    }

    @Override
    public int totalChunks() {
        return chunkMapper.countChunks();
    }

    @Override
    public Map<String, Integer> documents() {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (Map<String, Object> row : chunkMapper.selectSourceCounts()) {
            Object n = row.get("chunks");
            m.put(String.valueOf(row.get("source")), n == null ? 0 : ((Number) n).intValue());
        }
        return m;
    }

    @Override
    @Transactional
    public synchronized List<String> clearAll() {
        List<String> ids = chunkMapper.selectAllIds();
        chunkMapper.delete(Wrappers.emptyWrapper());
        sourceMapper.delete(Wrappers.emptyWrapper());
        return ids;
    }

    @Override
    public Chunk chunkById(String id) {
        KbChunk c = chunkMapper.selectById(id);
        return c == null ? null : toChunk(c);
    }

    private List<String> idsOf(String source) {
        KbSource s = sourceMapper.selectBySource(source);
        return s == null ? List.of() : parseIds(s.getIds());
    }

    private static Chunk toChunk(KbChunk e) {
        return new Chunk(e.getId(), e.getSource(), e.getSeq(), e.getText());
    }

    private String json(List<String> ids) {
        try {
            return om.writeValueAsString(ids);
        } catch (Exception e) {
            throw new IllegalStateException("序列化 chunk id 失败", e);
        }
    }

    private List<String> parseIds(String s) {
        if (s == null || s.isBlank()) return List.of();
        try {
            return om.readValue(s, new TypeReference<>() {
            });
        } catch (Exception e) {
            log.warn("parse ids failed: {}", s);
            return List.of();
        }
    }
}
