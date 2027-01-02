/* 文件职责：声明式定义画面与视角、性能流畅度、动漫风格三个设置页签。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.ui.settings.SettingsSchema.EnumOption;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingGroup;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingItem;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingTab;

import java.util.List;

final class SettingsVisualTabs {
    private SettingsVisualTabs() {
    }

    static void addTabs(List<SettingTab> tabs) {
        tabs.add(new SettingTab("render", "画面与视角", "渲染设置", false, List.of(
                new SettingGroup("interface", "界面与文案", "界面与本地化", List.of(
                        SettingItem.enumChoice("simpleTextMode", "文案风格",
                                "简易模式用直白好懂的说法，严谨模式显示完整技术术语。",
                                true, false, false, "SIMPLE",
                                List.of(
                                        new EnumOption("SIMPLE", "简易", "简易"),
                                        new EnumOption("RIGOROUS", "严谨", "严谨")
                                ),
                                null, null,
                                d -> d.simpleTextMode ? "SIMPLE" : "RIGOROUS",
                                (d, v) -> d.simpleTextMode = !"RIGOROUS".equals(v))
                                .rigorous("文案模式", "控制设置项说明文本的详细程度（简易白话 / 严谨工程术语）。")
                )),
                new SettingGroup("lighting", "明暗与亮度", "光照与蒙皮", List.of(
                        SettingItem.bool("lightingEnabled", "角色受光", "让角色跟着环境明暗变化，白天亮、夜里暗。", null,
                                true, false, false, true, null, null,
                                d -> d.lightingEnabled, (d, v) -> d.lightingEnabled = v)
                                .rigorous("启用模型光照", "根据游戏内光照贴图与实体亮度计算模型明暗。"),
                        SettingItem.bool("gpuSkinningEnabled", "显卡加速动作", "把模型动作计算交给显卡处理，通常更流畅。", null,
                                false, false, true, true, null, null,
                                d -> d.gpuSkinningEnabled, (d, v) -> d.gpuSkinningEnabled = v)
                                .rigorous("GPU 蒙皮", "将骨骼蒙皮计算交由顶点着色器完成，不可用时自动回退 CPU。"),
                        SettingItem.floatNum("modelEmission", "夜间补光", "让角色在黑夜或山洞里稍微更亮一点（开光影时建议调成 0）。",
                                true, false, false, 0.0f, 0.0f, 1.0f, 0.05f, 2, "",
                                null, null,
                                d -> d.modelEmission, (d, v) -> d.modelEmission = v)
                                .rigorous("模型自发光 / 夜间补光", "抬高暗处与夜间的角色亮度下限并保留 3渲2 立体层次（建议开启光影时调整为 0）。")
                )),
                new SettingGroup("first_person", "第一人称", "第一人称", List.of(
                        SettingItem.bool("firstPersonModelEnabled", "低头看见身体",
                                "第一人称低头时能看到自己的角色身体；若关闭，联机时处于第一人称将暂停同步你的动作（对方改播本地动画，避免卡成 A-Pose）。", null,
                                true, false, false, false, null, null,
                                d -> d.firstPersonModelEnabled, (d, v) -> d.firstPersonModelEnabled = v)
                                .rigorous("第一人称模型显示",
                                        "第一人称视角下渲染自身 MMD 模型身体并自动隐藏头部；若关闭且启用了高级联机同步，本端在第一人称下不启用姿态发包并下发空关键帧（对端改播本地动画，避免广播冻结 A-Pose）。"),
                        SettingItem.bool("firstPersonHeadFollowEnabled", "镜头跟着头歪", null,
                                "开启后，做动作歪头或倒地翻滚时画面会跟着晃动，容易头晕。",
                                false, false, false, false, null, null,
                                d -> d.firstPersonHeadFollowEnabled, (d, v) -> d.firstPersonHeadFollowEnabled = v)
                                .rigorous("完全跟随头部运动", null)
                                .rigorousWarning("开启后，角色动作歪头以及死亡布娃娃翻滚会导致第一人称视角剧烈晃动 / 倒转。"),
                        SettingItem.floatNum("firstPersonCameraForwardOffset", "视角前后位置", "调大往前移，调小往后移。",
                                false, false, false, 0.0f, -2.0f, 2.0f, 0.005f, 3, "",
                                null, null,
                                d -> d.firstPersonCameraForwardOffset, (d, v) -> d.firstPersonCameraForwardOffset = v)
                                .rigorous("第一人称相机前后偏移", "调整相机相对头骨基准位置的 Z 轴前后偏移量。"),
                        SettingItem.floatNum("firstPersonCameraVerticalOffset", "视角上下位置", "调大往上抬，调小往下压。",
                                false, false, false, 0.0f, -2.0f, 2.0f, 0.005f, 3, "",
                                null, null,
                                d -> d.firstPersonCameraVerticalOffset, (d, v) -> d.firstPersonCameraVerticalOffset = v)
                                .rigorous("第一人称相机上下偏移", "调整相机相对头骨基准位置的 Y 轴上下偏移量。"),
                        SettingItem.bool("firstPersonNeckCutEnabled", "手动隐藏头部高度", "自动隐藏领口不对时，可以自己定一条线切掉头部。", null,
                                false, false, false, false, null, null,
                                d -> d.firstPersonNeckCutEnabled, (d, v) -> d.firstPersonNeckCutEnabled = v)
                                .rigorous("手动脖子切割平面", "替代自动骨骼权重隐藏，按指定水平平面高度裁切头部顶点。"),
                        SettingItem.floatNum("firstPersonNeckCutOffset", "头部裁切高度", "需要先打开「手动隐藏头部高度」。",
                                false, false, false, 0.0f, -4.0f, 4.0f, 0.01f, 3, "",
                                d -> d.firstPersonNeckCutEnabled, "未开启",
                                d -> d.firstPersonNeckCutOffset, (d, v) -> d.firstPersonNeckCutOffset = v)
                                .rigorous("脖子切割平面高度", "相对脖子基准高度的 Y 轴偏移（仅在开启「手动脖子切割平面」时生效）。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("modelHeightArmReachEnabled", "按身高调伸手距离", "高个子模型摸得更远，矮个子模型更近（默认保持原版距离）。", null,
                                false, false, false, false, null, null,
                                d -> d.modelHeightArmReachEnabled, (d, v) -> d.modelHeightArmReachEnabled = v)
                                .rigorous("按模型身高缩放交互距离", "根据已加载模型的身高与臂长比例缩放第一人称与服务端触及距离。")
                ))
        )));

        tabs.add(new SettingTab("perf", "流畅度", "性能设置", false, List.of(
                new SettingGroup("budget", "数量与距离限制", "预算与距离", List.of(
                        SettingItem.bool("highPrecisionModelLimitEnabled", "远人自动省电", "人太多时自动让远处的人动作更新慢一点，但不会消失。", null,
                                false, true, true, true, null, null,
                                d -> d.highPrecisionModelLimitEnabled, (d, v) -> d.highPrecisionModelLimitEnabled = v)
                                .rigorous("同屏高精度上限", "超过上限的远距角色按距离递增降频，不会直接从视野消失。"),
                        SettingItem.intNum("highPrecisionModelLimit", "满帧角色上限", "你自己永远满帧；超过这个人数后，远处的人会降低刷新。",
                                false, true, true, 16, 1, 64, 1, " 个",
                                d -> d.highPrecisionModelLimitEnabled, "未开启",
                                d -> d.highPrecisionModelLimit, (d, v) -> d.highPrecisionModelLimit = v)
                                .rigorous("高精度模型数量上限", "本地玩家永远优先；超出数量后按距离拉大动画更新间隔。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("frustumCullingEnabled", "不画背对的角色", "屏幕外看不到的角色暂时跳过更新，省下不少性能。", null,
                                false, true, true, true, null, null,
                                d -> d.frustumCullingEnabled, (d, v) -> d.frustumCullingEnabled = v)
                                .rigorous("视锥体剔除", "跳过视锥体范围外非豁免模型的更新（豁免第一人称与尸体交接）。"),
                        SettingItem.intNum("modelPoolMaxCount", "已加载模型缓存", "留着常用模型下次切换更快，但会占内存和显存。",
                                false, false, false, 20, 4, 128, 1, "",
                                null, null,
                                d -> d.modelPoolMaxCount, (d, v) -> d.modelPoolMaxCount = v)
                                .rigorous("模型池缓存上限", "内存/显存中保留的最大已加载模型实例数量（上限 128）。"),
                        SettingItem.intNum("maxVisibleModelsPerFrame", "同屏最多显示人数", "超过这个数量的远距离角色暂时不画。",
                                false, false, true, 20, 1, 128, 1, "",
                                null, null,
                                d -> d.maxVisibleModelsPerFrame, (d, v) -> d.maxVisibleModelsPerFrame = v)
                                .rigorous("每帧最大可见模型数", "单帧允许提交绘制的最大 MMD 模型数量（上限 128）。"),
                        SettingItem.floatNum("modelLoadMaxDistance", "多远开始加载模型", "填 0 表示不限距离；太远还没加载的人先不加载。",
                                false, false, true, 64.0f, 0.0f, 256.0f, 4.0f, 0, " 格",
                                null, null,
                                d -> d.modelLoadMaxDistance, (d, v) -> d.modelLoadMaxDistance = v)
                                .rigorous("模型加载距离闸门", "0 = 不限制；超过距离且尚未加载时不触发 PMX 解析与 GPU 缓冲创建。"),
                        SettingItem.intNum("textureCacheBudgetMB", "贴图缓存上限", "数值越大切换模型越顺滑，但更吃显存。",
                                false, false, false, 256, 64, 2048, 32, " MB",
                                null, null,
                                d -> d.textureCacheBudgetMB, (d, v) -> d.textureCacheBudgetMB = v)
                                .rigorous("纹理缓存预算", "未引用待释放贴图的显存软预算上限（64 ~ 2048 MB）。")
                )),
                new SettingGroup("lod", "远处动作降频", "动画降频", List.of(
                        SettingItem.enumChoice("lodPreset", "省电档位", "离镜头远的人自动少算几帧动作，改了下面数值会变成自定义。",
                                false, true, true, "BALANCED",
                                List.of(
                                        new EnumOption("OFF", "关闭", "关闭"),
                                        new EnumOption("BALANCED", "均衡", "均衡"),
                                        new EnumOption("AGGRESSIVE", "激进", "激进")
                                ),
                                null, null,
                                d -> SettingsPresets.detectLodPreset(d).id(),
                                (d, v) -> SettingsPresets.applyLodPreset(d, SettingsPresets.LodPreset.fromId(v)))
                                .rigorous("远距 LOD 预设", "根据相机距离降低动画与物理更新频率；微调下方参数后自动保持自定义值。"),
                        SettingItem.floatNum("animationLodMediumDistance", "中距离分界", "超过这个距离开始轻度降频。",
                                false, false, true, 24.0f, 4.0f, 128.0f, 2.0f, 0, " 格",
                                null, null,
                                d -> d.animationLodMediumDistance, (d, v) -> d.animationLodMediumDistance = v)
                                .rigorous("中距降频起始距离", "超过该距离后切换为中距动画更新间隔。"),
                        SettingItem.intNum("animationLodMediumUpdateInterval", "中距离刷新间隔", "每几帧算一次动作（会自动补时间，不会变慢动作）。",
                                false, false, true, 2, 1, 8, 1, " 帧",
                                null, null,
                                d -> d.animationLodMediumUpdateInterval, (d, v) -> d.animationLodMediumUpdateInterval = v)
                                .rigorous("中距更新间隔", "中距离区间每 N 帧推进一次动画求值（累计 delta 保持速率一致）。"),
                        SettingItem.floatNum("animationLodFarDistance", "远距离分界", "超过这个距离开始大幅降频。",
                                false, false, true, 48.0f, 8.0f, 192.0f, 4.0f, 0, " 格",
                                null, null,
                                d -> d.animationLodFarDistance, (d, v) -> d.animationLodFarDistance = v)
                                .rigorous("远距降频起始距离", "超过该距离后切换为远距动画更新间隔。"),
                        SettingItem.intNum("animationLodFarUpdateInterval", "远距离刷新间隔", "每几帧算一次动作（同样不会变慢动作）。",
                                false, false, true, 4, 1, 16, 1, " 帧",
                                null, null,
                                d -> d.animationLodFarUpdateInterval, (d, v) -> d.animationLodFarUpdateInterval = v)
                                .rigorous("远距更新间隔", "远距离区间每 N 帧推进一次动画求值（累计 delta 保持速率一致）。")
                )),
                new SettingGroup("profiling", "卡顿日志", "性能采样", List.of(
                        SettingItem.bool("performanceProfilingEnabled", "记录卡顿信息", "每隔一段时间往日志里写一次耗时统计。", null,
                                false, false, false, false, null, null,
                                d -> d.performanceProfilingEnabled, (d, v) -> d.performanceProfilingEnabled = v)
                                .rigorous("启用性能统计日志", "定期向日志输出帧耗时与运行时资源占用采样。"),
                        SettingItem.intNum("performanceLogIntervalSeconds", "记录间隔", "多久写一次日志。",
                                false, false, false, 5, 1, 60, 1, " 秒",
                                d -> d.performanceProfilingEnabled, "未开启",
                                d -> d.performanceLogIntervalSeconds, (d, v) -> d.performanceLogIntervalSeconds = v)
                                .rigorous("统计输出间隔", "性能采样日志刷新周期（1 ~ 60 秒）。")
                                .rigorousDepends("未生效")
                ))
        )));

        tabs.add(new SettingTab("toon", "动漫风格", "卡通渲染设置", false, List.of(
                new SettingGroup("toon_main", "基础开关与画风", "主开关与色阶", List.of(
                        SettingItem.bool("toonRenderingEnabled", "开启 3渲2 效果", "让角色更像二次元动画，明暗分明还带描边。", null,
                                true, false, false, false, null, null,
                                d -> d.toonRenderingEnabled, (d, v) -> d.toonRenderingEnabled = v)
                                .rigorous("启用卡通渲染", "开启阶梯化漫反射阴影、边缘光与外轮廓描边管线。"),
                        SettingItem.enumChoice("toonStyle", "渲染风格", "经典是原来的效果；二次元色块更干净，还会跟着太阳方向变化。",
                                true, false, false, "CLASSIC",
                                List.of(
                                        new EnumOption("CLASSIC", "经典", "经典"),
                                        new EnumOption("ANIME", "二次元", "二次元")
                                ),
                                d -> d.toonRenderingEnabled, "未开启",
                                d -> d.toonStyle == 1 ? "ANIME" : "CLASSIC",
                                (d, v) -> d.toonStyle = "ANIME".equals(v) ? 1 : 0)
                                .rigorous("渲染风格", "经典保留原有 3渲2 算法；二次元使用赛璐珞色块、暖色过渡带、同色描边与太阳方向联动。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("toonLevels", "明暗层次", "只在「经典」风格下有用，数字越大过渡越柔和。",
                                false, false, false, 4, 2, 5, 1, "",
                                d -> d.toonRenderingEnabled && d.toonStyle == 0, "仅经典可用",
                                d -> d.toonLevels, (d, v) -> d.toonLevels = v)
                                .rigorous("色阶数量", "明暗分层的阶数（2 ~ 5，仅经典风格生效）。")
                                .rigorousDepends("仅经典生效"),
                        SettingItem.floatNum("toonRimPower", "轮廓光清晰度", "控制角色边缘那一圈高光的宽窄。",
                                false, false, false, 5.6f, 0.1f, 10.0f, 0.1f, 1, "",
                                d -> d.toonRenderingEnabled, "未开启",
                                d -> d.toonRimPower, (d, v) -> d.toonRimPower = v)
                                .rigorous("边缘光锐度", "Fresnel 边缘光衰减指数（0.1 ~ 10.0）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonRimIntensity", "轮廓光亮度", "调大边缘高光更明显，调到 0 关掉。",
                                false, false, false, 0.02f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未开启",
                                d -> d.toonRimIntensity, (d, v) -> d.toonRimIntensity = v)
                                .rigorous("边缘光强度", "边缘光混合亮度系数（0.00 ~ 1.00）。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("toon_outline", "高光与描边", "高光与描边", List.of(
                        SettingItem.floatNum("toonSpecularPower", "高光锐利度", "头发/衣服反光斑的大小。",
                                false, false, false, 96.0f, 1.0f, 128.0f, 1.0f, 0, "",
                                d -> d.toonRenderingEnabled, "未开启",
                                d -> d.toonSpecularPower, (d, v) -> d.toonSpecularPower = v)
                                .rigorous("高光锐度", "Blinn-Phong 高光边界指数（1 ~ 128）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonSpecularIntensity", "高光亮度", "反光有多明显。",
                                false, false, false, 0.015f, 0.0f, 1.0f, 0.005f, 3, "",
                                d -> d.toonRenderingEnabled, "未开启",
                                d -> d.toonSpecularIntensity, (d, v) -> d.toonSpecularIntensity = v)
                                .rigorous("高光强度", "高光贡献权重（0.000 ~ 1.000）。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("toonOutlineEnabled", "开启描边", "给角色外面画一圈细线，更有手绘动漫感。", null,
                                true, false, false, false,
                                d -> d.toonRenderingEnabled, "先开 3渲2",
                                d -> d.toonOutlineEnabled, (d, v) -> d.toonOutlineEnabled = v)
                                .rigorous("启用描边", "使用背面法线外扩绘制模型外轮廓线。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonOutlineWidth", "描边粗细", "外轮廓线的宽度，调太大线会变粗重。",
                                true, false, false, 0.0022f, 0.001f, 0.02f, 0.0005f, 4, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "先开描边",
                                d -> d.toonOutlineWidth, (d, v) -> d.toonOutlineWidth = v)
                                .rigorous("描边宽度", "外轮廓线顶点外扩系数（0.0010 ~ 0.0200）。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("toon_color", "阴影与描边配色", "阴影与描边颜色", List.of(
                        SettingItem.floatNum("toonShadowR", "阴影红 (R)", null, false, false, false, 0.78f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未开启", d -> d.toonShadowR, (d, v) -> d.toonShadowR = v)
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonShadowG", "阴影绿 (G)", null, false, false, false, 0.84f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未开启", d -> d.toonShadowG, (d, v) -> d.toonShadowG = v)
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonShadowB", "阴影蓝 (B)", null, false, false, false, 0.94f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未开启", d -> d.toonShadowB, (d, v) -> d.toonShadowB = v)
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonOutlineR", "描边红 (R)", null, false, false, false, 0.06f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "先开描边", d -> d.toonOutlineR, (d, v) -> d.toonOutlineR = v)
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonOutlineG", "描边绿 (G)", null, false, false, false, 0.08f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "先开描边", d -> d.toonOutlineG, (d, v) -> d.toonOutlineG = v)
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonOutlineB", "描边蓝 (B)", null, false, false, false, 0.12f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "先开描边", d -> d.toonOutlineB, (d, v) -> d.toonOutlineB = v)
                                .rigorousDepends("未生效")
                ))
        )));
    }
}
