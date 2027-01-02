/* 文件职责：声明式定义联机同步与光影兼容两个设置页签。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.ui.settings.SettingsSchema.EnumOption;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingGroup;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingItem;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingTab;

import java.util.List;

final class SettingsNetworkTabs {
    private SettingsNetworkTabs() {
    }

    static void addTabs(List<SettingTab> tabs) {
        tabs.add(new SettingTab("multiplayer", "联机设置", "多人联机同步（实验性）", false, List.of(
                new SettingGroup("mp_sync", "骨骼与动作同步", "姿态与布娃娃同步 [实验性]（需双方开启）", List.of(
                        SettingItem.bool("mpSyncEnabled", "开启联机姿态同步",
                                "双方都开启且服务器装了本模组时，互传压缩后的骨骼动作、表情与布娃娃，绝不上传模型文件。若有玩家处于第一人称且未开「低头看见身体 / 第一人称模型显示」，该端不会启用姿态发包（对方改播本地动画，不会卡成 A-Pose）。",
                                null, true, true, false, false, null, null,
                                d -> d.mpSyncEnabled, (d, v) -> d.mpSyncEnabled = v)
                                .rigorous("启用高级联机同步",
                                        "通过双端能力握手协商，仅传输压缩骨骼姿态、表情权重与 16 段布娃娃位姿，永不传输 PMX/贴图资产。若玩家处于第一人称且未开启「第一人称模型显示」，该端暂不启用姿态发包（切回第三人称或开启第一人称模型后自动恢复）。"),
                        SettingItem.bool("mpSyncCustomBones", "同步自定义骨骼与动作",
                                "对方没有你本地的动作文件时，也能看到你摆出的骨骼动作。第一人称未开「第一人称模型显示」时不发 A-Pose，对方会播本地动画。",
                                null, true, true, false, true,
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpSyncCustomBones, (d, v) -> d.mpSyncCustomBones = v)
                                .rigorous("同步自定义骨骼与局部姿态",
                                        "基于动态骨名字典与 Smallest-Three 四元数增量压缩传输，缺失骨名自动忽略；第一人称未开「第一人称模型显示」时暂停发包并下发空关键帧，避免向对端广播冻结 A-Pose。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("mpSyncRagdoll", "同步死亡布娃娃",
                                "默认关闭（纯本地计算渲染）；开启后仅在倒地瞬间发一次方向与物理参数，之后本地顺滑演算。",
                                null, true, true, false, false,
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpSyncRagdoll, (d, v) -> d.mpSyncRagdoll = v)
                                .rigorous("同步死亡布娃娃初态",
                                        "默认关闭（纯本地物理、零网络传输）；开启后仅在倒地瞬间单包发送坐标/朝向/速度向量/关节强度与已解析随机物理参数，掉落全程 0 持续带宽。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("mpSyncMorphs", "同步实时表情",
                                "将正在变化的面部表情权重一起同步给附近的联机玩家。",
                                null, false, true, false, true,
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpSyncMorphs, (d, v) -> d.mpSyncMorphs = v)
                                .rigorous("同步实时 Morph 权重",
                                        "仅发送非零且超出变化阈值的表情索引与量化权重。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("mp_transport", "连接与防抖", "传输策略与防抖冗余", List.of(
                        SettingItem.bool("mpP2pEnabled", "优先尝试 P2P 直连",
                                "进范围先走服务器中转保证秒开，再后台尝试直连省带宽（无 UDP 时自动降级 TCP 中转）；关掉可隐藏彼此真实 IP。",
                                "直连成功后对端可看到你的网络连接地址，介意请关闭以仅走中转。",
                                true, true, false, true,
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpP2pEnabled, (d, v) -> d.mpP2pEnabled = v)
                                .rigorous("优先升级 P2P（失败/无 UDP 回退 TCP 中转）",
                                        "连接始终先走 MC 服务端中转；对端进范围后优先探测服务器同端口 UDP STUN 与国内 STUN 池，无可用 UDP 或打洞失败自动降级 TCP 中转。")
                                .rigorousWarning("P2P 直连会向对端暴露真实 IP 地址；关闭后强制仅走服务端中转。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("mpMaxP2pPeers", "P2P 直连人数上限",
                                "同时直连的最多人数（5 ~ 50）；超出后自动改走服务器中转，数值越高越吃上传带宽。",
                                false, true, false, 12, 5, 50, 1, " 人",
                                d -> d.mpSyncEnabled && d.mpP2pEnabled, "需开 P2P",
                                d -> d.mpMaxP2pPeers, (d, v) -> d.mpMaxP2pPeers = v)
                                .rigorous("Mesh P2P 直连上限",
                                        "允许并发建立直连的对端数量（5 ~ 50，默认 12）；满员后新对端保持中转。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("mpP2pGraceSeconds", "离开后保留连接时长",
                                "对方离开加载范围后等这么久再断直连，防止来回进出反复重连。",
                                false, true, false, 120, 30, 1200, 15, " 秒",
                                d -> d.mpSyncEnabled && d.mpP2pEnabled, "需开 P2P",
                                d -> d.mpP2pGraceSeconds, (d, v) -> d.mpP2pGraceSeconds = v)
                                .rigorous("P2P 离场防抖冗余时长",
                                        "对端离开区块加载范围后停发姿态包并保留低频保活洞（30 ~ 1200 秒，默认 120 秒）。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("mp_bandwidth", "带宽与距离", "刷新频率与同步范围", List.of(
                        SettingItem.enumChoice("mpSyncRateHz", "动作发送频率",
                                "越高越顺滑，但越费带宽；远距离会自动降频。",
                                false, true, false, "15",
                                List.of(
                                        new EnumOption("10", "10 Hz（省流）", "10 Hz"),
                                        new EnumOption("15", "15 Hz（均衡）", "15 Hz"),
                                        new EnumOption("20", "20 Hz（丝滑）", "20 Hz")
                                ),
                                d -> d.mpSyncEnabled, "未开启",
                                d -> String.valueOf(d.mpSyncRateHz),
                                (d, v) -> {
                                    try {
                                        int hz = Integer.parseInt(v);
                                        d.mpSyncRateHz = hz <= 12 ? 10 : (hz >= 18 ? 20 : 15);
                                    } catch (NumberFormatException ignored) {
                                        d.mpSyncRateHz = 15;
                                    }
                                })
                                .rigorous("姿态快照发送频率上限",
                                        "近距离动态玩家发送频率上限（10 / 15 / 20 Hz）；中远距离自动按比例降频。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("mpSmoothingEnabled", "动作平滑补帧",
                                "在高延迟或网络波动时自动补齐中间动作，避免一顿一顿；介意微小延迟可关闭。",
                                null, false, true, false, true,
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpSmoothingEnabled, (d, v) -> d.mpSmoothingEnabled = v)
                                .rigorous("渲染帧平滑插值补帧",
                                        "按渲染帧时钟执行最短路径四元数 nlerp 与根骨 lerp（默认开启）；关闭后直接套用原始网络快照。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("mpSyncMaxChunks", "最大同步区块",
                                "按区块算（默认 12 区块），自动不超过服务器视距；超距但仍可见时会自动降级为本地基础动作。",
                                false, true, false, 12, 2, 32, 1, " 区块",
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpSyncMaxChunks, (d, v) -> {
                                    d.mpSyncMaxChunks = Math.clamp(v, 2, 32);
                                    d.mpSyncMaxDistance = d.mpSyncMaxChunks * 16.0f;
                                })
                                .rigorous("联机同步最大区块半径",
                                        "有效范围 = min(此设定, 探测到的服务端有效视距)；超距触发 P2P 防抖，若仍可见则平滑退回本地预测基础动画（2 ~ 32 区块）。")
                                .rigorousDepends("未生效")
                ))
        )));

        tabs.add(new SettingTab("shader", "光影兼容", "光影兼容", false, List.of(
                new SettingGroup("shader_iris", "Iris 光影联动（大部分情况下符合预期）", "Iris 实体管线（大部分情况下符合预期）", List.of(
                        SettingItem.bool("irisShaderEntityCompatEnabled", "让角色吃光影效果",
                                "目前支持 Fabric；开启后角色会跟着光影包打光和泛光，同时自动关掉 3渲2。",
                                "部分光影包可能出现画面噪点或掉帧，有问题关掉就行；搭配 Sundial Lite 等光影若角色变成折面/马赛克，请在光影设置「法线」里开启「实体顶点TBN」。",
                                false, false, false, false, null, null,
                                d -> d.irisShaderEntityCompatEnabled, (d, v) -> d.irisShaderEntityCompatEnabled = v)
                                .rigorous("光影时走 Iris 实体管线", "目前支持 Fabric 端；开启后角色接入 Iris gbuffers_entities（自动停用卡通渲染与描边）。")
                                .rigorousWarning("部分光影包（如 MakeUp）可能出现表面噪点或性能下降。搭配 Super Resolution 时请选用自带适配的光影包（如 Sundial Lite，勿对未适配光影强开兼容模式以防白屏），并在光影设置 →「法线」开启「实体顶点TBN」以避免折面着色。"),
                        SettingItem.bool("irisMotionVectorEnabled", "输出角色运动向量",
                                "开启光影与 Super Resolution 超分时自动向 DLSS/FSR 叠加角色逐顶点真实速度，减少移动拖影。",
                                "生效条件：① 已启用 Iris 光影与「让角色吃光影效果」；② 安装 Super Resolution 且光影支持 superresolution.json 并正在触发超分（如 Sundial Lite）；③ 仅作用于活动中的 CPU 蒙皮 MMD 角色（不含冻结尸体/GUI）。静止时速度为 0，无法消除光影自带抖动噪点。",
                                false, true, false, true,
                                d -> d.irisShaderEntityCompatEnabled, "未开启",
                                d -> d.irisMotionVectorEnabled, (d, v) -> d.irisMotionVectorEnabled = v)
                                .rigorous("Iris 逐顶点运动向量", "在 SR 调用 upscale 前通过 IrisAPI BeforePassRender 将活动 MMD 角色的 (相机+实体+骨骼+物理) 屏幕空间速度以 LEQUAL 深度测试写入 motion_vectors 的 .rg 通道；关闭或未触发 SR 时自动跳过（零开销）。")
                                .rigorousWarning("生效条件：需同时开启 Iris 光影、本页「光影时走 Iris 实体管线」、本开关（默认开），且 Super Resolution 正对支持 superresolution.json 的光影执行 upscale（不含 GPU 蒙皮、冻结尸体与 GUI 预览；连续断帧 >3 帧自动重置基线）。静止时真实速度为 0，不消除光影 VBGI 等 1-spp 静态抖动噪点。若未来 SR 启用 68B at_velocity 管线，Rust 引擎也会自动协同输出。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("irisSuppressVanillaShadow", "隐藏方块影子",
                                "开光影时不要显示史蒂夫的方块人影。", null,
                                false, false, false, true, null, null,
                                d -> d.irisSuppressVanillaShadow, (d, v) -> d.irisSuppressVanillaShadow = v)
                                .rigorous("光影时隐藏原版方块人影", "在 Iris 阴影 pass 中抑制原版玩家方块影子。"),
                        SettingItem.enumChoice("irisSamplingLod", "光影刷新省电",
                                "越高越省性能，但动作更新会稍慢一些。",
                                false, false, true, "2",
                                List.of(
                                        new EnumOption("0", "关闭", "关闭"),
                                        new EnumOption("1", "低", "低"),
                                        new EnumOption("2", "中", "中"),
                                        new EnumOption("3", "高", "高")
                                ),
                                d -> d.irisShaderEntityCompatEnabled, "未开启",
                                d -> String.valueOf(d.irisSamplingLod),
                                (d, v) -> {
                                    try {
                                        d.irisSamplingLod = Math.clamp(Integer.parseInt(v), 0, 3);
                                    } catch (NumberFormatException ignored) {
                                        d.irisSamplingLod = 2;
                                    }
                                })
                                .rigorous("Iris 抽样 LOD", "控制 Iris 实体管线的抽样刷新间隔与极小三角形剔除强度。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("irisStaticSkipEnabled", "静止时复用上一帧",
                                "调试选项：不动的时候少算几次。", null,
                                false, false, false, false,
                                d -> d.irisShaderEntityCompatEnabled, "未开启",
                                d -> d.irisStaticSkipEnabled, (d, v) -> d.irisStaticSkipEnabled = v)
                                .rigorous("Iris 静态/慢动抽样复用", "调试：抽样 LOD 关闭时隔帧复用上一帧 GPU 顶点缓冲，跳过 CPU 展开与上传。")
                                .rigorousDepends("未生效")
                ))
        )));
    }
}
