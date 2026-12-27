package local.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.nio.file.Path;

@ConfigurationProperties("chat")
public record ChatProperties(String adminUsername, String adminPassword, Path historyDir,
        Path uploadDir, Path tempDir, long historyMaxBytes, long maxUploadBytes,
        int maxParallelUploads, int maxGroupMembers, boolean forceHistoryWrites) {}
