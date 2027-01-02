/* 文件职责：声明式定义物理引擎、调试、VR 模式、生物替换与死亡布娃娃五个设置页签。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.ui.settings.SettingsSchema.EnumOption;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingGroup;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingItem;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingTab;

import java.util.List;

final class SettingsPhysicsTabs {
    private SettingsPhysicsTabs() {
    }

    static void addTabs(List<SettingTab> tabs) {
        tabs.add(new SettingTab("physics", "头发与裙摆物理", "物理引擎设置（Bullet3）", false, List.of(
                new SettingGroup("physics_main", "开关与范围", "主控与预算", List.of(
                        SettingItem.bool("physicsEnabled", "开启头发裙摆飘动", "关掉后头发、裙子和饰品会静止不动，能省性能。", null,
                                true, false, false, true, null, null,
                                d -> d.physicsEnabled, (d, v) -> d.physicsEnabled = v)
                                .rigorous("启用物理模拟", "控制头发、裙摆、饰品等 Bullet3 次级动力学模拟。"),
                        SettingItem.intNum("maxPhysicsModelsPerFrame", "同时算物理人数", "人太多时，超出名额的远处角色不飘动。",
                                false, false, true, 10, 1, 64, 1, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.maxPhysicsModelsPerFrame, (d, v) -> d.maxPhysicsModelsPerFrame = v)
                                .rigorous("每帧最大物理模型数", "单帧允许步进 Bullet 物理的最大非本地模型数（上限 64）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsLodMaxDistance", "飘动生效距离", "填 0 表示不限距离；太远的角色就不算飘动了。",
                                false, false, true, 24.0f, 0.0f, 128.0f, 2.0f, 0, " 格",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsLodMaxDistance, (d, v) -> d.physicsLodMaxDistance = v)
                                .rigorous("物理生效距离", "0 = 不限制；超过该距离后关闭次级物理步进。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsSpringBaselineOffset", "裙摆蓬松度", "负数偏垂贴身，正数更蓬松撑开。",
                                false, false, false, 0.0f, -45.0f, 60.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsSpringBaselineOffset, (d, v) -> d.physicsSpringBaselineOffset = v)
                                .rigorous("物理蓬松度偏移", "以 60 FPS 为 0 点偏移弹簧基准，负值偏垂，正值更蓬松。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("physics_solver", "手感与限速", "求解与限速", List.of(
                        SettingItem.floatNum("physicsGravityY", "下落重力", "数值越负，头发裙子越往下沉。",
                                false, false, false, -98.0f, -200.0f, 0.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsGravityY, (d, v) -> d.physicsGravityY = v)
                                .rigorous("重力加速度", "Bullet 物理世界 Y 轴重力加速度。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsFps", "物理精细度", "数值越高飘得越顺，但更吃 CPU。",
                                false, false, false, 60.0f, 30.0f, 120.0f, 10.0f, 0, " FPS",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsFps, (d, v) -> d.physicsFps = v)
                                .rigorous("物理模拟频率", "固定步进模拟频率（30 ~ 120 Hz）。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("physicsMaxSubstepCount", "最大追帧次数", "卡顿时防止物理直接炸飞。",
                                false, false, false, 5, 1, 15, 1, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsMaxSubstepCount, (d, v) -> d.physicsMaxSubstepCount = v)
                                .rigorous("最大子步数", "单帧允许执行的最大 Bullet 物理子步数（1 ~ 15）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsInertiaStrength", "跑动惯性", "走路转头时头发裙摆被甩开的幅度。",
                                false, false, false, 0.5f, 0.0f, 2.0f, 0.05f, 2, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsInertiaStrength, (d, v) -> d.physicsInertiaStrength = v)
                                .rigorous("惯性强度", "角色位移速度传递给次级刚体的惯性系数。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsMaxLinearVelocity", "最高移动速度限制", "避免衣物突然飞太远。",
                                false, false, false, 20.0f, 1.0f, 100.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsMaxLinearVelocity, (d, v) -> d.physicsMaxLinearVelocity = v)
                                .rigorous("最大线速度", "刚体线速度安全钳制上限，防止极端力导致物理爆炸。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsMaxAngularVelocity", "最高旋转速度限制", "避免头发饰品疯狂抽搐。",
                                false, false, false, 20.0f, 1.0f, 100.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsMaxAngularVelocity, (d, v) -> d.physicsMaxAngularVelocity = v)
                                .rigorous("最大角速度", "刚体角速度安全钳制上限，防止旋转抖动与爆炸。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("physics_collision", "防穿模与防抖", "防穿模与稳定性", List.of(
                        SettingItem.bool("physicsJointsEnabled", "连接关节", "关掉后头发饰品会散架，一般别关。", null,
                                false, false, false, true, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsJointsEnabled, (d, v) -> d.physicsJointsEnabled = v)
                                .rigorous("启用关节约束", null).rigorousDepends("未生效"),
                        SettingItem.bool("physicsKinematicFilter", "过滤多余碰撞", "减少头发和身体打架导致的抖动。", null,
                                false, false, false, true, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsKinematicFilter, (d, v) -> d.physicsKinematicFilter = v)
                                .rigorous("运动学过滤", "忽略运动学刚体之间的冗余碰撞检测。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsIdleStabilizeEnabled", "站着不动时稳住衣物", "待机时不乱抖，还能顺便省电。", null,
                                false, false, false, true, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsIdleStabilizeEnabled, (d, v) -> d.physicsIdleStabilizeEnabled = v)
                                .rigorous("静止防抖稳定", "待机静止时抑制微小残余抖动并在稳定后休眠刚体。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsGlobalCollisionEnabled", "身体整体防穿模", "防止衣服和长发陷进身体里面。", null,
                                false, false, false, true, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsGlobalCollisionEnabled, (d, v) -> d.physicsGlobalCollisionEnabled = v)
                                .rigorous("身体全局防穿模", "使用躯干/骨盆/胸/头核心胶囊抵开深陷体内的动态刚体。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsClothLegCollisionEnabled", "裙摆防穿腿", "跑步抬腿时把裙子往外顶开一点。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsClothLegCollisionEnabled, (d, v) -> d.physicsClothLegCollisionEnabled = v)
                                .rigorous("衣物防腿穿模", "物理步进后用腿部胶囊实时抵开穿入腿部的裙摆刚体。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsArmAvoidanceEnabled", "手臂自动避开裙摆", "让胳膊稍微张开点，不插进宽袖子或蓬蓬裙里。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsArmAvoidanceEnabled, (d, v) -> d.physicsArmAvoidanceEnabled = v)
                                .rigorous("手臂自动避让", "采样稳态避让角，防止手臂或手掌穿入躯干与裙摆刚体。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsArmAvoidanceDistance", "手臂外张距离", "调整手臂多避开一点还是贴近一点。",
                                false, false, false, 0.0f, -0.35f, 0.80f, 0.05f, 2, "",
                                d -> d.physicsEnabled && d.physicsArmAvoidanceEnabled, "先开避让",
                                d -> d.physicsArmAvoidanceDistance, (d, v) -> d.physicsArmAvoidanceDistance = v)
                                .rigorous("手臂避让距离偏移", "在自动避让基础上微调手臂离身体的额外间距。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsSoftSolverEnabled", "更柔顺防抖", "待机更安静，但快跑时裙摆可能容易折角。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsSoftSolverEnabled, (d, v) -> d.physicsSoftSolverEnabled = v)
                                .rigorous("柔顺消抖求解器", "关闭 = 标准防穿模求解器（默认）；开启 = 低刚度稳态消抖预设。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsDebugLog", "物理调试日志", "排错时才需要打开。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsDebugLog, (d, v) -> d.physicsDebugLog = v)
                                .rigorous("物理调试日志", "输出 Bullet 物理步进与状态调试信息。")
                                .rigorousDepends("未生效")
                ))
        )));

        tabs.add(new SettingTab("debug", "调试", "调试设置", false, List.of(
                new SettingGroup("debug_tools", "诊断工具", "调试工具", List.of(
                        SettingItem.bool("debugHudEnabled", "显示调试信息", "在屏幕左上角显示模型数量、内存和帧率。", null,
                                false, false, false, false, null, null,
                                d -> d.debugHudEnabled, (d, v) -> d.debugHudEnabled = v)
                                .rigorous("调试 HUD 叠加层", "在屏幕叠加显示 MMD 运行时统计、内存/显存占用与帧率信息。")
                ))
        )));

        tabs.add(new SettingTab("vr", "VR 模式", "VR 联动设置", false, List.of(
                new SettingGroup("vr_vivecraft", "Vivecraft 联动", "Vivecraft", List.of(
                        SettingItem.bool("vrEnabled", "开启 VR 追踪（暂不支持）", "装了 Vivecraft 后，让角色跟着你的头和手动。", "当前无法适配与优化，VR 功能暂不保证可用。",
                                false, false, false, false, null, null,
                                d -> d.vrEnabled, (d, v) -> d.vrEnabled = v)
                                .rigorous("启用 VR 联动（暂不支持）", "启用 Vivecraft 头部与手部追踪骨骼驱动联动。")
                                .rigorousWarning("当前暂无实机环境且暂停适配优化，不保证 Vivecraft 兼容性。"),
                        SettingItem.floatNum("vrArmIKStrength", "手部跟随强度", "0 不跟着动，1 完全跟着你的手。",
                                false, false, false, 1.0f, 0.0f, 1.0f, 0.05f, 2, "",
                                d -> d.vrEnabled, "未开启",
                                d -> d.vrArmIKStrength, (d, v) -> d.vrArmIKStrength = v)
                                .rigorous("VR 手臂 IK 强度", "VR 手部追踪驱动手臂骨骼的 IK 权重系数（0.00 ~ 1.00）。")
                                .rigorousDepends("未生效")
                ))
        )));

        tabs.add(new SettingTab("mob", "生物换皮", "生物替换", true, List.of()));

        tabs.add(new SettingTab("ragdoll", "死亡布娃娃", "布娃娃系统", false, List.of(
                new SettingGroup("ragdoll_core", "倒地与保留", "核心与保留策略", List.of(
                        SettingItem.bool("ragdollEnabled", "开启死亡布娃娃", "角色倒下时会软绵绵地摔倒在地上，不再是僵硬侧倒。", null,
                                true, false, false, true, null, null,
                                d -> d.ragdollEnabled, (d, v) -> d.ragdollEnabled = v)
                                .rigorous("启用布娃娃系统", "实体死亡时创建独立 MMD 尸体实例并由物理布娃娃接管倒地模拟。"),
                        SettingItem.enumChoice("corpseKeepMode", "尸体怎么清理", "决定倒地后的模型留多久，或者走远了就清掉。",
                                true, false, false, "NEARBY",
                                List.of(
                                        new EnumOption("NEARBY", "附近保留", "附近保留"),
                                        new EnumOption("SECONDS", "定时清理", "定时清理"),
                                        new EnumOption("FOREVER", "一直保留", "永久保留")
                                ),
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.corpseKeepMode, (d, v) -> d.corpseKeepMode = v)
                                .rigorous("尸体保留策略", "控制死亡尸体何时被逐出（仍始终受最大尸体数量上限约束）。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("maxCorpses", "最多留几具", "超过数量就会先清理最早倒下的那具。",
                                false, false, false, 2, 1, 64, 1, " 具",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.maxCorpses, (d, v) -> d.maxCorpses = v)
                                .rigorous("最大尸体数量", "并发尸体实例上限（1 ~ 64），超限时按死亡时间从早到晚逐出。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("corpseKeepRadius", "离开多远就清掉", "只在选了「附近保留」时有效。",
                                false, false, false, 48.0f, 8.0f, 256.0f, 4.0f, 0, " 格",
                                d -> d.ragdollEnabled && "NEARBY".equals(d.corpseKeepMode), "仅附近模式",
                                d -> (float) d.corpseKeepRadius, (d, v) -> d.corpseKeepRadius = v)
                                .rigorous("附近保留半径", "仅在 NEARBY 模式下生效，超出距离后自动释放尸体（8 ~ 256 格）。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("corpseKeepSeconds", "倒地后留几秒", "只在选了「定时清理」时有效。",
                                false, false, false, 60, 5, 3600, 5, " 秒",
                                d -> d.ragdollEnabled && "SECONDS".equals(d.corpseKeepMode), "仅定时模式",
                                d -> (int) d.corpseKeepSeconds, (d, v) -> d.corpseKeepSeconds = v)
                                .rigorous("尸体保留秒数", "仅在 SECONDS 模式下生效，到期后自动释放尸体（5 ~ 3600 秒）。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("hideDeathPoof", "关掉死亡白烟", "不让原版白烟挡住倒地的角色。", null,
                                false, false, false, true, d -> d.ragdollEnabled, "未开启",
                                d -> d.hideDeathPoof, (d, v) -> d.hideDeathPoof = v)
                                .rigorous("隐藏死亡白烟", "存在 MMD 尸体时抑制原版死亡白色粒子。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("hijackDeathScreen", "倒地后自由看尸体", "死亡画面变透明，还可以点击「灵魂出窍」到处看。", null,
                                false, false, false, true, d -> d.ragdollEnabled, "未开启",
                                d -> d.hijackDeathScreen, (d, v) -> d.hijackDeathScreen = v)
                                .rigorous("接管死亡视角", "透明死亡屏并切换第三人称观察倒地尸体（困难模式除外）。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("ragdoll_physics", "软硬与物理细节", "关节强度与底层物理参数", List.of(
                        SettingItem.floatNum("ragdollJointStrength", "关节软硬", "越大越僵硬，越小越软趴趴（开了随机物理会被随机区间盖过）。",
                                false, false, false, 1.20f, 0.30f, 4.00f, 0.05f, 2, "",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollJointStrength, (d, v) -> d.ragdollJointStrength = v)
                                .rigorous("关节强度", "1.20 = 标准手感，越大限位越硬（开启死亡物理随机时被随机区间覆盖）。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollRandomPhysicsEnabled", "每次倒地换点手感", "每次死亡都会稍微随机软硬、弹性和摩擦，更好玩。", null,
                                false, false, false, true, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollRandomPhysicsEnabled, (d, v) -> d.ragdollRandomPhysicsEnabled = v)
                                .rigorous("死亡物理随机", "每次死亡启物理时在设定区间随机关节强度，并围绕下方 5 个基准值小幅扰动。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollRandomPhysicsMin", "随机软硬 · 最软", "随机抽取的下限。",
                                false, false, false, 0.20f, 0.00f, 5.00f, 0.05f, 2, "",
                                d -> d.ragdollEnabled && d.ragdollRandomPhysicsEnabled, "先开随机物理",
                                d -> d.ragdollRandomPhysicsMin, (d, v) -> d.ragdollRandomPhysicsMin = v)
                                .rigorous("死亡物理随机 · 最小值", "随机关节强度下限（0.00 ~ 5.00，反序自动交换）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollRandomPhysicsMax", "随机软硬 · 最硬", "随机抽取的上限。",
                                false, false, false, 1.70f, 0.00f, 5.00f, 0.05f, 2, "",
                                d -> d.ragdollEnabled && d.ragdollRandomPhysicsEnabled, "先开随机物理",
                                d -> d.ragdollRandomPhysicsMax, (d, v) -> d.ragdollRandomPhysicsMax = v)
                                .rigorous("死亡物理随机 · 最大值", "随机关节强度上限（0.00 ~ 5.00，反序自动交换）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollFriction", "地面抓地力", "越大越不容易滑行，调低像踩在冰上滑很远。",
                                false, false, false, 0.70f, 0.00f, 2.00f, 0.05f, 2, "",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollFriction, (d, v) -> d.ragdollFriction = v)
                                .rigorous("摩擦系数 (Friction)", "布娃娃刚体与地面的摩擦系数基准值（0.00 ~ 2.00，默认 0.70）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollRestitution", "摔地回弹", "越高落地越会弹跳，调到 0 几乎不弹。",
                                false, false, false, 0.04f, 0.00f, 1.00f, 0.01f, 2, "",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollRestitution, (d, v) -> d.ragdollRestitution = v)
                                .rigorous("弹性系数 (Restitution)", "布娃娃刚体碰撞恢复系数基准值（0.00 ~ 1.00，默认 0.04）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollLinearDamping", "空气阻力（滑动）", "越大滑行和下落停得越快。",
                                false, false, false, 0.22f, 0.00f, 0.99f, 0.02f, 2, "",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollLinearDamping, (d, v) -> d.ragdollLinearDamping = v)
                                .rigorous("线性阻尼 (Linear Damping)", "刚体线速度衰减阻尼基准值（0.00 ~ 0.99，默认 0.22）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollAngularDamping", "空气阻力（翻滚）", "越大四肢摆动和翻滚停得越快。",
                                false, false, false, 0.55f, 0.00f, 0.99f, 0.02f, 2, "",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollAngularDamping, (d, v) -> d.ragdollAngularDamping = v)
                                .rigorous("角阻尼 (Angular Damping)", "刚体角速度衰减阻尼基准值（0.00 ~ 0.99，默认 0.55）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollGravityMultiplier", "倒地重力倍数", "小于 1 像在月球慢飘，大于 1 砸地更重更快。",
                                false, false, false, 1.00f, 0.00f, 3.00f, 0.05f, 2, "×",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollGravityMultiplier, (d, v) -> d.ragdollGravityMultiplier = v)
                                .rigorous("重力倍率 (Gravity Multiplier)", "乘算至布娃娃基准重力 Y 的倍率（0.00 ~ 3.00，默认 1.00×）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollDeathAnimSeconds", "先播几秒倒地动作", "填 0 就立刻变成布娃娃倒下。",
                                false, false, false, 0.0f, 0.0f, 5.0f, 0.1f, 1, " 秒",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollDeathAnimSeconds, (d, v) -> d.ragdollDeathAnimSeconds = v)
                                .rigorous("死亡动作过渡时间", "启物理前先播放死亡动画的秒数（0.0 ~ 5.0 秒）。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("ragdollPhysicsKeepSeconds", "物理持续多久", "时间到了就定格成姿势，省 CPU。",
                                false, false, false, 5, 5, 3600, 1, " 秒",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollPhysicsKeepSeconds, (d, v) -> d.ragdollPhysicsKeepSeconds = v)
                                .rigorous("物理保持时长", "启物理后强制冻结模拟并定格姿态的阈值（5 ~ 3600 秒）。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("ragdoll_world", "好玩的表现与交互", "世界交互与表现", List.of(
                        SettingItem.bool("ragdollWorldInteractionEnabled", "让尸体能被推动和炸飞", "允许尸体互相叠罗汉、被水流冲走、被 TNT 炸飞或被路过的人推开。",
                                "非常吃电脑性能，开之前请量力而行。",
                                false, false, false, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollWorldInteractionEnabled, (d, v) -> d.ragdollWorldInteractionEnabled = v)
                                .rigorous("布娃娃世界物理交互", "将活动布娃娃纳入全局共享物理世界，支持堆叠、地形、水流、爆炸与实体碰撞。")
                                .rigorousWarning("性能开销极高，请按配置量力开启。")
                                .rigorousDepends("未生效"),
                        SettingItem.enumChoice("ragdollWorldInteractionTier", "交互精细度", "越高越真实，但也越卡。",
                                false, false, true, "MEDIUM",
                                List.of(
                                        new EnumOption("LOW", "低", "低"),
                                        new EnumOption("MEDIUM", "中", "中"),
                                        new EnumOption("HIGH", "高", "高")
                                ),
                                d -> d.ragdollEnabled && d.ragdollWorldInteractionEnabled, "先开世界交互",
                                d -> d.ragdollWorldInteractionTier, (d, v) -> d.ragdollWorldInteractionTier = v)
                                .rigorous("世界物理交互档位", "控制 3D 地形精度、推挤生物上限、流体探针密度与求解器迭代。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollAutoFreezeAndLodEnabled", "倒稳后提前省电", "不动了就早点冻结，远一点也减少计算。", null,
                                false, false, true, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollAutoFreezeAndLodEnabled, (d, v) -> d.ragdollAutoFreezeAndLodEnabled = v)
                                .rigorous("尸体自动冻结与降频", "倒地静止后提前休眠物理并启用布娃娃后动画降频 LOD。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollRandomPoseEnabled", "倒地随机姿势", "每次倒下的方向和姿势都不一样，不会总是一个样。", null,
                                true, false, false, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollRandomPoseEnabled, (d, v) -> d.ragdollRandomPoseEnabled = v)
                                .rigorous("死亡随机姿势", "启物理时施加随机倾倒方向与肢体角速度微扰。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollCloseEyesOnDeath", "死亡闭眼", "开启后倒地的角色会闭上眼睛，关掉保持睁眼。", null,
                                true, false, false, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollCloseEyesOnDeath, (d, v) -> d.ragdollCloseEyesOnDeath = v)
                                .rigorous("死亡闭眼", "开启时强制将尸体眨眼表情设为 1.0；关闭则保持睁眼。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollForceCreateOnDeath", "秒重生也保留尸体", "解决开启「立即重生」时来不及生成尸体的问题。", null,
                                false, false, false, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollForceCreateOnDeath, (d, v) -> d.ragdollForceCreateOnDeath = v)
                                .rigorous("死亡必建尸体", "在客户端死亡事件/死亡包到达瞬间登记尸体，不依赖渲染帧捕获。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollBetaReloadPreserve", "重载时保留尸体", "保存设置或切模型时尽量保住地上的尸体。", null,
                                false, true, false, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollBetaReloadPreserve, (d, v) -> d.ragdollBetaReloadPreserve = v)
                                .rigorous("测试版重载保留尸体", "重载资源后保留尸体记录并重建实例（默认关闭以无差别清除）。")
                                .rigorousDepends("未生效")
                ))
        )));
    }
}
