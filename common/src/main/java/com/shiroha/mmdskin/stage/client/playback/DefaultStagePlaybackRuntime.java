// 文件职责：协调本地与远端舞台播放资源、模型绑定和相机会话。
package com.shiroha.mmdskin.stage.client.playback;

import com.shiroha.mmdskin.bridge.NativePortAdapters;
import com.shiroha.mmdskin.bridge.runtime.NativeAnimationPort;
import com.shiroha.mmdskin.bridge.runtime.NativeStagePort;
import com.shiroha.mmdskin.config.PathConstants;
import com.shiroha.mmdskin.config.StageConfig;
import com.shiroha.mmdskin.config.StagePack;
import com.shiroha.mmdskin.stage.client.camera.MMDCameraController;
import com.shiroha.mmdskin.stage.client.playback.port.StageLocalModelBindingPort;
import com.shiroha.mmdskin.stage.client.playback.port.StagePlaybackRuntimePort;
import com.shiroha.mmdskin.stage.domain.model.StageDescriptor;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public final class DefaultStagePlaybackRuntime implements StagePlaybackRuntimePort {
    public static final DefaultStagePlaybackRuntime INSTANCE = new DefaultStagePlaybackRuntime();

    private static final Logger LOGGER = LogManager.getLogger();
    private static final float VMD_FPS = 30.0f;
    private static final NativeAnimationPort ANIMATIONS = NativePortAdapters.animation();
    private static final NativeStagePort STAGE = NativePortAdapters.stage();
    private static volatile StageLocalModelBindingPort defaultLocalModelBindingPort =
            mergedAnim -> StageLocalModelBindingPort.StageLocalModelBinding.empty();

    private volatile StageLocalModelBindingPort localModelBindingPort;
    private final AtomicReference<StageGuestFeedback.Diagnostic> lastGuestFailure = new AtomicReference<>();
    private volatile Consumer<StageGuestFeedback.Diagnostic> warningNotifier = DefaultStagePlaybackRuntime::sendChatWarning;

    private DefaultStagePlaybackRuntime() {
        resetCollaborators();
    }

    public synchronized void configureRuntimeCollaborators(StageLocalModelBindingPort localModelBindingPort) {
        DefaultStagePlaybackRuntime.defaultLocalModelBindingPort = java.util.Objects.requireNonNull(
                localModelBindingPort,
                "localModelBindingPort"
        );
        resetCollaborators();
    }

    synchronized void setCollaboratorsForTesting(StageLocalModelBindingPort localModelBindingPort) {
        this.localModelBindingPort = java.util.Objects.requireNonNull(localModelBindingPort, "localModelBindingPort");
    }

    synchronized void resetCollaborators() {
        this.localModelBindingPort = defaultLocalModelBindingPort;
        this.warningNotifier = DefaultStagePlaybackRuntime::sendChatWarning;
        this.lastGuestFailure.set(null);
    }

    public StageGuestFeedback.Diagnostic consumeLastGuestFailure() {
        return lastGuestFailure.getAndSet(null);
    }

    void setWarningNotifierForTesting(Consumer<StageGuestFeedback.Diagnostic> warningNotifier) {
        this.warningNotifier = java.util.Objects.requireNonNull(warningNotifier, "warningNotifier");
    }

    @Override
    public void enterStageSelection(boolean waitingForHost) {
        MMDCameraController controller = MMDCameraController.getInstance();
        controller.enterStageMode();
        controller.setWaitingForHost(waitingForHost);
    }

    @Override
    public void setWaitingForHost(boolean waitingForHost) {
        MMDCameraController.getInstance().setWaitingForHost(waitingForHost);
    }

    @Override
    public void exitStageSelection() {
        MMDCameraController controller = MMDCameraController.getInstance();
        controller.setWaitingForHost(false);
        if (controller.isInStageMode()) {
            controller.exitStageMode();
        }
    }

    @Override
    public void stopActivePlaybackForRemoteEnd() {
        MMDCameraController controller = MMDCameraController.getInstance();
        controller.setWaitingForHost(false);
        if (controller.isWatching()) {
            controller.exitWatchMode(false);
        } else if (controller.isInStageMode()) {
            controller.exitStageMode();
        }
    }

    @Override
    public void applyFrameSync(float frame) {
        MMDCameraController.getInstance().onFrameSync(frame);
    }

    @Override
    public void applyInitialFrameSync(float frame) {
        MMDCameraController controller = MMDCameraController.getInstance();
        controller.onFrameSync(frame);
        controller.syncAudioPosition(frame / VMD_FPS);
    }

    @Override
    public HostStartResult startHostPlayback(StagePack pack, boolean cinematicMode,
                                             float cameraHeightOffset, String selectedMotionFileName) {
        if (pack == null || !pack.hasMotionVmd()) {
            return HostStartResult.failed();
        }

        StageConfig config = StageConfig.getInstance();
        config.lastStagePack = pack.getName();
        config.cinematicMode = cinematicMode;
        config.cameraHeightOffset = cameraHeightOffset;
        config.save();

        StagePack.VmdFileInfo cameraFile = null;
        List<StagePack.VmdFileInfo> motionFiles = new ArrayList<>();
        for (StagePack.VmdFileInfo info : pack.getVmdFiles()) {
            if (info.hasCamera && cameraFile == null) {
                cameraFile = info;
            }
            if (info.hasBones || info.hasMorphs) {
                motionFiles.add(info);
            }
        }

        if (selectedMotionFileName != null && !selectedMotionFileName.isEmpty()) {
            motionFiles = motionFiles.stream()
                    .filter(info -> selectedMotionFileName.equals(info.name))
                    .collect(Collectors.toCollection(ArrayList::new));
        }

        if (motionFiles.isEmpty()) {
            LOGGER.warn("[舞台模式] 没有可用的动作 VMD");
            return HostStartResult.failed();
        }

        long mergedAnim = 0;
        long cameraAnim = 0;
        List<Long> tempHandles = new ArrayList<>();
        boolean started = false;
        try {
            mergedAnim = ANIMATIONS.loadAnimation(0, motionFiles.get(0).path);
            if (mergedAnim == 0) {
                LOGGER.error("[舞台模式] 动作 VMD 加载失败: {}", motionFiles.get(0).path);
                return HostStartResult.failed();
            }

            for (int i = 1; i < motionFiles.size(); i++) {
                long tempAnim = ANIMATIONS.loadAnimation(0, motionFiles.get(i).path);
                if (tempAnim != 0) {
                    tempHandles.add(tempAnim);
                    STAGE.mergeAnimation(mergedAnim, tempAnim);
                }
            }
            while (!tempHandles.isEmpty()) {
                long handle = tempHandles.remove(tempHandles.size() - 1);
                ANIMATIONS.deleteAnimation(handle);
            }

            if (cameraFile != null) {
                cameraAnim = ANIMATIONS.loadAnimation(0, cameraFile.path);
            }

            StageDescriptor sessionDescriptor = buildSessionDescriptor(pack, motionFiles, cameraFile);
            if (sessionDescriptor == null || !sessionDescriptor.isValid()) {
                LOGGER.warn("[舞台模式] 默认舞台描述构建失败");
                return HostStartResult.failed();
            }

            StageLocalModelBindingPort.StageLocalModelBinding localModelBinding = localModelBindingPort.bindLocalModel(mergedAnim);
            started = MMDCameraController.getInstance().startStage(
                    mergedAnim,
                    cameraAnim,
                    cinematicMode,
                    localModelBinding.modelHandle(),
                    localModelBinding.modelName(),
                    pack.getFirstAudioPath(),
                    cameraHeightOffset
            );
            if (!started) {
                LOGGER.warn("[舞台模式] 相机控制器启动失败，已释放动画句柄");
                return HostStartResult.failed();
            }

            StageDescriptor remoteDescriptor = buildRemoteStageDescriptor(sessionDescriptor, null);
            return HostStartResult.success(sessionDescriptor, remoteDescriptor);
        } catch (RuntimeException e) {
            if (started) {
                throw e;
            }
            LOGGER.error("[舞台模式] 启动主机播放失败，已释放动画句柄", e);
            return HostStartResult.failed();
        } finally {
            while (!tempHandles.isEmpty()) {
                long handle = tempHandles.remove(tempHandles.size() - 1);
                ANIMATIONS.deleteAnimation(handle);
            }
            if (!started) {
                cleanupHandles(mergedAnim, cameraAnim);
            }
        }
    }

    @Override
    public GuestStartResult startGuestPlayback(UUID hostUUID, StagePlaybackStartRequest request, boolean useHostCamera) {
        lastGuestFailure.set(null);
        if (request == null || request.descriptor() == null || !request.descriptor().isValid()) {
            lastGuestFailure.set(StageGuestFeedback.invalidRequest());
            return GuestStartResult.failed();
        }

        StageDescriptor effectiveDescriptor = request.descriptor().copy();
        String packName = effectiveDescriptor.getPackName();
        File hostStageDir = PathConstants.resolveChildSafe(PathConstants.getStageAnimDir(), packName);
        if (hostStageDir == null || !hostStageDir.exists() || !hostStageDir.isDirectory()) {
            LOGGER.warn("[多人舞台] 本地缺少舞台包: {}", packName);
            lastGuestFailure.set(StageGuestFeedback.missingPack(packName));
            return GuestStartResult.failed();
        }

        String motionPackName = request.motionPackName();
        File motionStageDir = resolveMotionStageDir(hostStageDir, motionPackName);
        if (motionStageDir == null) {
            lastGuestFailure.set(StageGuestFeedback.missingMotionPack(packName, motionPackName));
            return GuestStartResult.failed();
        }

        long mergedAnim = 0;
        long cameraAnim = 0;
        List<String> missingMotionFiles = new ArrayList<>();
        String missingCameraFile = null;
        String missingAudioFile = null;

        try {
            for (String motionFile : effectiveDescriptor.getMotionFiles()) {
                File motionFileOnDisk = PathConstants.resolveChildSafe(motionStageDir, motionFile);
                if (motionFileOnDisk == null || !motionFileOnDisk.exists() || !motionFileOnDisk.isFile()) {
                    LOGGER.warn("[多人舞台] 本地缺少动作文件: {}/{}", motionStageDir.getName(), motionFile);
                    missingMotionFiles.add(motionFile);
                    continue;
                }
                long tempAnim = ANIMATIONS.loadAnimation(0, motionFileOnDisk.getAbsolutePath());
                if (tempAnim == 0) {
                    LOGGER.warn("[多人舞台] 动作文件加载失败: {}", motionFileOnDisk.getAbsolutePath());
                    missingMotionFiles.add(motionFile);
                    continue;
                }

                boolean hasMotion = STAGE.hasBoneData(tempAnim) || STAGE.hasMorphData(tempAnim);
                if (hasMotion) {
                    if (mergedAnim == 0) {
                        mergedAnim = tempAnim;
                    } else {
                        STAGE.mergeAnimation(mergedAnim, tempAnim);
                        ANIMATIONS.deleteAnimation(tempAnim);
                    }
                } else {
                    ANIMATIONS.deleteAnimation(tempAnim);
                }
            }

            if (effectiveDescriptor.getCameraFile() != null && !effectiveDescriptor.getCameraFile().isEmpty()) {
                File cameraFileOnDisk = PathConstants.resolveChildSafe(hostStageDir, effectiveDescriptor.getCameraFile());
                if (cameraFileOnDisk == null || !cameraFileOnDisk.exists() || !cameraFileOnDisk.isFile()) {
                    LOGGER.warn("[多人舞台] 本地缺少镜头文件: {}/{}", packName, effectiveDescriptor.getCameraFile());
                    missingCameraFile = effectiveDescriptor.getCameraFile();
                } else {
                    cameraAnim = ANIMATIONS.loadAnimation(0, cameraFileOnDisk.getAbsolutePath());
                    if (cameraAnim == 0) {
                        missingCameraFile = effectiveDescriptor.getCameraFile();
                    }
                }
            }

            if (mergedAnim == 0 && cameraAnim == 0) {
                LOGGER.warn("[多人舞台] 没有可用的动作或相机数据");
                if (!missingMotionFiles.isEmpty()) {
                    lastGuestFailure.set(StageGuestFeedback.missingMotionFiles(packName, motionPackName, missingMotionFiles));
                } else {
                    lastGuestFailure.set(StageGuestFeedback.noUsableData(packName, missingMotionFiles, missingCameraFile, null));
                }
                return GuestStartResult.failed();
            }

            StageLocalModelBindingPort.StageLocalModelBinding localModelBinding = mergedAnim != 0
                    ? localModelBindingPort.bindLocalModel(mergedAnim)
                    : StageLocalModelBindingPort.StageLocalModelBinding.empty();

            String audioPath = effectiveDescriptor.resolveAudioPath(hostStageDir);
            if (audioPath != null && !new File(audioPath).isFile()) {
                missingAudioFile = effectiveDescriptor.getAudioFile();
                LOGGER.warn("[多人舞台] 本地缺少音频文件: {}/{}", packName, missingAudioFile);
                audioPath = findFirstAudio(hostStageDir);
            } else if (audioPath == null) {
                audioPath = findFirstAudio(hostStageDir);
            }

            float hostHeightOffset = request.hostHeightOffset() != null ? request.hostHeightOffset() : 0.0f;
            float effectiveHeight = useHostCamera ? hostHeightOffset : StageConfig.getInstance().cameraHeightOffset;
            MMDCameraController controller = MMDCameraController.getInstance();

            if (useHostCamera) {
                controller.enterWatchMode(hostUUID);
                if (!controller.isWatching()) {
                    cleanupHandles(mergedAnim, cameraAnim);
                    LOGGER.warn("[多人舞台] 进入观演模式失败");
                    lastGuestFailure.set(StageGuestFeedback.runtimeError(packName, "enterWatchMode failed"));
                    return GuestStartResult.failed();
                }
                if (cameraAnim != 0) {
                    controller.setWatchCamera(cameraAnim, effectiveHeight);
                }
                controller.setWatchMotion(mergedAnim, localModelBinding.modelHandle(), localModelBinding.modelName());
                if (audioPath != null && !audioPath.isEmpty()) {
                    controller.loadWatchAudio(audioPath);
                }
                notifyOptionalMissing(packName, missingMotionFiles, missingCameraFile, missingAudioFile);
                return GuestStartResult.success(
                        effectiveDescriptor,
                        buildRemoteStageDescriptor(effectiveDescriptor, motionPackName)
                );
            }

            boolean started = controller.startStage(
                    mergedAnim != 0 ? mergedAnim : cameraAnim,
                    cameraAnim,
                    StageConfig.getInstance().cinematicMode,
                    localModelBinding.modelHandle(),
                    localModelBinding.modelName(),
                    audioPath,
                    effectiveHeight
            );
            if (!started) {
                cleanupHandles(mergedAnim, cameraAnim);
                LOGGER.warn("[多人舞台] 启动播放失败");
                lastGuestFailure.set(StageGuestFeedback.runtimeError(packName, "startStage failed"));
                return GuestStartResult.failed();
            }

            notifyOptionalMissing(packName, missingMotionFiles, missingCameraFile, missingAudioFile);
            return GuestStartResult.success(
                    effectiveDescriptor,
                    buildRemoteStageDescriptor(effectiveDescriptor, motionPackName)
            );
        } catch (Exception e) {
            LOGGER.error("[多人舞台] 启动来宾播放失败", e);
            cleanupHandles(mergedAnim, cameraAnim);
            lastGuestFailure.set(StageGuestFeedback.runtimeError(packName, e.getMessage()));
            return GuestStartResult.failed();
        }
    }

    private void notifyOptionalMissing(String packName, List<String> missingMotionFiles,
                                       String missingCameraFile, String missingAudioFile) {
        StageGuestFeedback.Diagnostic warning = StageGuestFeedback.missingOptionalFiles(
                packName, missingMotionFiles, missingCameraFile, missingAudioFile);
        if (warning != null) {
            warningNotifier.accept(warning);
        }
    }

    private static void sendChatWarning(StageGuestFeedback.Diagnostic diagnostic) {
        if (diagnostic == null) {
            return;
        }
        String message = StageGuestFeedback.formatMessage(diagnostic, StageGuestFeedback.mcResolver());
        if (message.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gui == null || mc.gui.hud == null || mc.gui.hud.getChat() == null) {
            return;
        }
        Runnable task = () -> mc.gui.hud.getChat().addClientSystemMessage(Component.literal(message));
        if (mc.isSameThread()) {
            task.run();
        } else {
            mc.execute(task);
        }
    }

    private StageDescriptor buildSessionDescriptor(StagePack pack, List<StagePack.VmdFileInfo> motionFiles,
                                                   StagePack.VmdFileInfo cameraFile) {
        List<String> motionNames = new ArrayList<>();
        for (StagePack.VmdFileInfo motionFile : motionFiles) {
            motionNames.add(motionFile.name);
        }

        String audioFileName = null;
        if (pack.hasAudio() && !pack.getAudioFiles().isEmpty()) {
            audioFileName = pack.getAudioFiles().get(0).name;
        }

        return new StageDescriptor(
                pack.getName(),
                motionNames,
                cameraFile != null ? cameraFile.name : null,
                audioFileName
        );
    }

    private String findFirstAudio(File stageDir) {
        File[] audioFiles = stageDir.listFiles((dir, name) -> {
            String lower = name.toLowerCase();
            return lower.endsWith(".mp3") || lower.endsWith(".ogg") || lower.endsWith(".wav");
        });
        if (audioFiles != null && audioFiles.length > 0) {
            return audioFiles[0].getAbsolutePath();
        }
        return null;
    }

    private File resolveMotionStageDir(File hostStageDir, String motionPackName) {
        if (motionPackName == null || motionPackName.equals(hostStageDir.getName())) {
            return hostStageDir;
        }
        File motionStageDir = PathConstants.resolveChildSafe(PathConstants.getStageAnimDir(), motionPackName);
        if (motionStageDir == null || !motionStageDir.exists() || !motionStageDir.isDirectory()) {
            LOGGER.warn("[多人舞台] 本地缺少自选动作包: {}", motionPackName);
            return null;
        }
        return motionStageDir;
    }

    private StageDescriptor buildRemoteStageDescriptor(StageDescriptor descriptor, String motionPackName) {
        if (descriptor == null || descriptor.getMotionFiles().isEmpty()) {
            return null;
        }
        StageDescriptor remoteDescriptor = descriptor.copy();
        if (motionPackName != null && !motionPackName.isEmpty()) {
            remoteDescriptor.setPackName(motionPackName);
        }
        remoteDescriptor.setCameraFile(null);
        remoteDescriptor.setAudioFile(null);
        return remoteDescriptor.isValid() ? remoteDescriptor : null;
    }

    private void cleanupHandles(long mergedAnim, long cameraAnim) {
        if (mergedAnim != 0) {
            ANIMATIONS.deleteAnimation(mergedAnim);
        }
        if (cameraAnim != 0 && cameraAnim != mergedAnim) {
            ANIMATIONS.deleteAnimation(cameraAnim);
        }
    }
}
