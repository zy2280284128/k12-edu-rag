package com.example.airag.chatService;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** 问答服务：路由改写、流式生成、Agent、会话与忠实度。 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class ChatApplication {
    public static void main(String[] args) {
        SpringApplication.run(ChatApplication.class, args);
    }
}
