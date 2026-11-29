package com.coursewise.shopping.aftersale;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Component
class AfterSaleImages {
    private static final long MAX_BYTES = 5L * 1024 * 1024;
    private final Path directory;

    AfterSaleImages(@Value("${shopping.upload-dir}") String uploads) {
        directory = Path.of(uploads).toAbsolutePath().normalize().resolve("after-sales");
    }

    record Validated(byte[] bytes, String extension) {}
    record Attachment(byte[] bytes, MediaType type) {}

    List<Validated> validate(List<MultipartFile> uploads) {
        if (uploads == null) return List.of();
        if (uploads.size() > 9) throw invalid("最多上传 9 张售后图片");
        var images = new ArrayList<Validated>(uploads.size());
        for (var upload : uploads) images.add(validate(upload));
        return images;
    }

    private Validated validate(MultipartFile upload) {
        if (upload.isEmpty() || upload.getSize() > MAX_BYTES) {
            throw invalid("每张售后图片须非空且不能超过 5 MB");
        }
        String filename = upload.getOriginalFilename();
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        String expected;
        if (lower.endsWith(".png")) expected = "png";
        else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) expected = "jpeg";
        else throw invalid("售后图片仅支持 JPG 或 PNG");
        try {
            byte[] bytes = upload.getBytes();
            try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = ImageIO.getImageReaders(stream);
                if (!readers.hasNext()) throw invalid("无法读取售后图片");
                var reader = readers.next();
                try {
                    reader.setInput(stream);
                    if (!expected.equalsIgnoreCase(reader.getFormatName())) {
                        throw invalid("图片内容与文件格式不一致");
                    }
                    long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                    if (pixels <= 0 || pixels > 40_000_000) throw invalid("图片分辨率超出支持范围");
                    if (reader.read(0) == null) throw invalid("无法读取售后图片");
                } finally {
                    reader.dispose();
                }
            }
            return new Validated(bytes, expected.equals("png") ? ".png" : ".jpg");
        } catch (IOException exception) {
            throw invalid("售后图片损坏或无法读取");
        }
    }

    String store(List<Validated> images) {
        if (images.isEmpty()) return "";
        var keys = new ArrayList<String>();
        var paths = new ArrayList<Path>();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    for (Path path : paths) {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException exception) {
                            org.slf4j.LoggerFactory.getLogger(AfterSaleImages.class)
                                    .warn("Failed to clean up rolled-back after-sale attachment {}", path.getFileName(), exception);
                        }
                    }
                }
            }
        });
        try {
            Files.createDirectories(directory);
            for (Validated image : images) {
                String key = UUID.randomUUID() + image.extension();
                Path path = directory.resolve(key);
                try (var stream = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)) {
                    paths.add(path);
                    stream.write(image.bytes());
                }
                keys.add(key);
            }
            return String.join(",", keys);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "售后图片保存失败", exception);
        }
    }

    Attachment load(String keys, int index) {
        List<String> names = keys(keys);
        if (index < 0 || index >= names.size()) throw missing();
        String name = names.get(index);
        if (!name.matches("[a-f0-9-]{36}\\.(jpg|png)")) throw missing();
        try {
            return new Attachment(Files.readAllBytes(directory.resolve(name)),
                    name.endsWith(".png") ? MediaType.IMAGE_PNG : MediaType.IMAGE_JPEG);
        } catch (IOException exception) {
            throw missing();
        }
    }

    static List<String> keys(String value) {
        return value.isEmpty() ? List.of() : List.of(value.split(","));
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "售后图片不存在");
    }
}
