// 文件职责：集中构建多人舞台缺包/缺文件提示文案与房主显示名兜底逻辑。
package com.shiroha.mmdskin.stage.client.playback;

import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class StageGuestFeedback {
    public static final String KEY_UNKNOWN_PLAYER = "gui.mmdskin.stage.unknown_player";
    public static final String KEY_INVALID_REQUEST = "message.mmdskin.stage.missing.invalid_request";
    public static final String KEY_MISSING_PACK = "message.mmdskin.stage.missing.pack";
    public static final String KEY_MISSING_MOTION_PACK = "message.mmdskin.stage.missing.motion_pack";
    public static final String KEY_MISSING_MOTION_FILES = "message.mmdskin.stage.missing.motion_files";
    public static final String KEY_NO_USABLE_DATA = "message.mmdskin.stage.missing.no_usable_data";
    public static final String KEY_PARTIAL_MISSING_PREFIX = "message.mmdskin.stage.missing.partial_prefix";
    public static final String KEY_PART_MOTION = "message.mmdskin.stage.missing.part_motion";
    public static final String KEY_PART_CAMERA = "message.mmdskin.stage.missing.part_camera";
    public static final String KEY_PART_AUDIO = "message.mmdskin.stage.missing.part_audio";
    public static final String KEY_RUNTIME_ERROR = "message.mmdskin.stage.missing.runtime_error";

    private static final String FALLBACK_UNKNOWN_PLAYER = "玩家 (%s)";
    private static final String FALLBACK_INVALID_REQUEST = "§c[多人舞台] 房主发送的舞台信息无效，无法开始播放。";
    private static final String FALLBACK_MISSING_PACK = "§c[多人舞台] 本地缺少房主舞台包「%s」，请放入 StageAnim 目录后重试。";
    private static final String FALLBACK_MISSING_MOTION_PACK = "§c[多人舞台] 本地缺少自选动作包「%s」（房主舞台包：%s）。";
    private static final String FALLBACK_MISSING_MOTION_FILES = "§c[多人舞台] 舞台包「%s」缺少动作文件：%s";
    private static final String FALLBACK_NO_USABLE_DATA = "§c[多人舞台] 舞台包「%s」没有可用的动作或镜头数据。";
    private static final String FALLBACK_PARTIAL_MISSING_PREFIX = "§e[多人舞台] 舞台包「%s」部分文件缺失：%s";
    private static final String FALLBACK_PART_MOTION = "动作[%s]";
    private static final String FALLBACK_PART_CAMERA = "镜头[%s]";
    private static final String FALLBACK_PART_AUDIO = "音频[%s]";
    private static final String FALLBACK_RUNTIME_ERROR = "§c[多人舞台] 舞台包「%s」播放启动失败。";
    private static final String FALLBACK_UNKNOWN_PACK = "未知舞台包";

    @FunctionalInterface
    public interface MessageResolver {
        String resolve(String key, String fallback, Object... args);
    }

    public enum IssueKind {
        INVALID_REQUEST,
        MISSING_PACK,
        MISSING_MOTION_PACK,
        MISSING_MOTION_FILES,
        NO_USABLE_DATA,
        MISSING_OPTIONAL_FILES,
        RUNTIME_ERROR
    }

    public record Diagnostic(
            IssueKind kind,
            String packName,
            String motionPackName,
            List<String> missingMotionFiles,
            String missingCameraFile,
            String missingAudioFile,
            String detail
    ) {
        public Diagnostic {
            missingMotionFiles = sanitizeList(missingMotionFiles);
            missingCameraFile = blankToNull(missingCameraFile);
            missingAudioFile = blankToNull(missingAudioFile);
            packName = blankToNull(packName);
            motionPackName = blankToNull(motionPackName);
            detail = blankToNull(detail);
        }

        public boolean hasMissingFiles() {
            return !missingMotionFiles.isEmpty() || missingCameraFile != null || missingAudioFile != null;
        }
    }

    private StageGuestFeedback() {
    }

    public static Diagnostic invalidRequest() {
        return new Diagnostic(IssueKind.INVALID_REQUEST, null, null, List.of(), null, null, null);
    }

    public static Diagnostic missingPack(String packName) {
        return new Diagnostic(IssueKind.MISSING_PACK, packName, null, List.of(), null, null, null);
    }

    public static Diagnostic missingMotionPack(String packName, String motionPackName) {
        return new Diagnostic(IssueKind.MISSING_MOTION_PACK, packName, motionPackName, List.of(), null, null, null);
    }

    public static Diagnostic missingMotionFiles(String packName, String motionPackName, List<String> missingFiles) {
        return new Diagnostic(IssueKind.MISSING_MOTION_FILES, packName, motionPackName, missingFiles, null, null, null);
    }

    public static Diagnostic noUsableData(String packName,
                                          List<String> missingMotionFiles,
                                          String missingCameraFile,
                                          String missingAudioFile) {
        return new Diagnostic(IssueKind.NO_USABLE_DATA, packName, null,
                missingMotionFiles, missingCameraFile, missingAudioFile, null);
    }

    public static Diagnostic missingOptionalFiles(String packName,
                                                  List<String> missingMotionFiles,
                                                  String missingCameraFile,
                                                  String missingAudioFile) {
        List<String> cleanMotion = sanitizeList(missingMotionFiles);
        String cleanCamera = blankToNull(missingCameraFile);
        String cleanAudio = blankToNull(missingAudioFile);
        if (cleanMotion.isEmpty() && cleanCamera == null && cleanAudio == null) {
            return null;
        }
        return new Diagnostic(IssueKind.MISSING_OPTIONAL_FILES, packName, null,
                cleanMotion, cleanCamera, cleanAudio, null);
    }

    public static Diagnostic runtimeError(String packName, String detail) {
        return new Diagnostic(IssueKind.RUNTIME_ERROR, packName, null, List.of(), null, null, detail);
    }

    public static String formatMessage(Diagnostic diagnostic, MessageResolver resolver) {
        MessageResolver effectiveResolver = resolver != null ? resolver : StageGuestFeedback::formatFallback;
        if (diagnostic == null) {
            return effectiveResolver.resolve(KEY_RUNTIME_ERROR, FALLBACK_RUNTIME_ERROR, FALLBACK_UNKNOWN_PACK);
        }

        String pack = diagnostic.packName() != null ? diagnostic.packName() : FALLBACK_UNKNOWN_PACK;
        return switch (diagnostic.kind()) {
            case INVALID_REQUEST -> effectiveResolver.resolve(KEY_INVALID_REQUEST, FALLBACK_INVALID_REQUEST);
            case MISSING_PACK -> effectiveResolver.resolve(KEY_MISSING_PACK, FALLBACK_MISSING_PACK, pack);
            case MISSING_MOTION_PACK -> effectiveResolver.resolve(
                    KEY_MISSING_MOTION_PACK,
                    FALLBACK_MISSING_MOTION_PACK,
                    diagnostic.motionPackName() != null ? diagnostic.motionPackName() : pack,
                    pack
            );
            case MISSING_MOTION_FILES -> {
                String targetPack = diagnostic.motionPackName() != null ? diagnostic.motionPackName() : pack;
                String filesText = String.join(", ", diagnostic.missingMotionFiles());
                yield effectiveResolver.resolve(
                        KEY_MISSING_MOTION_FILES,
                        FALLBACK_MISSING_MOTION_FILES,
                        targetPack,
                        filesText
                );
            }
            case NO_USABLE_DATA -> {
                String missingSummary = buildMissingPartsSummary(diagnostic, effectiveResolver);
                if (!missingSummary.isEmpty()) {
                    yield effectiveResolver.resolve(KEY_PARTIAL_MISSING_PREFIX, FALLBACK_PARTIAL_MISSING_PREFIX, pack, missingSummary);
                }
                yield effectiveResolver.resolve(KEY_NO_USABLE_DATA, FALLBACK_NO_USABLE_DATA, pack);
            }
            case MISSING_OPTIONAL_FILES -> {
                String missingSummary = buildMissingPartsSummary(diagnostic, effectiveResolver);
                if (missingSummary.isEmpty()) {
                    yield "";
                }
                yield effectiveResolver.resolve(KEY_PARTIAL_MISSING_PREFIX, FALLBACK_PARTIAL_MISSING_PREFIX, pack, missingSummary);
            }
            case RUNTIME_ERROR -> {
                String base = effectiveResolver.resolve(KEY_RUNTIME_ERROR, FALLBACK_RUNTIME_ERROR, pack);
                yield diagnostic.detail() != null ? base + " (" + diagnostic.detail() + ")" : base;
            }
        };
    }

    public static String resolveHostDisplayName(UUID hostUuid,
                                                String entityName,
                                                String playerInfoName,
                                                MessageResolver resolver) {
        String cleanEntityName = blankToNull(entityName);
        if (cleanEntityName != null) {
            return cleanEntityName;
        }
        String cleanPlayerInfoName = blankToNull(playerInfoName);
        if (cleanPlayerInfoName != null) {
            return cleanPlayerInfoName;
        }
        MessageResolver effectiveResolver = resolver != null ? resolver : StageGuestFeedback::formatFallback;
        return effectiveResolver.resolve(KEY_UNKNOWN_PLAYER, FALLBACK_UNKNOWN_PLAYER, shortUuid(hostUuid));
    }

    public static String shortUuid(UUID uuid) {
        if (uuid == null) {
            return "unknown";
        }
        String text = uuid.toString();
        return text.length() <= 8 ? text : text.substring(0, 8);
    }

    public static MessageResolver mcResolver() {
        return (key, fallback, args) -> Component.translatableWithFallback(key, fallback, args).getString();
    }

    public static MessageResolver fallbackResolver() {
        return StageGuestFeedback::formatFallback;
    }

    private static String buildMissingPartsSummary(Diagnostic diagnostic, MessageResolver resolver) {
        List<String> parts = new ArrayList<>();
        if (!diagnostic.missingMotionFiles().isEmpty()) {
            parts.add(resolver.resolve(
                    KEY_PART_MOTION,
                    FALLBACK_PART_MOTION,
                    String.join(", ", diagnostic.missingMotionFiles())
            ));
        }
        if (diagnostic.missingCameraFile() != null) {
            parts.add(resolver.resolve(KEY_PART_CAMERA, FALLBACK_PART_CAMERA, diagnostic.missingCameraFile()));
        }
        if (diagnostic.missingAudioFile() != null) {
            parts.add(resolver.resolve(KEY_PART_AUDIO, FALLBACK_PART_AUDIO, diagnostic.missingAudioFile()));
        }
        return String.join(" / ", parts);
    }

    private static String formatFallback(String key, String fallback, Object... args) {
        if (args == null || args.length == 0) {
            return fallback;
        }
        return String.format(fallback, args);
    }

    private static List<String> sanitizeList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        List<String> cleaned = new ArrayList<>(values.size());
        for (String value : values) {
            String trimmed = blankToNull(value);
            if (trimmed != null && !cleaned.contains(trimmed)) {
                cleaned.add(trimmed);
            }
        }
        return List.copyOf(cleaned);
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
