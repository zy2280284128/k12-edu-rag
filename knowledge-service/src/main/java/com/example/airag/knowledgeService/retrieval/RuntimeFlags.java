package com.example.airag.knowledgeService.retrieval;

import com.example.airag.knowledgeService.config.AppProperties;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 运行期开关：hybrid / rerank。
 * <p>
 * 为什么不用 @ConfigurationProperties 直接读：消融实验要在同一个进程里跑四组配置，
 * 配置是"启动时冻结"的，必须有一层可变的运行期开关。
 * 默认值仍来自 yml，所以不传开关时行为不变。
 */
@Component
public class RuntimeFlags {

    private final AtomicBoolean hybrid;
    private final AtomicBoolean rerank;

    public RuntimeFlags(AppProperties props) {
        this.hybrid = new AtomicBoolean(props.rag().hybridEnabled());
        this.rerank = new AtomicBoolean(props.rag().rerankEnabled());
    }

    public boolean hybrid() {
        return hybrid.get();
    }

    public boolean rerank() {
        return rerank.get();
    }

    public void setHybrid(boolean v) {
        hybrid.set(v);
    }

    public void setRerank(boolean v) {
        rerank.set(v);
    }

    public void set(boolean hybridOn, boolean rerankOn) {
        hybrid.set(hybridOn);
        rerank.set(rerankOn);
    }
}
