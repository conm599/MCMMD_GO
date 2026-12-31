// 负责按 Model Instance 加载、缓存并释放动画句柄。
package com.shiroha.mmdskin.client.animation;

import com.shiroha.mmdskin.bridge.runtime.NativeAnimationPort;
import com.shiroha.mmdskin.client.model.MmdModelInstance;
import com.shiroha.mmdskin.config.ModelAnimConfig;
import com.shiroha.mmdskin.config.PathConstants;
import com.shiroha.mmdskin.config.anim.AnimationSelectionConfig;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class AnimationRepository implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final String[] EXTENSIONS = {".vmd", ".fbx"};

    private final NativeAnimationPort nativeAnimations;
    private final Map<MmdModelInstance, Map<String, Long>> handles = new IdentityHashMap<>();
    private final Map<File, File[]> fbxFilesCache = new ConcurrentHashMap<>();
    private final Set<String> warnedMissing = ConcurrentHashMap.newKeySet();
    private final AnimationAssetCatalog catalog;
    private final AnimationResolver resolver;

    public AnimationRepository(NativeAnimationPort nativeAnimations) {
        this.nativeAnimations = nativeAnimations;
        File defaultNewDir = PathConstants.getDefaultAnimNewDir();
        File defaultOldDir = PathConstants.getDefaultAnimDir();
        File ragdollDir = PathConstants.getRagdollAnimDir();
        File customDir = PathConstants.getCustomAnimDir();
        PathConstants.ensureDirectoryExists(defaultNewDir);
        PathConstants.ensureDirectoryExists(defaultOldDir);
        PathConstants.ensureDirectoryExists(ragdollDir);
        PathConstants.ensureDirectoryExists(customDir);
        this.catalog = new AnimationAssetCatalog(defaultNewDir, defaultOldDir, ragdollDir, customDir);
        this.resolver = new AnimationResolver();
    }

    public AnimationAssetCatalog catalog() {
        return catalog;
    }

    /** 重新扫描动作目录并清空已缓存动画句柄与模型层状态，用于设置界面保存后即时生效。 */
    public synchronized void reloadAll() {
        catalog.rescan();
        handles.forEach((model, modelHandles) -> {
            modelHandles.values().stream().filter(handle -> handle != 0L).forEach(nativeAnimations::deleteAnimation);
            if (model != null) {
                model.animationState().invalidateStateLayers();
                model.animationState().layer1BoneMaskSet = false;
            }
        });
        handles.clear();
        fbxFilesCache.clear();
        warnedMissing.clear();
    }

    public synchronized long animationFor(MmdModelInstance model, String animationName) {
        if (model == null || animationName == null || animationName.isBlank()) {
            return 0L;
        }
        Map<String, Long> modelHandles = handles.computeIfAbsent(model, ignored -> new ConcurrentHashMap<>());
        return modelHandles.computeIfAbsent(animationName, ignored -> load(model, animationName));
    }

    /** 按显式绝对文件路径加载并缓存动画（供布娃娃死亡前置动作池使用）。 */
    public synchronized long animationForFile(MmdModelInstance model, File file) {
        if (model == null || file == null || !file.isFile()) {
            return 0L;
        }
        String cacheKey = "file:" + file.getAbsolutePath();
        Map<String, Long> modelHandles = handles.computeIfAbsent(model, ignored -> new ConcurrentHashMap<>());
        return modelHandles.computeIfAbsent(cacheKey, ignored -> nativeAnimations.loadAnimation(model.handle(), file.getAbsolutePath()));
    }

    public synchronized void invalidate(MmdModelInstance model) {
        Map<String, Long> removed = handles.remove(model);
        if (removed != null) {
            removed.values().stream().filter(handle -> handle != 0L).forEach(nativeAnimations::deleteAnimation);
        }
    }

    private long load(MmdModelInstance model, String animationName) {
        File modelDirectory = new File(model.modelDirectory());
        String mappedFile = ModelAnimConfig.getMappedFile(model.modelDirectory(), animationName);
        long handle = loadMapped(model, animationName, mappedFile, modelDirectory);
        if (handle == 0L) {
            handle = loadFromDirectory(model, PathConstants.getModelAnimsDirByPath(model.modelDirectory()), animationName);
        }
        if (handle == 0L) {
            handle = loadFromDirectory(model, modelDirectory, animationName);
        }
        if (handle == 0L) {
            AnimationSelectionConfig selection = AnimationSelectionConfig.current();
            if (AnimationResolver.isSlotExplicitlyDisabled(animationName, selection)) {
                return 0L;
            }
            File resolved = resolver.resolveGlobal(animationName, selection, catalog);
            if (resolved != null) {
                handle = nativeAnimations.loadAnimation(model.handle(), resolved.getAbsolutePath());
            } else {
                handle = loadFromDirectory(model, catalog.customDir(), animationName);
            }
        }
        if (handle == 0L && warnedMissing.add(animationName)) {
            LOGGER.warn("未找到动画: {}", animationName);
        }
        return handle;
    }

    private long loadMapped(MmdModelInstance model, String animationName,
                            String mappedFile, File modelDirectory) {
        if (mappedFile == null) {
            return 0L;
        }
        if (mappedFile.contains("..") || mappedFile.contains("/") || mappedFile.contains("\\")) {
            LOGGER.warn("忽略不安全的动画映射: {} -> {}", animationName, mappedFile);
            return 0L;
        }
        File animationDirectory = PathConstants.getModelAnimsDirByPath(model.modelDirectory());
        File target = new File(animationDirectory, mappedFile);
        if (!target.isFile()) {
            target = new File(modelDirectory, mappedFile);
        }
        return target.isFile() ? nativeAnimations.loadAnimation(model.handle(), target.getAbsolutePath()) : 0L;
    }

    private long loadFromDirectory(MmdModelInstance model, File directory, String animationName) {
        for (String extension : EXTENSIONS) {
            File candidate = new File(directory, animationName + extension);
            if (candidate.isFile()) {
                return nativeAnimations.loadAnimation(model.handle(), candidate.getAbsolutePath());
            }
        }

        File[] fbxFiles = fbxFilesCache.computeIfAbsent(directory, dir -> {
            File[] listed = dir.listFiles((ignored, name) -> name.toLowerCase().endsWith(".fbx"));
            return listed != null ? listed : new File[0];
        });
        for (File fbx : fbxFiles) {
            long handle = nativeAnimations.loadAnimation(model.handle(), fbx.getAbsolutePath() + "#" + animationName);
            if (handle != 0L) {
                return handle;
            }
        }
        return 0L;
    }

    @Override
    public synchronized void close() {
        handles.values().forEach(modelHandles -> modelHandles.values().stream()
                .filter(handle -> handle != 0L)
                .forEach(nativeAnimations::deleteAnimation));
        handles.clear();
        fbxFilesCache.clear();
        warnedMissing.clear();
    }
}

