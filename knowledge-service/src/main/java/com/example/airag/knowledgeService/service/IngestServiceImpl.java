package com.example.airag.knowledgeService.service;

import com.example.airag.knowledgeService.config.AppProperties;
import com.example.airag.knowledgeService.retrieval.HybridRetriever;
import com.example.airag.knowledgeService.service.ingest.StructureSplitter;
import com.example.airag.knowledgeService.store.Chunk;
import com.example.airag.knowledgeService.store.IndexStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.core.io.FileSystemResource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class IngestServiceImpl implements IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestServiceImpl.class);

    private static final Set<String> ALLOWED_EXT = Set.of(
            "pdf", "docx", "doc", "pptx", "txt", "md", "markdown", "html", "csv"
    );

    private final VectorStore vectorStore;
    private final IndexStore indexStore;
    private final HybridRetriever retriever;
    private final AppProperties props;

    public IngestServiceImpl(VectorStore vectorStore, IndexStore indexStore,
                             HybridRetriever retriever, AppProperties props) {
        this.vectorStore = vectorStore;
        this.indexStore = indexStore;
        this.retriever = retriever;
        this.props = props;
    }

    @Override
    public String saveUpload(MultipartFile file) throws IOException {
        String originalName = file.getOriginalFilename();
        if (originalName == null || originalName.isBlank()) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        String safeName = sanitize(originalName);
        String ext = extOf(safeName);
        if (!ALLOWED_EXT.contains(ext)) {
            throw new IllegalArgumentException("不支持的文件类型 ." + ext
                    + "，可用：" + String.join(" / ", ALLOWED_EXT));
        }

        Path dir = Path.of(props.rag().docsDir());
        Files.createDirectories(dir);
        Path saved = dir.resolve(safeName);
        Path tmp = dir.resolve(safeName + ".uploading");
        try (var in = file.getInputStream()) {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
        }
        if (Files.exists(saved) && Files.size(saved) == Files.size(tmp)
                && Files.mismatch(saved, tmp) == -1L) {
            Files.deleteIfExists(tmp);
            log.info("upload identical to existing file, keep original: {}", safeName);
            return safeName;
        }
        try {
            Files.move(tmp, saved, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.debug("atomic move failed ({}), fallback to delete+move", e.toString());
            try {
                Files.deleteIfExists(saved);
                Files.move(tmp, saved, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException failed) {
                Files.deleteIfExists(tmp);
                throw new IOException("无法覆盖 docs 中的同名文件（可能正被其它程序占用）：" + safeName, failed);
            }
        }
        log.info("upload saved: {} ({} bytes)", safeName, Files.size(saved));
        return safeName;
    }

    @Override
    public IngestResult ingestFile(Path path, boolean force) throws IOException {
        String fileName = path.getFileName().toString();
        if (!ALLOWED_EXT.contains(extOf(fileName))) {
            return new IngestResult(fileName, 0, "不支持的文件类型，已跳过", indexStore.totalChunks(), false);
        }

        String hash = sha256(Files.readAllBytes(path));
        IndexStore.SourceMeta old = indexStore.metaOf(fileName);
        if (!force && old != null && old.hash().equals(hash)) {
            log.info("unchanged, skip: {} ({} chunks)", fileName, old.chunks());
            return new IngestResult(fileName, 0, "内容未变，跳过重建", indexStore.totalChunks(), false);
        }

        TikaDocumentReader reader = new TikaDocumentReader(new FileSystemResource(path));
        List<Document> rawDocs = reader.get();
        if (rawDocs.isEmpty()) {
            log.warn("no text extracted from {}, 可能是扫描版 PDF", fileName);
            return new IngestResult(fileName, 0, "未提取到文字（可能是扫描版 PDF）",
                    indexStore.totalChunks(), false);
        }

        List<String> texts;
        if ("structure".equalsIgnoreCase(props.rag().splitter())) {
            String full = rawDocs.stream().map(Document::getText)
                    .collect(Collectors.joining("\n\n"));
            texts = StructureSplitter.split(full, props.rag().chunkSize(), props.rag().chunkOverlap());
            if (texts.isEmpty()) texts = tokenSplit(rawDocs);
        } else {
            texts = tokenSplit(rawDocs);
        }
        if (texts.isEmpty()) {
            return new IngestResult(fileName, 0, "切片为空，未入库", indexStore.totalChunks(), false);
        }

        List<Chunk> newChunks = new ArrayList<>(texts.size());
        List<Document> docs = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            String id = UUID.randomUUID().toString();
            String text = texts.get(i);
            Map<String, Object> meta = new HashMap<>();
            meta.put("source", fileName);
            meta.put("chunkId", id);
            meta.put("seq", i);
            newChunks.add(new Chunk(id, fileName, i, text));
            docs.add(new Document(id, text, meta));
        }

        // 顺序不能反：先回滚旧向量，再写新片与向量，最后重建 BM25
        List<String> removed = indexStore.replaceSource(fileName, hash, newChunks);
        try {
            if (!removed.isEmpty()) {
                vectorStore.delete(removed);
                log.info("remove {} stale chunks of {}", removed.size(), fileName);
            }
            vectorStore.add(docs);
        } catch (RuntimeException e) {
            // 向量化/写入失败时必须回滚刚落库的切片，否则库里有片、向量库里没有，
            // 统计与 BM25 会把它算进去，检索却永远命中不到——这种"半成功"最难排查。
            // 回滚粒度是整篇：旧切片已在 replaceSource 里删掉，只能让该文档整体回到未入库状态。
            try {
                indexStore.removeSource(fileName);
                log.warn("vector write failed, rolled back chunks of {}", fileName);
            } catch (Exception rollbackErr) {
                log.error("rollback chunks failed for {}, 请手工清理该文档切片", fileName, rollbackErr);
            }
            retriever.refreshBm25();
            throw new IllegalStateException("向量化写入失败，已回滚《" + fileName + "》的切片：" + e.getMessage(), e);
        }
        retriever.refreshBm25();

        log.info("ingest done: file={}, chunks={}, total={}", fileName, docs.size(), indexStore.totalChunks());
        return new IngestResult(fileName, docs.size(), "入库成功", indexStore.totalChunks(), true);
    }

    private List<String> tokenSplit(List<Document> rawDocs) {
        TokenTextSplitter splitter = new TokenTextSplitter(
                props.rag().chunkSize(), props.rag().chunkOverlap(), 5, 10_000, true);
        return splitter.apply(rawDocs).stream().map(Document::getText).toList();
    }

    @Override
    public void ingestDocsDir() {
        Path dir = Path.of(props.rag().docsDir());
        if (!Files.isDirectory(dir)) {
            log.warn("docs dir not found: {}", dir.toAbsolutePath());
            return;
        }
        try (var stream = Files.list(dir)) {
            List<Path> files = stream.filter(Files::isRegularFile).sorted().toList();
            for (Path p : files) {
                if (!ALLOWED_EXT.contains(extOf(p.getFileName().toString()))) continue;
                if (p.getFileName().toString().startsWith("_")) continue;
                try {
                    IngestResult r = ingestFile(p, false);
                    log.info("scan {} -> {} ({})", p.getFileName(), r.chunks(), r.message());
                } catch (Exception e) {
                    log.error("scan ingest failed: {}", p.getFileName(), e);
                }
            }
        } catch (IOException e) {
            log.error("scan docs dir failed", e);
        }
    }

    @Override
    public Map<String, Object> removeDocument(String name, boolean deleteFile) {
        String safeName = sanitize(name);
        List<String> ids = indexStore.removeSource(safeName);
        if (!ids.isEmpty()) vectorStore.delete(ids);
        if (deleteFile) {
            try {
                Files.deleteIfExists(Path.of(props.rag().docsDir()).resolve(safeName));
            } catch (IOException e) {
                log.warn("delete source file failed: {}", safeName, e);
            }
        }
        retriever.refreshBm25();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", safeName);
        body.put("removedChunks", ids.size());
        body.put("totalChunks", indexStore.totalChunks());
        return body;
    }

    @Override
    public int clear() {
        List<String> all = indexStore.clearAll();
        if (!all.isEmpty()) vectorStore.delete(all);
        retriever.refreshBm25();
        log.info("index cleared, {} chunks removed", all.size());
        return all.size();
    }

    @Override
    public int totalChunks() {
        return indexStore.totalChunks();
    }

    @Override
    public Map<String, Integer> documents() {
        return indexStore.documents();
    }

    private static String sanitize(String name) {
        return Path.of(name).getFileName().toString().replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private static String extOf(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase();
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
