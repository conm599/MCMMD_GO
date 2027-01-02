/* 文件职责：集中定义游戏内说明书的章节、条目与关键词搜索纯逻辑。 */
package com.shiroha.mmdskin.ui.guide;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

public final class GuideContent {
    public enum Action {
        OPEN_MODEL_DIR,
        OPEN_ANIM_DIR,
        OPEN_SETTINGS
    }

    public record Entry(String id, String titleKey, String titleFallback,
                        String bodyKey, String bodyFallback) {
    }

    public record Section(String id, String titleKey, String titleFallback,
                          String summaryKey, String summaryFallback,
                          Action primaryAction, List<Entry> entries) {
    }

    public record SearchHit(Section section, Entry entry, String sectionTitle,
                            String entryTitle, String entryBody) {
    }

    private static final List<Section> SECTIONS = List.of(
            new Section(
                    "quick_start",
                    "gui.mmdskin.guide.sec.quick_start.title",
                    "快速上手",
                    "gui.mmdskin.guide.sec.quick_start.summary",
                    "第一次装好 MMD GO 后，只需三步就能换上自己的角色模型。",
                    Action.OPEN_MODEL_DIR,
                    List.of(
                            new Entry("qs_wheel",
                                    "gui.mmdskin.guide.qs_wheel.title", "打开配置轮盘",
                                    "gui.mmdskin.guide.qs_wheel.body",
                                    "按住配置轮盘快捷键（默认可在「按键绑定」里查看/修改）即可呼出轮盘，集中访问模型切换、动作选择、材质控制、表情、舞台与模组设置。"),
                            new Entry("qs_steps",
                                    "gui.mmdskin.guide.qs_steps.title", "三步换模型",
                                    "gui.mmdskin.guide.qs_steps.body",
                                    "1. 点顶部「打开模型文件夹」打开 3d-skin/EntityPlayer/；\n2. 把解压后的 PMX/VRM 模型文件夹放进去；\n3. 回到游戏打开「模型切换」点击刷新即可选中穿戴。"),
                            new Entry("qs_reopen",
                                    "gui.mmdskin.guide.qs_reopen.title", "随时再看本说明",
                                    "gui.mmdskin.guide.qs_reopen.body",
                                    "在模组设置顶栏点「? 说明」，或在模型设置/动画映射/手持物微调界面右上角点「?」，都能随时跳回对应章节；在聊天框输入 /mmdguide 也可直接打开。")
                    )),
            new Section(
                    "models",
                    "gui.mmdskin.guide.sec.models.title",
                    "放模型与目录",
                    "gui.mmdskin.guide.sec.models.summary",
                    "了解模型、贴图与动作应该放在哪一层文件夹里。",
                    Action.OPEN_MODEL_DIR,
                    List.of(
                            new Entry("md_player",
                                    "gui.mmdskin.guide.md_player.title", "玩家模型目录",
                                    "gui.mmdskin.guide.md_player.body",
                                    "所有玩家和生物替换模型都放在游戏目录的 3d-skin/EntityPlayer/<角色名>/ 下。每个角色建议单独建一个子文件夹，里面放 .pmx/.pmd/.vrm 和贴图文件夹。"),
                            new Entry("md_mob",
                                    "gui.mmdskin.guide.md_mob.title", "生物替换与多模型",
                                    "gui.mmdskin.guide.md_mob.body",
                                    "在「模组设置 → 生物替换」里可以把原版生物（如僵尸、村民）替换成 EntityPlayer/ 里的任意角色模型。同款角色会共享只读网格与物理懒初始化。"),
                            new Entry("md_config",
                                    "gui.mmdskin.guide.md_config.title", "每模型独立配置",
                                    "gui.mmdskin.guide.md_config.body",
                                    "每个模型的缩放、眼球追踪角度、隐藏材质、手持物微调都会独立保存在 config/mmdskin/model_configs/<角色名>.json，删改互不影响。")
                    )),
            new Section(
                    "animations",
                    "gui.mmdskin.guide.sec.animations.title",
                    "动作包与动画映射",
                    "gui.mmdskin.guide.sec.animations.summary",
                    "搞清楚「动作包与动作选择」和「动画映射」各自管什么。",
                    Action.OPEN_ANIM_DIR,
                    List.of(
                            new Entry("an_diff",
                                    "gui.mmdskin.guide.an_diff.title", "两者有什么区别？",
                                    "gui.mmdskin.guide.an_diff.body",
                                    "• 动作包与动作选择：全局通用，所有没单独绑定的角色都用这一套，读取全局 DefaultAnimNew / DefaultAnim / CustomAnim 目录。\n• 动画映射：只管当前选中的这一个角色，优先级最高，会覆盖全局动作。"),
                            new Entry("an_zero",
                                    "gui.mmdskin.guide.an_zero.title", "为什么动画映射显示 VMD: 0？",
                                    "gui.mmdskin.guide.an_zero.body",
                                    "动画映射只扫描当前角色自己文件夹里的 .vmd（即 3d-skin/EntityPlayer/<角色名>/ 和它的 anims/ 子目录）。没放专属动作时显示 0 / 22 | VMD: 0 是完全正常的，游戏会自动回退使用全局动作包。"),
                            new Entry("an_custom",
                                    "gui.mmdskin.guide.an_custom.title", "如何给某个角色配独家动作？",
                                    "gui.mmdskin.guide.an_custom.body",
                                    "把专属 .vmd 放进 3d-skin/EntityPlayer/<角色名>/anims/，打开该模型的「动画映射」点「刷新」，展开想替换的槽位（如待机/行走/挥手）选中文件并「保存」即可。")
                    )),
            new Section(
                    "held_item",
                    "gui.mmdskin.guide.sec.held_item.title",
                    "手持物微调",
                    "gui.mmdskin.guide.sec.held_item.summary",
                    "解决 Q 版、宽袖或特殊手型模型的武器偏移和穿掌问题。",
                    Action.OPEN_SETTINGS,
                    List.of(
                            new Entry("hi_entry",
                                    "gui.mmdskin.guide.hi_entry.title", "入口与分组",
                                    "gui.mmdskin.guide.hi_entry.body",
                                    "在「模型设置」底部点击「手持物微调 (剑/弓/盾)」。微调按「模型 × 左右手 × 物品类别（剑/弓/盾）」独立保存，互不干扰。"),
                            new Entry("hi_preview",
                                    "gui.mmdskin.guide.hi_preview.title", "实时 3D 预览提示",
                                    "gui.mmdskin.guide.hi_preview.body",
                                    "预览会自动展示铁剑、弓或盾牌（哪怕你此刻空手）。如果打开的是未穿戴模型的设置页，顶部会提示先装备该模型再预览。移动鼠标可旋转查看不同角度。"),
                            new Entry("hi_save",
                                    "gui.mmdskin.guide.hi_save.title", "保存与重置",
                                    "gui.mmdskin.guide.hi_save.body",
                                    "滑块改动先保存在副本里，点「返回」不会影响原配置；点「保存」只写回手持物微调，不会误存父界面的其他未保存草稿。未改动的默认值不会写入 JSON。")
                    )),
            new Section(
                    "performance",
                    "gui.mmdskin.guide.sec.performance.title",
                    "性能与光影",
                    "gui.mmdskin.guide.sec.performance.summary",
                    "多人同屏或开光影时，调对预设能立刻把帧率拉回来。",
                    Action.OPEN_SETTINGS,
                    List.of(
                            new Entry("pf_preset",
                                    "gui.mmdskin.guide.pf_preset.title", "画质与性能预设",
                                    "gui.mmdskin.guide.pf_preset.body",
                                    "模组设置提供「极低 / 均衡 / 高 / MAX」等预设。群怪或几十人同屏建议用极低或均衡，并适当调低「同屏最大可见模型数」与「物理模拟数量上限」。"),
                            new Entry("pf_shader",
                                    "gui.mmdskin.guide.pf_shader.title", "光影（Iris）兼容说明",
                                    "gui.mmdskin.guide.pf_shader.body",
                                    "开启 Iris 光影后若模型发暗、泛白或掉帧，可在「光影兼容」页签切换是否走 Iris 实体管线，并按需调整 Iris 抽样 LOD。大部分情况下符合预期。"),
                            new Entry("pf_sr",
                                    "gui.mmdskin.guide.pf_sr.title", "Super Resolution（超分辨率）与运动向量说明",
                                    "gui.mmdskin.guide.pf_sr.body",
                                    "与 Super Resolution 模组共存时，请使用自带 superresolution.json 适配的光影包（如 Sundial Lite），切勿对未适配光影强开「启用未适配光影兼容模式」（实测 MakeUp 会直接白屏）。\n若模型在光影下变成折面/马赛克小人儿，请在光影设置 →「法线」中开启「实体顶点TBN」（Entity vertex TBN），恢复平滑曲面法线。\n\n角色运动向量（默认开启）会在以下条件全部满足时自动叠加写入 SR 的 motion_vectors 贴图（.rg 通道 + 深度测试遮挡），绕过部分 SR 版本的空 Mixin 与光影未读 at_velocity 的限制：\n1. 已开启 Iris 光影，并在「光影兼容」中打开「让角色吃光影效果」与「输出角色运动向量」；\n2. 已安装 Super Resolution，且当前光影包支持 superresolution.json 并正在触发超分 upscale；\n3. 仅作用于活动中的 CPU 蒙皮 MMD 角色（不含冻结尸体、GPU 蒙皮与 GUI 预览；连续帧间隔 <= 3 帧）。\n注意：运动向量解决的是角色移动/转身/摆动时的 DLSS/FSR 拖影；角色完全静止时速度为 0，暗部细密黑点颗粒一般来自光影自带的 VBGI/阴影时间抖动噪点。")
                    )),
            new Section(
                    "multiplayer",
                    "gui.mmdskin.guide.sec.multiplayer.title",
                    "联机同步",
                    "gui.mmdskin.guide.sec.multiplayer.summary",
                    "实验性功能（默认关闭）：双方开启且服务器装有本模组时互通姿态、表情与布娃娃。",
                    Action.OPEN_SETTINGS,
                    List.of(
                            new Entry("mp_enable",
                                    "gui.mmdskin.guide.mp_enable.title", "开启条件与实验性说明",
                                    "gui.mmdskin.guide.mp_enable.body",
                                    "联机同步目前标记为实验性并默认关闭。请在「模组设置 → 联机设置」中手动开启「开启联机姿态同步」，且双方玩家都开启、服务器也安装了本模组时才会生效；任一方未满足时不会影响普通游玩。\n【第一人称前提】如果有玩家处于第一人称视角且未开启「第一人称模型显示」（默认关闭），高级联机姿态同步不会对该端启用发包，而是改让对方播放本地动画（避免卡成 A-Pose）；如需同步第一人称动作，请开启「第一人称模型显示」或切换至第三人称。"),
                            new Entry("mp_privacy",
                                    "gui.mmdskin.guide.mp_privacy.title", "同步内容与 P2P / 中转机制",
                                    "gui.mmdskin.guide.mp_privacy.body",
                                    "仅传输压缩后的自定义骨骼姿态、表情权重与 16 段布娃娃物理位姿，绝不上传 PMX 模型或贴图文件。\n进入范围后先走服务端中转保证零等待，再自动尝试加密 P2P 直连（优先 IPv6、独立服同端口 UDP STUN 与国内 STUN 池自动探测）；未探测到可用 UDP、打洞失败或关闭「优先 P2P」时自动降级回 MC 服务端 TCP 中转，隐藏真实 IP。"),
                            new Entry("mp_tune",
                                    "gui.mmdskin.guide.mp_tune.title", "平滑插帧、区块半径与调试",
                                    "gui.mmdskin.guide.mp_tune.body",
                                    "• 默认开启双端平滑插帧，可按需关闭。\n• 第一人称且未开启「第一人称模型显示」时，为避免向对端发送冻结 A-Pose，本端会暂停发包并让对方自然播放本地动画（切回第三人称或开启第一人称模型后自动恢复实时同步）。\n• 按区块半径同步（默认 12 区块，2–32 可调，自动受限于服务器视距），超距仍可见时做退级处理。\n• 离范围默认保留 120 秒防抖宽限期（30–1200 秒可调），Mesh 上限 5–50 可调；开启调试模式后左上角 MMD Net 面板显示 P2P/Relay、带宽、丢包、RTT 与 R:x/yc。")
                    )),
            new Section(
                    "faq",
                    "gui.mmdskin.guide.sec.faq.title",
                    "常见问题",
                    "gui.mmdskin.guide.sec.faq.summary",
                    "遇到看不见模型、闪回原版或报错时先看这里。",
                    Action.OPEN_MODEL_DIR,
                    List.of(
                            new Entry("faq_far",
                                    "gui.mmdskin.guide.faq_far.title", "走远后看不见模型 / 变成原版",
                                    "gui.mmdskin.guide.faq_far.body",
                                    "在「模组设置 → 性能设置」检查「模型加载最大距离」「同屏最大可见模型数」和「模型池上限」，适当调大即可。"),
                            new Entry("faq_ragdoll",
                                    "gui.mmdskin.guide.faq_ragdoll.title", "死亡布娃娃与姿势随机",
                                    "gui.mmdskin.guide.faq_ragdoll.body",
                                    "在「布娃娃系统」中可以开关死亡布娃娃、倒地随机姿势与死亡物理随机；若两者都关闭，多次倒地会沿用相同关节解算参数，出现姿势接近是正常现象。"),
                            new Entry("faq_vr",
                                    "gui.mmdskin.guide.faq_vr.title", "VR / Vivecraft 支持状态",
                                    "gui.mmdskin.guide.faq_vr.body",
                                    "VR 联动目前已标注为暂无法继续优化支持的功能，普通桌面游玩与键鼠操作不受影响。")
                    ))
    );

