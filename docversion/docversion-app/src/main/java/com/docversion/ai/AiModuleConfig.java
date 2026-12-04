package com.docversion.ai;

import com.docversion.ai.http.RemoteAiAnalyzer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.net.URI;
import java.time.Duration;

@Configuration
public class AiModuleConfig {
    @Bean
    public RemoteAiAnalyzer remoteAiAnalyzer(
            @Value("${docversion.ai.base-url:http://127.0.0.1:8060}") String url,
            @Value("${docversion.ai.connect-timeout-ms:3000}") long connectMs,
            @Value("${docversion.ai.request-timeout-ms:90000}") long requestMs) {
        if (requestMs < 1 || requestMs > 120000) throw new IllegalArgumentException("AI timeout must be 1..120000ms");
        return new RemoteAiAnalyzer(URI.create(url), Duration.ofMillis(connectMs),Duration.ofMillis(requestMs));
    }
}
