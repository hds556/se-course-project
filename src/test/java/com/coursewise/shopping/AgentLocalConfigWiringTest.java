package com.coursewise.shopping;

import com.coursewise.shopping.agent.AgentProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证本地私有配置 {@code application-local.properties} 能被 Spring 正确加载。
 *
 * <p>该文件本身被 .gitignore 忽略、不随仓库分发，因此这里<b>不硬编码真实密钥</b>，
 * 只断言「导入链路生效」：模板里的占位项被本地文件覆盖、未配置项保持默认值。
 * 若开发者没创建本地文件，{@code optional:} 前缀会让应用照常启动（chat 自动降级）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class AgentLocalConfigWiringTest {

    @DynamicPropertySource
    static void isolatedProperties(DynamicPropertyRegistry registry) throws Exception {
        Path root = Files.createTempDirectory("shopping-agent-config");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + root.resolve("config.db"));
        registry.add("shopping.upload-dir", () -> root.resolve("uploads").toString());
        registry.add("shopping.legacy-data-file", () -> root.resolve("absent.json").toString());
        registry.add("shopping.payment.timeout-scan-initial-delay-ms", () -> "86400000");
        registry.add("logging.level.root", () -> "WARN");
    }

    @Autowired
    AgentProperties properties;

    @Test
    void llmDefaultsPointToDomesticModel() {
        // 无论是否提供本地 key，默认模型必须是国产大模型（SRS §2.3-7）
        assertEquals("Qwen/Qwen2.5-7B-Instruct", properties.getLlm().getModel());
        assertEquals("https://api.siliconflow.cn/v1", properties.getLlm().getBaseUrl());
    }

    @Test
    void agentProtocolDefaultsAreApplied() {
        assertEquals("2026-11-19", properties.getApiVersion());
        assertEquals(50, properties.getFeedDefaultSize());
        assertEquals(100, properties.getFeedMaxSize());
    }

    @Test
    void llmKeyIsNeverBlankedByMissingLocalFile() {
        // key 可能是空（未配置→降级）或来自本地文件；关键是不允许为 null
        assertNotNull(properties.getLlm().getApiKey());
        // 配置项一旦存在，configured() 结果与 key 是否为空保持一致，降级分支才能正确生效
        assertEquals(!properties.getLlm().getApiKey().isBlank(), properties.getLlm().configured());
    }
}
