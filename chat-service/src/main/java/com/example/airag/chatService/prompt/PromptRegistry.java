package com.example.airag.chatService.prompt;

import com.example.airag.chatService.config.AppProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Prompt 模板注册表：把 prompt 从 Java 常量变成可编辑的资产。
 * <p>
 * 为什么需要它：M1 阶段会有 6 个模板 × 若干版本，写在代码里改一个字都要重新打包；
 * 外置之后可以「改文件 + POST /api/prompt/reload」当场生效，迭代速度完全不同。
 * <p>
 * 双来源设计（关键）：
 * 1. 打包在 jar 里的 classpath:prompts/*.md 是"出厂默认"；
 * 2. 启动时如果外置目录不存在，就把出厂默认**落到磁盘**；
 * 3. 之后一律从外置目录读。
 * 这样 jar 可以独立运行（不依赖外部目录），同时改磁盘文件能热生效。
 * <p>
 * 目录位置由 app.rag.prompt-dir 决定（默认 D:/file/konwledge/prompts），
 * 不再写死 ./prompts：模板属于"资料"，不属于"代码仓"。
 */
@Component
public class PromptRegistry {

    /** 模板占位符：{{name}}，name 允许字母数字下划线点横线 */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_.\\-]+)\\s*}}");

    private static final Logger log = LoggerFactory.getLogger(PromptRegistry.class);

    /** 运行期读取目录：外置、可直接编辑 */
    private final Path externalDir;

    /** key -> 模板正文，key 是文件名去掉 .md，例如 answer.system.zh.v1 */
    private final Map<String, String> templates = new ConcurrentHashMap<>();

    public PromptRegistry(AppProperties props) {
        this.externalDir = Path.of(props.rag().promptDir());
    }

    @PostConstruct
    public void init() {
        try {
            // 每次都尝试补齐，而不是"目录存在就跳过"：
            // 否则升级版本后新增的模板（比如 router.zh.v1）不会出现在外置目录，
            // 程序却在 jar 里找得到 classpath 资源——那种"本地跑得动、现场少文件"的错最难查。
            materializeFromClasspath();
            reload();
        } catch (Exception e) {
            // 模板是核心依赖，加载失败就不该让应用"带病启动"
            throw new IllegalStateException("prompt 模板初始化失败：" + e.getMessage(), e);
        }
    }

    /** 把 jar 内的出厂模板复制到外置目录（已存在的文件不覆盖，避免抹掉用户改动） */
    private void materializeFromClasspath() throws IOException {
        Files.createDirectories(externalDir);
        var resolver = new PathMatchingResourcePatternResolver();
        Resource[] resources = resolver.getResources("classpath*:prompts/*.md");
        int copied = 0;
        for (Resource r : resources) {
            String name = r.getFilename();
            if (name == null) continue;
            Path target = externalDir.resolve(name);
            if (Files.exists(target)) continue;
            try (InputStream in = r.getInputStream()) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                copied++;
            }
        }
        log.info("prompt templates materialized to {}: {} files", externalDir.toAbsolutePath(), copied);
    }

    /** 全量重载。改成 synchronized：reload 期间读到的 map 必须是完整的一批，不能半新半旧 */
    public synchronized int reload() {
        Map<String, String> next = new HashMap<>();
        try (var files = Files.list(externalDir)) {
            List<Path> md = files.filter(p -> p.getFileName().toString().endsWith(".md")).toList();
            for (Path p : md) {
                String name = p.getFileName().toString();
                next.put(name.substring(0, name.length() - 3), Files.readString(p, StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取 prompt 目录失败：" + externalDir.toAbsolutePath(), e);
        }
        if (next.isEmpty()) {
            throw new IllegalStateException("prompt 目录为空，至少需要一个模板：" + externalDir.toAbsolutePath());
        }
        templates.clear();
        templates.putAll(next);
        log.info("prompts loaded ({}): {}", templates.size(), keys());
        return templates.size();
    }

    public String get(String key) {
        String tpl = templates.get(key);
        if (tpl == null) {
            throw new IllegalArgumentException("prompt 不存在：" + key + "，可用：" + keys());
        }
        return tpl;
    }

    /**
     * 变量替换。占位符用 {{name}} 而不是 {name}：
     * Spring AI 自己的 PromptTemplate 也认 {}，混用会让 {{context}} 被当成变量 "context" 解析而失败。
     *
     * <p>两个约束，都是踩过坑才加的：
     * <ol>
     *   <li><b>只校验模板本身</b>，不在渲染结果里找残留 {{。检索到的正文/用户提问里完全可能
     *       出现 {{x}} 这类字面量（知识库里有讲模板语法的文档就会这样），渲染后再检查会把
     *       正常请求判成"没传变量"，整条问答直接失败。</li>
     *   <li><b>单遍替换</b>：一次扫描把占位符换掉，不再逐个 key 做 String.replace。
     *       否则某个变量的值里恰好含 {{question}} 时会被二次替换，等于让人能注入模板。</li>
     * </ol>
     */
    public String render(String key, Map<String, Object> vars) {
        String tpl = get(key);
        Map<String, Object> v = vars == null ? Map.of() : vars;

        Matcher check = PLACEHOLDER.matcher(tpl);
        while (check.find()) {
            String name = check.group(1);
            if (!v.containsKey(name)) {
                throw new IllegalStateException("prompt 缺少变量：" + key
                        + " -> {{" + name + "}}，已传入 " + v.keySet());
            }
        }

        Matcher m = PLACEHOLDER.matcher(tpl);
        StringBuilder sb = new StringBuilder(tpl.length() + 1024);
        while (m.find()) {
            Object val = v.get(m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(val == null ? "" : String.valueOf(val)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public List<String> keys() {
        return templates.keySet().stream().sorted(Comparator.naturalOrder()).toList();
    }

    /** 从 key 尾部解析版本号，如 answer.system.zh.v1 -> v1；解析不到返回 "-" */
    public static String versionOf(String key) {
        int i = key.lastIndexOf(".v");
        return i < 0 ? "-" : key.substring(i + 1);
    }
}