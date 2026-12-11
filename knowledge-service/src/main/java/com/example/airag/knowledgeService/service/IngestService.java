package com.example.airag.knowledgeService.service;

import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/** 入库服务接口：文档上传、解析切片、向量化、检索重建 */
public interface IngestService {

    /** 保存上传文件，返回安全文件名 */
    String saveUpload(MultipartFile file) throws IOException;

    /** 解析单个文件并入库 */
    IngestResult ingestFile(Path path, boolean force) throws IOException;

    /** 扫描 docs 目录增量入库 */
    void ingestDocsDir();

    /** 删除文档（含向量与可选源文件） */
    Map<String, Object> removeDocument(String name, boolean deleteFile);

    /** 清空索引 */
    int clear();

    int totalChunks();

    Map<String, Integer> documents();

    record IngestResult(String fileName, int chunks, String message, int totalInStore, boolean changed) {
    }
}
