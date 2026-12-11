package com.example.airag.knowledgeService;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** 知识服务：文档入库、切片索引、向量检索、分类管理。当前项目主体改造而来。 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class KnowledgeApplication {
    public static void main(String[] args) {
        SpringApplication.run(KnowledgeApplication.class, args);
    }
}
