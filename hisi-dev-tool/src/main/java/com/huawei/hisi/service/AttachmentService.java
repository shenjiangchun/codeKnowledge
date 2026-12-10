package com.huawei.hisi.service;

import com.huawei.hisi.repository.IssueRepository;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

/**
 * 附件存储（v7.0 M1.5）：文件落 `~/.hisi-devtool/attachments/{projectId}/{uuid}_{name}`，
 * 数据库只存元数据（名称/大小/路径/MIME/上传者），不存 blob。
 */
@Service
public class AttachmentService {

    private final IssueRepository issueRepository;
    private final Path attachmentsRoot;

    public AttachmentService(IssueRepository issueRepository) {
        this.issueRepository = issueRepository;
        this.attachmentsRoot = Paths.get(System.getProperty("user.home"), ".hisi-devtool", "attachments");
    }

    public IssueRepository.Attachment store(MultipartFile file, String projectId, Long issueId,
                                            String uploader) throws IOException {
        String original = file.getOriginalFilename() == null ? "file" : file.getOriginalFilename();
        // 只取文件名段，防路径穿越
        String name = Paths.get(original).getFileName().toString();
        if (name.isBlank()) {
            name = "file";
        }
        Path dir = attachmentsRoot.resolve(projectId);
        Files.createDirectories(dir);
        Path target = dir.resolve(UUID.randomUUID() + "_" + name);
        file.transferTo(target.toAbsolutePath().toFile());
        return issueRepository.addAttachment(issueId, null, name, file.getSize(),
                target.toString(), file.getContentType(), uploader);
    }

    public Path resolvePath(String storedPath) {
        return Paths.get(storedPath);
    }

    public void deleteFile(String storedPath) {
        try {
            Files.deleteIfExists(Paths.get(storedPath));
        } catch (IOException e) {
            // 元数据已删，文件残留只记录
        }
    }
}