    private GuideContent() {
    }

    public static List<Section> sections() {
        return SECTIONS;
    }

    public static Section findSection(String sectionId) {
        if (sectionId == null || sectionId.isBlank()) {
            return SECTIONS.getFirst();
        }
        String normalized = sectionId.trim().toLowerCase(Locale.ROOT);
        for (Section section : SECTIONS) {
            if (section.id().equals(normalized)) {
                return section;
            }
        }
        return SECTIONS.getFirst();
    }

    /** 解析客户端命令 `/mmdguide [sectionId]`，命中时返回章节 id（空串表示默认首页），未命中返回 null。 */
    public static String parseGuideCommand(String rawCommand) {
        if (rawCommand == null) {
            return null;
        }
        String trimmed = rawCommand.trim();
        if (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1).trim();
        }
        if (trimmed.equalsIgnoreCase("mmdguide")) {
            return "";
        }
        if (trimmed.length() > 9 && trimmed.regionMatches(true, 0, "mmdguide ", 0, 9)) {
            return trimmed.substring(9).trim().toLowerCase(Locale.ROOT);
        }
        return null;
    }

    public static List<SearchHit> search(String query, Function<String, String> textResolver) {
        String normalized = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return List.of();
        }
        List<SearchHit> hits = new ArrayList<>();
        for (Section section : SECTIONS) {
            String secTitle = resolveText(textResolver, section.titleKey(), section.titleFallback());
            String secSummary = resolveText(textResolver, section.summaryKey(), section.summaryFallback());
            boolean sectionMatched = containsIgnoreCase(secTitle, normalized)
                    || containsIgnoreCase(secSummary, normalized)
                    || containsIgnoreCase(section.id(), normalized);
            for (Entry entry : section.entries()) {
                String title = resolveText(textResolver, entry.titleKey(), entry.titleFallback());
                String body = resolveText(textResolver, entry.bodyKey(), entry.bodyFallback());
                if (sectionMatched
                        || containsIgnoreCase(title, normalized)
                        || containsIgnoreCase(body, normalized)) {
                    hits.add(new SearchHit(section, entry, secTitle, title, body));
                }
            }
        }
        return hits;
    }

    private static String resolveText(Function<String, String> resolver, String key, String fallback) {
        if (resolver == null) {
            return fallback;
        }
        String resolved = resolver.apply(key);
        return (resolved == null || resolved.isBlank() || resolved.equals(key)) ? fallback : resolved;
    }

    private static boolean containsIgnoreCase(String text, String needleLower) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(needleLower);
    }
}
